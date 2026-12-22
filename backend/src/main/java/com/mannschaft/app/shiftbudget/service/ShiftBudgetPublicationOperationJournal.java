package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shiftbudget.ShiftBudgetDeferralState;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

/** 公開世代の予算操作を試行ごとに記録し、再配送・中止・予約解放を判定する。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublicationOperationJournal {

    private static final String TABLE = "shift_budget_publication_operations";
    private static final String EXECUTION_TABLE = "shift_budget_publication_executions";
    private static final String SELECT_ATTEMPT = """
            SELECT BIN_TO_UUID(id) AS attempt_id, BIN_TO_UUID(execution_id) AS execution_id,
                   shift_schedule_id, publication_generation, operation_kind, slot_id, user_id,
                   state, result,
                   TIMESTAMPDIFF(MICROSECOND, CAST('1970-01-01 00:00:00' AS DATETIME(6)), released_at) AS released_micros,
                   TIMESTAMPDIFF(MICROSECOND, CAST('1970-01-01 00:00:00' AS DATETIME(6)), touched_at) AS touched_micros
              FROM shift_budget_publication_operations
            """;
    private static final String BY_CURRENT_KEY = """
             WHERE execution_id = UUID_TO_BIN(?1) AND shift_schedule_id = ?2 AND publication_generation = ?3
               AND operation_kind = ?4 AND slot_id = ?5 AND user_id = ?6 AND current_key = 1
            """;

    private final EntityManager entityManager;
    private final ObjectMapper objectMapper;

    public enum Kind { CLEANUP, RECORD, SLOT }

    /** 個人を識別しない公開実行全体の結果。 */
    public enum Completion { SUCCEEDED, STALE, HANDED_OFF }

    /** 遅延行と公開実行を同じTXで確定した結果。 */
    public enum DeferralAcknowledgement { ACKNOWLEDGED, NOT_READY, LEASE_OR_TARGET_LOST }

    /** 公開世代に対する一つの業務実行。他の親・世代と実行IDを共有しない。 */
    public record ExecutionKey(UUID executionId, long scheduleId, long generation) {
        public ExecutionKey {
            Objects.requireNonNull(executionId);
            if (scheduleId <= 0 || generation < 0) {
                throw new IllegalArgumentException("公開予算実行のキーが不正です");
            }
        }
    }

    /** 未終端の実行から取得した確定操作。終端済みの再配送では操作行を参照しない。 */
    record CommittedSnapshot(Optional<Completion> completion, List<Attempt> attempts) {
        CommittedSnapshot {
            attempts = List.copyOf(attempts);
        }
    }

    /** 明示的に閉じた実行の再配送。終端結果から再配送を確認できる。 */
    public static final class ExecutionAlreadyFinishedException extends IllegalStateException {
        private final Completion completion;

        ExecutionAlreadyFinishedException(Completion completion) {
            super("公開予算実行は既に終端に達しています");
            this.completion = completion;
        }

        public Completion completion() {
            return completion;
        }
    }

    /** 実際に消去した行数と、安全条件が揃わず残っている行の有無。 */
    public record Erasure(int erased, boolean remaining) {}

    public enum State {
        PENDING, GRANTED, COMMITTED, ABORTED;

        public boolean isTerminal() {
            return this == COMMITTED || this == ABORTED;
        }
    }

    /**
     * 同一実行内の業務キー。締め戻し後の同世代の再処理には、その再処理固有の永続実行IDを用いる。
     */
    public record OperationKey(UUID executionId, long scheduleId, long generation, Kind kind, long slotId, long userId) {

        public OperationKey {
            Objects.requireNonNull(executionId);
            Objects.requireNonNull(kind);
            boolean validTarget = switch (kind) {
                case CLEANUP -> slotId == 0 && userId == 0;
                case RECORD -> slotId > 0 && userId > 0;
                case SLOT -> slotId > 0 && userId == 0;
            };
            if (scheduleId <= 0 || generation < 0 || !validTarget) {
                throw new IllegalArgumentException("公開予算操作のキーが不正です");
            }
        }

        public static OperationKey cleanup(UUID executionId, long scheduleId, long generation) {
            return new OperationKey(executionId, scheduleId, generation, Kind.CLEANUP, 0, 0);
        }

        public static OperationKey record(UUID executionId, long scheduleId, long generation, long slotId, long userId) {
            return new OperationKey(executionId, scheduleId, generation, Kind.RECORD, slotId, userId);
        }

        public static OperationKey slot(UUID executionId, long scheduleId, long generation, long slotId) {
            return new OperationKey(executionId, scheduleId, generation, Kind.SLOT, slotId, 0);
        }

        public ExecutionKey execution() {
            return new ExecutionKey(executionId, scheduleId, generation);
        }
    }

    public record Attempt(
            OperationKey key, UUID id, State state, JsonNode result, Instant releasedAt, Instant touchedAt) {}

    /**
     * 同じ試行IDの再読では中止済みの試行もそのまま返す。異なる試行IDでは、業務キーを占有する
     * 未中止の行を返す。中止済みの試行IDは再利用しない。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Attempt begin(OperationKey key, UUID attemptId) {
        Tuple execution = lockOrRegisterExecution(key.execution());
        Completion completion = completionFor(key.execution(), execution);
        if (completion != null) {
            throw new ExecutionAlreadyFinishedException(completion);
        }
        if (key.kind() != Kind.CLEANUP) {
            OperationKey cleanup = OperationKey.cleanup(key.executionId(), key.scheduleId(), key.generation());
            if (findCurrent(cleanup, false).filter(attempt -> attempt.state() == State.COMMITTED).isEmpty()) {
                throw new IllegalStateException("公開清掃の確定結果がありません");
            }
        }
        if (key.kind() == Kind.SLOT) {
            Optional<List<Long>> planned = planFor(execution);
            if (planned.isPresent() && !planned.orElseThrow().contains(key.slotId())) {
                throw new IllegalArgumentException("公開実行で確定した対象外の勤務枠です");
            }
        }
        mutate("""
                INSERT INTO shift_budget_publication_operations
                    (id, execution_id, shift_schedule_id, publication_generation, operation_kind, slot_id, user_id, state, touched_at)
                VALUES (UUID_TO_BIN(?1), UUID_TO_BIN(?2), ?3, ?4, ?5, ?6, ?7, 'PENDING', UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE id = id
                """, attemptId.toString(), key.executionId().toString(), key.scheduleId(), key.generation(),
                key.kind().name(), key.slotId(), key.userId());

        // 一意制約により競合行をロック済み。確定済み状態も含め最新の行を読み直す。
        var requested = findById(attemptId, true);
        if (requested.isPresent()) {
            Attempt attempt = requested.orElseThrow();
            if (!attempt.key().equals(key)) {
                throw new IllegalArgumentException("公開予算操作の試行IDが別の業務キーに使用済みです");
            }
            return attempt;
        }
        return findCurrent(key, true).orElseThrow(() -> new IllegalStateException("競合した公開予算操作がありません"));
    }

    /**
     * 終端は単調なので、再配送の事前確認にはロックは不要。開始時は改めて同じ実行行をロックする。
     * レプリカ上の古い結果に依存しないよう、終端の確認もPRIMARYの独立TXで行う。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Completion> findExecutionCompletion(ExecutionKey key) {
        return findExecution(key, false).map(row -> completionFor(key, row));
    }

    /** 清掃の有効試行が勤務日・開始時刻順で取得した最初の対象を、以後の試行にも返す。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Long> freezePlannedSlots(ExecutionKey key, UUID cleanupAttemptId, List<Long> slotIds) {
        List<Long> proposed = List.copyOf(slotIds).stream().distinct().toList();
        if (proposed.stream().anyMatch(slotId -> slotId <= 0)) {
            throw new IllegalArgumentException("公開実行の対象勤務枠IDが不正です");
        }
        Tuple execution = lockOrRegisterExecution(key);
        Completion completion = completionFor(key, execution);
        if (completion != null) {
            throw new ExecutionAlreadyFinishedException(completion);
        }
        Attempt cleanup = lockAttempt(cleanupAttemptId);
        if (!cleanup.key().equals(OperationKey.cleanup(key.executionId(), key.scheduleId(), key.generation()))) {
            throw new IllegalArgumentException("計画の確定に使う清掃試行の対象が一致しません");
        }
        Optional<List<Long>> existing = planFor(execution);
        if (cleanup.state() == State.COMMITTED && existing.isPresent()) {
            return existing.orElseThrow();
        }
        if (cleanup.state() != State.GRANTED) {
            throw new IllegalStateException("計画の確定には予約取得済みの清掃試行が必要です");
        }
        if (existing.isPresent()) {
            return existing.orElseThrow();
        }
        mutate("""
                UPDATE shift_budget_publication_executions SET planned_slot_ids = CAST(?2 AS JSON)
                 WHERE execution_id = UUID_TO_BIN(?1) AND planned_slot_ids IS NULL
                """, key.executionId().toString(), serialize(objectMapper.valueToTree(proposed)));
        return proposed;
    }

    /** 予約には触れず、確定済みの計画をPRIMARYから再読する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<List<Long>> readPlannedSlots(ExecutionKey key) {
        return findExecution(key, false).flatMap(execution -> {
            completionFor(key, execution);
            return planFor(execution);
        });
    }

    /** 現在の公開状態を参照せず、指定した実行にコミットされた結果をPRIMARYから再読する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    CommittedSnapshot readCommitted(ExecutionKey key) {
        // 終端確定と直列化し、個人行の消去途中を未終端の結果として読み取らない。
        var execution = findExecution(key, true);
        if (execution.isEmpty()) {
            return new CommittedSnapshot(Optional.empty(), List.of());
        }
        Completion completion = completionFor(key, execution.get());
        if (completion != null) {
            return new CommittedSnapshot(Optional.of(completion), List.of());
        }
        return new CommittedSnapshot(Optional.empty(), select(SELECT_ATTEMPT + """
                 WHERE execution_id = UUID_TO_BIN(?1) AND shift_schedule_id = ?2 AND publication_generation = ?3
                   AND state = 'COMMITTED'
                 ORDER BY operation_kind, slot_id, user_id
                """, key.executionId().toString(), key.scheduleId(), key.generation()));
    }

    /**
     * 業務処理と必要な引き継ぎが確定した後にだけ呼ぶ。未解放の試行があれば閉じない。
     * 試行開始と同じ実行行を最初にロックするため、検査と終端の間に新しい試行が割り込めない。
     * STALE は世代が再び有効にならないことを呼び出し元が確かめた場合に限る。
     * この場合も先行コミットの引き継ぎと全試行の解放が必要となる。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean tryFinishExecution(ExecutionKey key, Completion completion) {
        return finishExecutionInCurrentTransaction(key, completion);
    }

    /**
     * 公開実行を終端にし、同じ公開世代に束縛された遅延行を解決する。
     * 実行、未解放試行の検査、遅延行の順でロックし、リースまたは束縛を失っていれば終端更新も取り消す。
     * 世代失効時の遅延行は、新たな公開世代に束縛し直すためこの経路では解決しない。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public DeferralAcknowledgement tryFinishAndAcknowledgeDeferral(
            ExecutionKey key, Completion completion, UUID deferralId, String claimedBy,
            ShiftBudgetDeferralState deferralState) {
        Objects.requireNonNull(deferralId);
        Objects.requireNonNull(claimedBy);
        if ((completion != Completion.SUCCEEDED && completion != Completion.HANDED_OFF)
                || (deferralState != ShiftBudgetDeferralState.REPLAYED
                    && deferralState != ShiftBudgetDeferralState.REDEFERRED)) {
            throw new IllegalArgumentException("遅延行を解決できる公開実行・遅延行の終端ではありません");
        }
        if (!finishExecutionInCurrentTransaction(key, completion)) {
            return DeferralAcknowledgement.NOT_READY;
        }
        // NOW() は文の開始時刻を返すため、先に行ロックを取得して待機中のリース失効を見落とさない。
        boolean deferralExists = exists("""
                SELECT 1 FROM shift_budget_record_deferrals WHERE id = UUID_TO_BIN(?1) FOR UPDATE
                """, deferralId.toString());
        if (!deferralExists || !acknowledgeBoundDeferral(key, deferralId, claimedBy, deferralState)) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return DeferralAcknowledgement.LEASE_OR_TARGET_LOST;
        }
        return DeferralAcknowledgement.ACKNOWLEDGED;
    }

    private boolean acknowledgeBoundDeferral(ExecutionKey key, UUID deferralId, String claimedBy,
                                             ShiftBudgetDeferralState deferralState) {
        return mutate("""
                UPDATE shift_budget_record_deferrals d
                JOIN shift_budget_publication_deferral_targets t ON t.deferral_id = d.id
                   SET d.state = ?1, d.claimed_by = NULL, d.lease_until = NULL, d.resolved_at = NOW(6)
                 WHERE d.id = UUID_TO_BIN(?2)
                   AND d.shift_id = ?3 AND t.shift_schedule_id = ?3 AND t.publication_generation = ?4
                   AND t.execution_id = UUID_TO_BIN(?5)
                   AND CAST(d.claimed_by AS BINARY) = CAST(?6 AS BINARY)
                   AND d.lease_until >= NOW(6) AND d.state = 'PENDING'
                """, deferralState.name(), deferralId.toString(), key.scheduleId(), key.generation(),
                key.executionId().toString(), claimedBy) == 1;
    }

    private boolean finishExecutionInCurrentTransaction(ExecutionKey key, Completion completion) {
        Objects.requireNonNull(completion);
        Tuple execution = lockOrRegisterExecution(key);
        Completion previous = completionFor(key, execution);
        if (previous != null) {
            if (previous != completion) {
                throw new IllegalStateException("公開予算実行の終端結果を上書きできません");
            }
            return true;
        }
        if (exists("""
                SELECT 1 FROM shift_budget_publication_operations
                 WHERE execution_id = UUID_TO_BIN(?1)
                   AND (released_at IS NULL OR state NOT IN ('COMMITTED', 'ABORTED'))
                 LIMIT 1 FOR UPDATE
                """, key.executionId().toString())) {
            return false;
        }
        String plan = execution.get("planned_slot_ids", String.class);
        if (completion != Completion.STALE && plan != null && !hasCommittedPlan(key, plan)) {
            return false;
        }
        mutate("""
                UPDATE shift_budget_publication_executions
                   SET terminal_outcome = ?2, finished_at = UTC_TIMESTAMP(6)
                 WHERE execution_id = UUID_TO_BIN(?1)
                """, key.executionId().toString(), completion.name());
        return true;
    }

    private boolean hasCommittedPlan(ExecutionKey key, String plan) {
        OperationKey cleanup = OperationKey.cleanup(key.executionId(), key.scheduleId(), key.generation());
        return findCurrent(cleanup, false).filter(attempt -> attempt.state() == State.COMMITTED).isPresent()
                && !exists("""
                SELECT 1 FROM JSON_TABLE(?2, '$[*]' COLUMNS (slot_id BIGINT PATH '$')) AS planned
                 WHERE NOT EXISTS (
                     SELECT 1 FROM shift_budget_publication_operations o
                      WHERE o.execution_id = UUID_TO_BIN(?1) AND o.shift_schedule_id = ?3
                        AND o.publication_generation = ?4 AND o.operation_kind = 'SLOT'
                        AND o.slot_id = planned.slot_id AND o.user_id = 0 AND o.state = 'COMMITTED'
                 ) LIMIT 1
                """, key.executionId().toString(), plan, key.scheduleId(), key.generation());
    }

    private Optional<List<Long>> planFor(Tuple execution) {
        String plan = execution.get("planned_slot_ids", String.class);
        if (plan == null) {
            return Optional.empty();
        }
        JsonNode items = deserialize(plan);
        if (!items.isArray()) {
            throw new IllegalStateException("公開実行の対象勤務枠が配列ではありません");
        }
        var ids = new LinkedHashSet<Long>();
        for (JsonNode item : items) {
            if (!item.isIntegralNumber() || !item.canConvertToLong() || item.longValue() <= 0
                    || !ids.add(item.longValue())) {
                throw new IllegalStateException("公開実行の対象勤務枠に不正または重複したIDがあります");
            }
        }
        return Optional.of(List.copyOf(ids));
    }

    /**
     * 退会者の個人IDを持つ操作行だけを消去する。業務実行の終端と試行の解放の両方を確認する。
     * 再配送を止める終端記録は残す。退会者への新規試行の受付を閉じたうえで、残存時は再試行する。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Erasure eraseWithdrawnUserOperations(long userId) {
        if (userId <= 0) {
            throw new IllegalArgumentException("退会者のIDが不正です");
        }
        int erased = mutate("""
                DELETE FROM shift_budget_publication_operations
                 WHERE user_id = ?1 AND operation_kind = 'RECORD'
                   AND released_at IS NOT NULL AND state IN ('COMMITTED', 'ABORTED')
                   AND EXISTS (
                       SELECT 1 FROM shift_budget_publication_executions e
                        WHERE e.execution_id = shift_budget_publication_operations.execution_id
                          AND e.shift_schedule_id = shift_budget_publication_operations.shift_schedule_id
                          AND e.publication_generation = shift_budget_publication_operations.publication_generation
                          AND e.terminal_outcome IS NOT NULL
                   )
                """, userId);
        boolean remaining = exists("""
                SELECT 1 FROM shift_budget_publication_operations
                 WHERE user_id = ?1 AND operation_kind = 'RECORD' LIMIT 1
                """, userId);
        return new Erasure(erased, remaining);
    }

    private Tuple lockOrRegisterExecution(ExecutionKey key) {
        mutate("""
                INSERT INTO shift_budget_publication_executions (execution_id, shift_schedule_id, publication_generation)
                VALUES (UUID_TO_BIN(?1), ?2, ?3)
                ON DUPLICATE KEY UPDATE execution_id = execution_id
                """, key.executionId().toString(), key.scheduleId(), key.generation());
        return findExecution(key, true)
                .orElseThrow(() -> new IllegalStateException("公開予算実行の登録を確認できません"));
    }

    private Optional<Tuple> findExecution(ExecutionKey key, boolean lock) {
        String sql = """
                SELECT shift_schedule_id, publication_generation, terminal_outcome, planned_slot_ids
                  FROM shift_budget_publication_executions
                 WHERE execution_id = UUID_TO_BIN(?1)
                """;
        NativeQuery<Tuple> query = entityManager.unwrap(Session.class)
                .createNativeQuery(sql + (lock ? " FOR UPDATE" : ""), Tuple.class)
                .addScalar("shift_schedule_id", Long.class)
                .addScalar("publication_generation", Long.class)
                .addScalar("terminal_outcome", String.class)
                .addScalar("planned_slot_ids", String.class);
        prepare(query, key.executionId().toString());
        return query.getResultList().stream().findFirst();
    }

    private static Completion completionFor(ExecutionKey key, Tuple row) {
        if (key.scheduleId() != row.get("shift_schedule_id", Long.class)
                || key.generation() != row.get("publication_generation", Long.class)) {
            throw new IllegalArgumentException("公開予算実行IDが別の親または公開世代に使用済みです");
        }
        String outcome = row.get("terminal_outcome", String.class);
        return outcome == null ? null : Completion.valueOf(outcome);
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Optional<Attempt> find(UUID attemptId) {
        return findById(attemptId, false);
    }

    /** シフト側の同じ試行IDの予約取得を確認した後に呼ぶ。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Attempt markGranted(UUID attemptId) {
        Attempt attempt = lockAttempt(attemptId);
        if (attempt.state() == State.PENDING) {
            mutate("""
                    UPDATE shift_budget_publication_operations
                       SET state = 'GRANTED', touched_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?1)
                    """, attemptId.toString());
            return lockAttempt(attemptId);
        }
        return attempt;
    }

    /** 実行者の確定と競合した場合は、先に永続化された終端状態を採用する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Attempt abort(UUID attemptId) {
        return abortLocked(lockAttempt(attemptId));
    }

    /**
     * 候補走査後に予約取得や予算確定が進んでいても、行ロックで最新状態を読み直す。
     * 終端状態を返した場合に限り、呼び出し元は予算TXの外でシフト側の予約を閉じられる。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Attempt abortIfStale(UUID attemptId, Instant cutoff) {
        Objects.requireNonNull(cutoff);
        Attempt attempt = lockAttempt(attemptId);
        return attempt.touchedAt().isAfter(cutoff) ? attempt : abortLocked(attempt);
    }

    private Attempt abortLocked(Attempt attempt) {
        if (attempt.state().isTerminal()) {
            return attempt;
        }
        mutate("""
                UPDATE shift_budget_publication_operations SET state = 'ABORTED' WHERE id = UUID_TO_BIN(?1)
                """, attempt.id().toString());
        return lockAttempt(attempt.id());
    }

    /**
     * 呼び出し元が予算の独立TXを開始する。予約済み試行だけが、同じTXの業務更新と確定結果を保存できる。
     * 更新処理はTXを跨がず、シフトなど他領域にも入らない。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Attempt completeInCurrentTransaction(UUID attemptId, Supplier<JsonNode> budgetWrite) {
        Attempt attempt = lockAttempt(attemptId);
        if (attempt.state() != State.GRANTED) {
            return attempt;
        }
        JsonNode result = Objects.requireNonNull(budgetWrite.get(), "公開予算操作の確定結果が必要です");
        if (result.isNull() || result.isMissingNode()) {
            throw new IllegalArgumentException("公開予算操作の確定結果が必要です");
        }
        mutate("""
                UPDATE shift_budget_publication_operations SET state = 'COMMITTED', result = ?1
                 WHERE id = UUID_TO_BIN(?2)
                """, serialize(result), attemptId.toString());
        return lockAttempt(attemptId);
    }

    /** シフト側の同じ試行IDの予約を閉じたことを確認した後に呼ぶ。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Attempt markReleased(UUID attemptId) {
        Attempt attempt = lockAttempt(attemptId);
        if (!attempt.state().isTerminal()) {
            throw new IllegalStateException("終端に達していない公開予算操作は解放できません");
        }
        if (attempt.releasedAt() != null) {
            return attempt;
        }
        mutate("""
                UPDATE shift_budget_publication_operations SET released_at = UTC_TIMESTAMP(6)
                 WHERE id = UUID_TO_BIN(?1)
                """, attemptId.toString());
        return lockAttempt(attemptId);
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public List<Attempt> findUnreleased(int limit) {
        return queryUnreleased(null, limit);
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public List<Attempt> findOpen(int limit) {
        return select(SELECT_ATTEMPT + """
                 WHERE released_at IS NULL AND state IN ('PENDING', 'GRANTED')
                 ORDER BY id LIMIT ?1
                """, requirePositive(limit));
    }

    /** 候補の後にPRIMARYで同じ試行を読み、解放済み状態も再確認する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Attempt readForRecovery(UUID attemptId) {
        return lockAttempt(attemptId);
    }

    /** 未解放の終端を試行IDの排他的な次位置から取得する。候補走査もレプリカに送らない。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Attempt> findUnreleasedAfter(UUID afterId, int limit) {
        return queryUnreleased(afterId, limit);
    }

    private List<Attempt> queryUnreleased(UUID afterId, int limit) {
        if (afterId == null) {
            return select(SELECT_ATTEMPT + """
                     WHERE released_at IS NULL AND state IN ('COMMITTED', 'ABORTED')
                     ORDER BY id LIMIT ?1
                    """, requirePositive(limit));
        }
        return select(SELECT_ATTEMPT + """
                 WHERE released_at IS NULL AND state IN ('COMMITTED', 'ABORTED') AND id > UUID_TO_BIN(?1)
                 ORDER BY id LIMIT ?2
                """, afterId.toString(), requirePositive(limit));
    }

    public record StaleCursor(Instant touchedAt, UUID id) {
        public StaleCursor {
            Objects.requireNonNull(touchedAt);
            Objects.requireNonNull(id);
        }
    }

    /** 同じDB時刻の試行も飛ばさないよう、時刻と試行IDを組にして進める。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Attempt> findStaleOpenAfter(Instant cutoff, StaleCursor after, int limit) {
        return queryStaleOpen(cutoff, after, limit);
    }

    private List<Attempt> queryStaleOpen(Instant cutoff, StaleCursor after, int limit) {
        var cutoffUtc = utcMicros(cutoff);
        if (after == null) {
            return select(SELECT_ATTEMPT + """
                     WHERE state IN ('PENDING', 'GRANTED')
                       AND touched_at <= TIMESTAMPADD(MICROSECOND, ?1, CAST('1970-01-01 00:00:00' AS DATETIME(6)))
                     ORDER BY touched_at, id LIMIT ?2
                    """, cutoffUtc, requirePositive(limit));
        }
        var afterUtc = utcMicros(after.touchedAt());
        return select(SELECT_ATTEMPT + """
                 WHERE state IN ('PENDING', 'GRANTED')
                   AND touched_at <= TIMESTAMPADD(MICROSECOND, ?1, CAST('1970-01-01 00:00:00' AS DATETIME(6)))
                   AND (touched_at > TIMESTAMPADD(MICROSECOND, ?2, CAST('1970-01-01 00:00:00' AS DATETIME(6)))
                     OR (touched_at = TIMESTAMPADD(MICROSECOND, ?3, CAST('1970-01-01 00:00:00' AS DATETIME(6)))
                         AND id > UUID_TO_BIN(?4)))
                 ORDER BY touched_at, id LIMIT ?5
                """, cutoffUtc, afterUtc, afterUtc, after.id().toString(), requirePositive(limit));
    }

    /** 未完了試行を古い順に探すだけで、予約の解放権限は得られない。 */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public List<Attempt> findStaleOpen(Instant cutoff, int limit) {
        return queryStaleOpen(cutoff, null, limit);
    }

    /** 固定UTC境界を数値で渡し、JDBCの日時変換を介さずSQL側でDATETIME(6)と比較する。 */
    private static long utcMicros(Instant instant) {
        Objects.requireNonNull(instant);
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1_000L);
    }

    private static int requirePositive(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("公開予算操作の取得件数は正数が必要です");
        }
        return limit;
    }

    static final class AttemptNotFoundException extends IllegalArgumentException {
        private final UUID attemptId;

        AttemptNotFoundException(UUID attemptId) {
            super("公開予算操作の試行が見つかりません: " + attemptId);
            this.attemptId = attemptId;
        }

        UUID attemptId() {
            return attemptId;
        }
    }

    private Attempt lockAttempt(UUID attemptId) {
        return findById(attemptId, true).orElseThrow(() -> new AttemptNotFoundException(attemptId));
    }

    private Optional<Attempt> findById(UUID attemptId, boolean lock) {
        return select(SELECT_ATTEMPT + " WHERE id = UUID_TO_BIN(?1)" + (lock ? " FOR UPDATE" : ""),
                attemptId.toString()).stream().findFirst();
    }

    private Optional<Attempt> findCurrent(OperationKey key, boolean lock) {
        return select(SELECT_ATTEMPT + BY_CURRENT_KEY + (lock ? " FOR UPDATE" : ""),
                key.executionId().toString(), key.scheduleId(), key.generation(), key.kind().name(),
                key.slotId(), key.userId()).stream().findFirst();
    }

    private List<Attempt> select(String sql, Object... parameters) {
        // DATETIME(6) は DB 内で UTC の相対マイクロ秒にする。セッション/JVM/JDBC の日時変換を通さない。
        NativeQuery<Tuple> query = entityManager.unwrap(Session.class).createNativeQuery(sql, Tuple.class)
                .addScalar("attempt_id", String.class)
                .addScalar("execution_id", String.class)
                .addScalar("shift_schedule_id", Long.class)
                .addScalar("publication_generation", Long.class)
                .addScalar("operation_kind", String.class)
                .addScalar("slot_id", Long.class)
                .addScalar("user_id", Long.class)
                .addScalar("state", String.class)
                .addScalar("result", String.class)
                .addScalar("released_micros", Long.class)
                .addScalar("touched_micros", Long.class);
        prepare(query, parameters);
        return query.getResultList().stream().map(this::read).toList();
    }

    private boolean exists(String sql, Object... parameters) {
        NativeQuery<?> query = entityManager.createNativeQuery(sql).unwrap(NativeQuery.class);
        prepare(query, parameters);
        return !query.getResultList().isEmpty();
    }

    private int mutate(String sql, Object... parameters) {
        NativeQuery<?> query = entityManager.createNativeQuery(sql).unwrap(NativeQuery.class);
        prepare(query, parameters);
        return query.executeUpdate();
    }

    private static void prepare(NativeQuery<?> query, Object... parameters) {
        // 台帳には管理エンティティがない。関係ない予算エンティティを途中でflushせず、従来同様に所有TXの確定に任せる。
        query.addSynchronizedQuerySpace(TABLE);
        query.addSynchronizedQuerySpace(EXECUTION_TABLE);
        for (int i = 0; i < parameters.length; i++) {
            query.setParameter(i + 1, parameters[i]);
        }
    }

    private Attempt read(Tuple row) {
        var key = new OperationKey(UUID.fromString(row.get("execution_id", String.class)),
                row.get("shift_schedule_id", Long.class), row.get("publication_generation", Long.class),
                Kind.valueOf(row.get("operation_kind", String.class)), row.get("slot_id", Long.class),
                row.get("user_id", Long.class));
        String json = row.get("result", String.class);
        Long released = row.get("released_micros", Long.class);
        Instant releasedAt = released == null ? null : Instant.EPOCH.plus(released, ChronoUnit.MICROS);
        return new Attempt(key, UUID.fromString(row.get("attempt_id", String.class)),
                State.valueOf(row.get("state", String.class)), json == null ? null : deserialize(json),
                releasedAt, Instant.EPOCH.plus(row.get("touched_micros", Long.class), ChronoUnit.MICROS));
    }

    private String serialize(JsonNode result) {
        try {
            return objectMapper.writeValueAsString(result);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("公開予算操作の確定結果を保存できません", e);
        }
    }

    private JsonNode deserialize(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("公開予算操作の確定結果を読み込めません", e);
        }
    }
}
