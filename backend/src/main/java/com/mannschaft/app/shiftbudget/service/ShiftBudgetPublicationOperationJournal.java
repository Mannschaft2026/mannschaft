package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 公開世代の予算操作を試行ごとに記録し、再配送・中止・予約解放を判定する。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublicationOperationJournal {

    private static final String SELECT_ATTEMPT = """
            SELECT BIN_TO_UUID(id) AS attempt_id, BIN_TO_UUID(execution_id) AS execution_id,
                   shift_schedule_id, publication_generation, operation_kind, slot_id, user_id,
                   state, result, released_at, touched_at
              FROM shift_budget_publication_operations
            """;
    private static final String BY_CURRENT_KEY = """
             WHERE execution_id = UUID_TO_BIN(?) AND shift_schedule_id = ? AND publication_generation = ?
               AND operation_kind = ? AND slot_id = ? AND user_id = ? AND current_key = 1
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public enum Kind { CLEANUP, RECORD }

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
            if (scheduleId <= 0 || generation < 0
                    || (kind == Kind.CLEANUP && (slotId != 0 || userId != 0))
                    || (kind == Kind.RECORD && (slotId <= 0 || userId <= 0))) {
                throw new IllegalArgumentException("公開予算操作のキーが不正です");
            }
        }

        public static OperationKey cleanup(UUID executionId, long scheduleId, long generation) {
            return new OperationKey(executionId, scheduleId, generation, Kind.CLEANUP, 0, 0);
        }

        public static OperationKey record(UUID executionId, long scheduleId, long generation, long slotId, long userId) {
            return new OperationKey(executionId, scheduleId, generation, Kind.RECORD, slotId, userId);
        }
    }

    public record Attempt(
            OperationKey key, UUID id, State state, JsonNode result, LocalDateTime releasedAt, Instant touchedAt) {}

    /**
     * 同じ試行IDの再読では中止済みの試行もそのまま返す。異なる試行IDでは、業務キーを占有する
     * 未中止の行を返す。中止済みの試行IDは再利用しない。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Attempt begin(OperationKey key, UUID attemptId) {
        if (key.kind() == Kind.RECORD) {
            OperationKey cleanup = OperationKey.cleanup(key.executionId(), key.scheduleId(), key.generation());
            if (findCurrent(cleanup, false).filter(attempt -> attempt.state() == State.COMMITTED).isEmpty()) {
                throw new IllegalStateException("公開清掃の確定結果がありません");
            }
        }
        jdbc.update("""
                INSERT INTO shift_budget_publication_operations
                    (id, execution_id, shift_schedule_id, publication_generation, operation_kind, slot_id, user_id, state, touched_at)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), ?, ?, ?, ?, ?, 'PENDING', UTC_TIMESTAMP(6))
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

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Optional<Attempt> find(UUID attemptId) {
        return findById(attemptId, false);
    }

    /** シフト側の同じ試行IDの予約取得を確認した後に呼ぶ。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Attempt markGranted(UUID attemptId) {
        Attempt attempt = lockAttempt(attemptId);
        if (attempt.state() == State.PENDING) {
            jdbc.update("""
                    UPDATE shift_budget_publication_operations
                       SET state = 'GRANTED', touched_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?)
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
        jdbc.update("""
                UPDATE shift_budget_publication_operations SET state = 'ABORTED' WHERE id = UUID_TO_BIN(?)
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
        jdbc.update("""
                UPDATE shift_budget_publication_operations SET state = 'COMMITTED', result = ?
                 WHERE id = UUID_TO_BIN(?)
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
        jdbc.update("""
                UPDATE shift_budget_publication_operations SET released_at = UTC_TIMESTAMP(6)
                 WHERE id = UUID_TO_BIN(?)
                """, attemptId.toString());
        return lockAttempt(attemptId);
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public List<Attempt> findUnreleased(int limit) {
        return queryUnreleased(null, limit);
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public List<Attempt> findOpen(int limit) {
        return jdbc.query(SELECT_ATTEMPT + """
                 WHERE released_at IS NULL AND state IN ('PENDING', 'GRANTED')
                 ORDER BY id LIMIT ?
                """, this::read, requirePositive(limit));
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
            return jdbc.query(SELECT_ATTEMPT + """
                     WHERE released_at IS NULL AND state IN ('COMMITTED', 'ABORTED')
                     ORDER BY id LIMIT ?
                    """, this::read, requirePositive(limit));
        }
        return jdbc.query(SELECT_ATTEMPT + """
                 WHERE released_at IS NULL AND state IN ('COMMITTED', 'ABORTED') AND id > UUID_TO_BIN(?)
                 ORDER BY id LIMIT ?
                """, this::read, afterId.toString(), requirePositive(limit));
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
            return jdbc.query(SELECT_ATTEMPT + """
                     WHERE state IN ('PENDING', 'GRANTED')
                   AND touched_at <= TIMESTAMPADD(MICROSECOND, ?, CAST('1970-01-01 00:00:00' AS DATETIME(6)))
                     ORDER BY touched_at, id LIMIT ?
                    """, this::read, cutoffUtc, requirePositive(limit));
        }
        var afterUtc = utcMicros(after.touchedAt());
        return jdbc.query(SELECT_ATTEMPT + """
                 WHERE state IN ('PENDING', 'GRANTED')
                   AND touched_at <= TIMESTAMPADD(MICROSECOND, ?, CAST('1970-01-01 00:00:00' AS DATETIME(6)))
                   AND (touched_at > TIMESTAMPADD(MICROSECOND, ?, CAST('1970-01-01 00:00:00' AS DATETIME(6)))
                     OR (touched_at = TIMESTAMPADD(MICROSECOND, ?, CAST('1970-01-01 00:00:00' AS DATETIME(6)))
                         AND id > UUID_TO_BIN(?)))
                 ORDER BY touched_at, id LIMIT ?
                """, this::read, cutoffUtc, afterUtc, afterUtc, after.id().toString(), requirePositive(limit));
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

    private Attempt lockAttempt(UUID attemptId) {
        return findById(attemptId, true).orElseThrow(() -> new IllegalArgumentException("公開予算操作の試行が見つかりません"));
    }

    private Optional<Attempt> findById(UUID attemptId, boolean lock) {
        return jdbc.query(SELECT_ATTEMPT + " WHERE id = UUID_TO_BIN(?)" + (lock ? " FOR UPDATE" : ""),
                this::read, attemptId.toString()).stream().findFirst();
    }

    private Optional<Attempt> findCurrent(OperationKey key, boolean lock) {
        return jdbc.query(SELECT_ATTEMPT + BY_CURRENT_KEY + (lock ? " FOR UPDATE" : ""), this::read,
                key.executionId().toString(), key.scheduleId(), key.generation(), key.kind().name(),
                key.slotId(), key.userId()).stream().findFirst();
    }

    private Attempt read(ResultSet rs, int row) throws SQLException {
        var key = new OperationKey(UUID.fromString(rs.getString("execution_id")), rs.getLong("shift_schedule_id"),
                rs.getLong("publication_generation"), Kind.valueOf(rs.getString("operation_kind")),
                rs.getLong("slot_id"), rs.getLong("user_id"));
        String json = rs.getString("result");
        return new Attempt(key, UUID.fromString(rs.getString("attempt_id")), State.valueOf(rs.getString("state")),
                json == null ? null : deserialize(json), rs.getObject("released_at", LocalDateTime.class),
                rs.getObject("touched_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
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
