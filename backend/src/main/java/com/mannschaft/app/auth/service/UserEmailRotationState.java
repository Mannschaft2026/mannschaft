package com.mannschaft.app.auth.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import org.hibernate.Session;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** writer の TX で状態行を共有ロックするための境界。DUAL は未対応として拒否する。 */
@Component
public final class UserEmailRotationState {
    public record Snapshot(String activeSlot, String state, long epoch, String activeKeyId,
            String activeKeyCheck, String pendingKeyId, String pendingKeyCheck) {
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
        Snapshot state = lockState(true);
        requireLookupState(state);
        return state;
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
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || jdbc.getDataSource() == null
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || !TransactionSynchronizationManager.hasResource(entityManagerFactory)) {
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
        List<Snapshot> rows = jdbc.query("SELECT active_slot, migration_state, migration_epoch, active_key_id, "
                + "lookup_key_check, pending_key_id, pending_key_check FROM user_email_key_metadata "
                        + "WHERE singleton_key = 1 FOR " + (exclusive ? "UPDATE" : "SHARE"), (rs, row) -> new Snapshot(
                        rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7)));
        if (rows.size() != 1) throw new IllegalStateException("メール照合状態を一意に取得できません");
        return rows.get(0);
    }

    static void requireDual(Snapshot state, UserEmailKeySet keys,
            UserEmailDualWriteAuthorization authorization) {
        requireDualSlot(state, keys, authorization, "A");
    }

    /** B 対応の試験用部品。通常の読書き経路には接続しない。 */
    static void requireDualAfterSwitch(Snapshot state, UserEmailKeySet keys,
            UserEmailDualWriteAuthorization authorization) {
        requireDualSlot(state, keys, authorization, "B");
    }

    private static void requireDualSlot(Snapshot state, UserEmailKeySet keys,
            UserEmailDualWriteAuthorization authorization, String slot) {
        if (state == null || !"DUAL".equals(state.state()) || !slot.equals(state.activeSlot())
                || state.epoch() < 0 || !keys.currentId().equals(state.activeKeyId())
                || !keys.current("users.email.lookup-key-check:v1").equals(state.activeKeyCheck())
                || keys.nextId() == null || !keys.nextId().equals(state.pendingKeyId())
                || !keys.next("users.email.lookup-key-check:v1").equals(state.pendingKeyCheck())
                || !authorization.allowed()) {
            throw new IllegalStateException("メール照合の鍵併用は許可されていません");
        }
    }

    static void requireSingle(Snapshot state, UserEmailKeySet keys) {
        if (state == null || !"A".equals(state.activeSlot()) || !"SINGLE".equals(state.state())
                || state.epoch() < 0 || state.pendingKeyId() != null || state.pendingKeyCheck() != null
                || !keys.currentId().equals(state.activeKeyId())
                || !keys.current("users.email.lookup-key-check:v1").equals(state.activeKeyCheck())) {
            throw new IllegalStateException("メール照合状態または鍵の設定が不正です");
        }
    }
}
