package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.shiftbudget.UuidBytes;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 締め待ち回収が再開する公開世代・実行を、遅延記録のリースで保護して保持する。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublicationDeferralTargetStore {
    private final EntityManager entityManager;

    /**
     * 有効なリースを延長し、回収で使う実行を返す。所有権を失った場合は空を返す。
     * 同じ公開実行が未完了または処理済みなら、最新世代が別にあってもその実行を返す。
     * より新しい世代へ移せるのは、既存実行が失効して終端したことを確認できた場合だけ。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ExecutionKey> bindOrRenew(UUID deferralId, String owner, long scheduleId, long generation) {
        if (generation < 0) {
            throw new IllegalArgumentException("公開回収の世代が不正です");
        }
        if (!lockAndRenew(deferralId, owner, scheduleId)) {
            return Optional.empty();
        }
        String id = deferralId.toString();

        Optional<ExecutionKey> existing = lockTarget(id);
        if (existing.isEmpty()) {
            ExecutionKey selected = target(deferralId, scheduleId, generation);
            requireOne(query("""
                    INSERT INTO shift_budget_publication_deferral_targets
                        (deferral_id, shift_schedule_id, publication_generation, execution_id)
                    VALUES (UUID_TO_BIN(?1), ?2, ?3, UUID_TO_BIN(?4))
                    """, id, scheduleId, generation, selected.executionId().toString()).executeUpdate());
            return Optional.of(selected);
        }

        ExecutionKey current = existing.orElseThrow();
        if (current.scheduleId() != scheduleId) {
            throw new IllegalStateException("遅延記録と保存済み公開実行のシフト親が一致しません");
        }
        if (generation <= current.generation() || !isStale(current)) {
            return existing;
        }
        ExecutionKey selected = target(deferralId, scheduleId, generation);
        requireOne(query("""
                UPDATE shift_budget_publication_deferral_targets
                   SET publication_generation = ?2, execution_id = UUID_TO_BIN(?3)
                 WHERE deferral_id = UUID_TO_BIN(?1) AND shift_schedule_id = ?4 AND publication_generation = ?5
                   AND execution_id = UUID_TO_BIN(?6)
                """, id, generation, selected.executionId().toString(), scheduleId, current.generation(),
                current.executionId().toString()).executeUpdate());
        return Optional.of(selected);
    }

    /** 非公開へ移った行は新規実行を作らず、現リースの下で保存済みの対象だけを取得する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    Optional<CurrentBinding> renewExistingBinding(UUID deferralId, String owner, long scheduleId) {
        if (!lockAndRenew(deferralId, owner, scheduleId)) {
            return Optional.empty();
        }
        var bound = lockTarget(deferralId.toString());
        if (bound.isPresent() && bound.orElseThrow().scheduleId() != scheduleId) {
            throw new IllegalStateException("遅延記録と保存済み公開実行のシフト親が一致しません");
        }
        return Optional.of(new CurrentBinding(bound));
    }

    record CurrentBinding(Optional<ExecutionKey> key) {}

    private boolean lockAndRenew(UUID deferralId, String owner, long scheduleId) {
        Objects.requireNonNull(deferralId);
        if (owner == null || owner.isBlank() || owner.length() > 36 || scheduleId <= 0) {
            throw new IllegalArgumentException("公開回収の対象またはリース所有者が不正です");
        }
        String id = deferralId.toString();
        var schedules = query("""
                SELECT shift_id FROM shift_budget_record_deferrals
                 WHERE id = UUID_TO_BIN(?1) FOR UPDATE
                """, id).getResultList();
        if (schedules.isEmpty()) {
            return false;
        }
        if (((Number) schedules.getFirst()).longValue() != scheduleId) {
            throw new IllegalArgumentException("遅延記録のシフト親と回収対象が一致しません");
        }
        // 待機開始時刻を使わないよう、行ロックを取った後の別文でリース期限を判定する。
        int renewed = query("""
                UPDATE shift_budget_record_deferrals SET lease_until = NOW(6) + INTERVAL 30 MINUTE
                 WHERE id = UUID_TO_BIN(?1) AND CAST(claimed_by AS BINARY) = CAST(?2 AS BINARY) AND state = 'PENDING' AND lease_until >= NOW(6)
                """, id, owner).executeUpdate();
        return renewed == 1;
    }

    private Optional<ExecutionKey> lockTarget(String id) {
        var rows = query("""
                SELECT execution_id, shift_schedule_id, publication_generation
                  FROM shift_budget_publication_deferral_targets
                 WHERE deferral_id = UUID_TO_BIN(?1) FOR UPDATE
                """, id).getResultList();
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Object[] row = (Object[]) rows.getFirst();
        return Optional.of(new ExecutionKey(UuidBytes.fromBytes((byte[]) row[0]), ((Number) row[1]).longValue(),
                ((Number) row[2]).longValue()));
    }

    private boolean isStale(ExecutionKey current) {
        // 終端は不変。遅延記録のロック下で実行行をロックせず、終端確定側と逆順に待たない。
        return !query("""
                SELECT 1 FROM shift_budget_publication_executions
                 WHERE execution_id = UUID_TO_BIN(?1) AND shift_schedule_id = ?2 AND publication_generation = ?3
                   AND terminal_outcome = 'STALE'
                """, current.executionId().toString(), current.scheduleId(), current.generation())
                .getResultList().isEmpty();
    }

    private static ExecutionKey target(UUID deferralId, long scheduleId, long generation) {
        String name = "shiftbudget:publication:deferral:v1:" + deferralId + ":" + scheduleId + ":" + generation;
        UUID execution = UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
        return new ExecutionKey(execution, scheduleId, generation);
    }

    private Query query(String sql, Object... parameters) {
        Query query = entityManager.createNativeQuery(sql);
        for (int i = 0; i < parameters.length; i++) {
            query.setParameter(i + 1, parameters[i]);
        }
        return query;
    }

    private static void requireOne(int changed) {
        if (changed != 1) {
            throw new IllegalStateException("公開回収の実行対象を保存できません");
        }
    }
}
