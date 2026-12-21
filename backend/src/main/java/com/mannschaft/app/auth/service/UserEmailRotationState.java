package com.mannschaft.app.auth.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import org.hibernate.Session;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 照合状態の検査と、writer の TX で状態行を共有ロックするための境界。 */
@Component
public final class UserEmailRotationState {
    public record Snapshot(String activeSlot, String state, long epoch, String activeKeyId,
            String activeKeyCheck, String pendingKeyId, String pendingKeyCheck, boolean activatedOperation) {
        public Snapshot(String activeSlot, String state, long epoch, String activeKeyId,
                String activeKeyCheck, String pendingKeyId, String pendingKeyCheck) {
            this(activeSlot, state, epoch, activeKeyId, activeKeyCheck, pendingKeyId, pendingKeyCheck, false);
        }

        public UserEmailLookup.Slot slot() {
            return UserEmailLookup.Slot.valueOf(activeSlot);
        }

        public boolean hasPendingLookup() {
            return "DUAL".equals(state) || "VERIFIED".equals(state) || "PROMOTED".equals(state);
        }

        @Override
        public String toString() {
            return "Snapshot[activeSlot=" + activeSlot + ", state=" + state + ", epoch=" + epoch + "]";
        }
    }

    private final JdbcTemplate jdbc;
    private final UserEmailKeySet keys;
    private final EntityManager entityManager;
    private final EntityManagerFactory entityManagerFactory;
    private final UserEmailDualWriteAuthorization dualAuthorization;

    UserEmailRotationState(JdbcTemplate jdbc, UserEmailKeySet keys, EntityManager entityManager,
            EntityManagerFactory entityManagerFactory, UserEmailDualWriteAuthorization dualAuthorization) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.entityManager = entityManager;
        this.entityManagerFactory = entityManagerFactory;
        this.dualAuthorization = dualAuthorization;
    }

    static UserEmailRotationState forMaintenance(JdbcTemplate jdbc, UserEmailKeySet keys) {
        return new UserEmailRotationState(jdbc, keys, null, null, new UserEmailDualWriteAuthorization());
    }

    public Snapshot lockForSingleWriter() {
        Snapshot state = lockState(false);
        requireSingle(state, keys);
        return state;
    }

    public Snapshot lockForWriter() {
        Snapshot state = lockState(false);
        requireLookupState(state);
        return state;
    }

    Snapshot lockForVerification() {
        Snapshot state = lockForMaintenance();
        requireMaintenanceKeys(state);
        return state;
    }

    Snapshot lockForMaintenance() {
        requireJdbcTransaction();
        return lockRow(true);
    }

    Snapshot lockForBackfill() {
        requireJdbcTransaction();
        return lockRow(false);
    }

    void requireMaintenanceKeys(Snapshot state) {
        if (!hasKnownSlot(state) || !state.hasPendingLookup() || !hasBothConfiguredKeys(state, keys)) {
            throw new IllegalStateException("メール照合の管理状態または鍵が一致しません");
        }
    }

    void requireRetiring(Snapshot state) {
        if (!"RETIRING".equals(state.state()) || !hasKnownSlot(state) || !hasBothConfiguredKeys(state, keys)) {
            throw new IllegalStateException("メール照合の廃止状態または鍵が一致しません");
        }
    }

    /** 読取SQLと同じスナップショットで取得した metadata を検証する。 */
    public void requireLookupState(Snapshot state) {
        if (state != null && "SINGLE".equals(state.state())) {
            requireSingle(state, keys);
        } else {
            requireDual(state, keys, dualAuthorization);
        }
    }

    private Snapshot lockState(boolean exclusive) {
        requireJdbcTransaction();
        if (entityManagerFactory == null || !TransactionSynchronizationManager.hasResource(entityManagerFactory)) {
            throw new IllegalStateException("メール照合状態には JPA と同じトランザクションが必要です");
        }
        // JPA の autoflush を起こさず、両経路が同じ実接続に参加していることを確認する。
        Long jpaConnection = entityManager.unwrap(Session.class).doReturningWork(connection -> {
            try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT CONNECTION_ID()")) {
                if (!result.next()) throw new IllegalStateException("JPA 接続を確認できません");
                return result.getLong(1);
            }
        });
        Long jdbcConnection = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
        if (jdbcConnection == null || !jdbcConnection.equals(jpaConnection)) {
            throw new IllegalStateException("メール照合と JPA の接続が一致しません");
        }
        return lockRow(exclusive);
    }

    private void requireJdbcTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || jdbc.getDataSource() == null
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("メール照合状態にはトランザクションが必要です");
        }
    }

    private Snapshot lockRow(boolean exclusive) {
        List<Snapshot> rows = jdbc.query("SELECT m.active_slot, m.migration_state, m.migration_epoch, m.active_key_id, "
                + "m.lookup_key_check, m.pending_key_id, m.pending_key_check, " + UserEmailRotationState.ACTIVATED_OPERATION
                + " FROM user_email_key_metadata m WHERE m.singleton_key = 1 FOR " + (exclusive ? "UPDATE" : "SHARE"),
                (rs, row) -> new Snapshot(rs.getString(1), rs.getString(2), rs.getLong(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getBoolean(8)));
        if (rows.size() != 1) throw new IllegalStateException("メール照合状態を一意に取得できません");
        return rows.get(0);
    }

    /** alias は m。状態と同じ SQL で管理操作の方向と世代を照合する。 */
    public static final String ACTIVATED_OPERATION = """
            EXISTS (SELECT 1 FROM user_email_rotation_operations o
                WHERE o.active_key = 1
                AND CAST(CONCAT(o.current_writer_user, '@', o.current_writer_host) AS BINARY(288))
                    = CAST(CURRENT_USER() AS BINARY(288))
                AND o.source_slot IN ('A', 'B') AND o.target_slot IN ('A', 'B')
                AND o.source_slot <> o.target_slot
                AND ((m.migration_state = 'DUAL' AND o.phase = 'BACKFILL'
                      AND o.source_slot = m.active_slot AND o.source_epoch = m.migration_epoch
                      AND o.legacy_writer_user IS NOT NULL AND o.legacy_writer_host IS NOT NULL)
                  OR (m.migration_state = 'VERIFIED' AND o.phase = 'DDL_APPLIED'
                      AND o.source_slot = m.active_slot AND o.source_epoch = m.migration_epoch - 1
                      AND o.verified_epoch = o.source_epoch AND o.verified_count IS NOT NULL)
                  OR (m.migration_state = 'PROMOTED' AND o.promoted_epoch = m.migration_epoch
                      AND o.verified_epoch = o.source_epoch AND o.verified_count IS NOT NULL
                      AND o.retire_after IS NOT NULL AND o.approval_ref IS NOT NULL
                      AND ((o.phase = 'PROMOTED' AND o.target_slot = m.active_slot)
                        OR (o.phase = 'CUT_BACK' AND o.source_slot = m.active_slot AND o.rollback_ref IS NOT NULL)))))
            """;

    public static void requireStartup(Snapshot state, UserEmailKeySet keys) {
        if ("SINGLE".equals(state.state())) requireSingle(state, keys);
        else requireDual(state, keys, new UserEmailDualWriteAuthorization());
    }

    static void requireDual(Snapshot state, UserEmailKeySet keys,
            UserEmailDualWriteAuthorization authorization) {
        if (state == null || !state.hasPendingLookup() || !hasKnownSlot(state)
                || !hasBothConfiguredKeys(state, keys)
                || (!state.activatedOperation() && !authorization.allowed())) {
            throw new IllegalStateException("メール照合の鍵併用は許可されていません");
        }
    }

    private static boolean hasBothConfiguredKeys(Snapshot state, UserEmailKeySet keys) {
        return state.epoch() >= 0 && keys.currentId().equals(state.activeKeyId())
                && keys.current("users.email.lookup-key-check:v1").equals(state.activeKeyCheck())
                && keys.nextId() != null && keys.nextId().equals(state.pendingKeyId())
                && keys.next("users.email.lookup-key-check:v1").equals(state.pendingKeyCheck());
    }

    public static void requireSingle(Snapshot state, UserEmailKeySet keys) {
        if (state == null || !hasKnownSlot(state) || !"SINGLE".equals(state.state())
                || state.epoch() < 0 || state.pendingKeyId() != null || state.pendingKeyCheck() != null
                || !keys.currentId().equals(state.activeKeyId())
                || !keys.current("users.email.lookup-key-check:v1").equals(state.activeKeyCheck())) {
            throw new IllegalStateException("メール照合状態または鍵の設定が不正です");
        }
    }

    private static boolean hasKnownSlot(Snapshot state) {
        return "A".equals(state.activeSlot()) || "B".equals(state.activeSlot());
    }
}
