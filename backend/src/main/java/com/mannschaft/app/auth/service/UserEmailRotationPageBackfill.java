package com.mannschaft.app.auth.service;

import com.mannschaft.app.common.EncryptionService;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** 状態行→進捗行→利用者ID順にロックし、ページ補完と進捗を同じTXで更新する。 */
@Component
final class UserEmailRotationPageBackfill {
    private static final int MAX_BATCH_SIZE = 1000;

    record PageSummary(int count, Long lastId, boolean hasMore) { }
    private record Operation(long epoch, String source, String target, String phase,
            Long highWater, Long cursor, Integer activeKey) { }
    private record Row(long id, String ciphertext, String a, String b) {
        @Override public String toString() { return "Row[redacted]"; }
    }

    private final JdbcTemplate jdbc;
    private final UserEmailLookup lookup;
    private final EncryptionService encryption;
    private final UserEmailRotationState state;

    UserEmailRotationPageBackfill(JdbcTemplate jdbc, UserEmailLookup lookup, EncryptionService encryption,
            UserEmailRotationState state) {
        this.jdbc = jdbc;
        this.lookup = lookup;
        this.encryption = encryption;
        this.state = state;
    }

    /** 呼出し側が実 JPA TX を開始し、ページ単位で commit / rollback する。 */
    PageSummary backfillPage(UUID operationId, int batchSize) {
        if (operationId == null || batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("ページ指定が不正です");
        }
        return backfillPage(operationId, batchSize, state.lockForWriter());
    }

    PageSummary backfillPage(UUID operationId, int batchSize, UserEmailRotationState.Snapshot snapshot) {
        if (!"DUAL".equals(snapshot.state())) {
            throw new IllegalStateException("メール照合状態がページ補完に適していません");
        }
        UserEmailLookup.Slot source = snapshot.slot();
        UserEmailLookup.Slot target = source.other();
        List<Operation> operations = jdbc.query("SELECT source_epoch, source_slot, target_slot, phase, "
                        + "high_water_id, last_committed_id, active_key FROM user_email_rotation_operations "
                        + "WHERE id = UUID_TO_BIN(?) FOR UPDATE", (rs, index) -> new Operation(
                        rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        nullableLong(rs.getObject(5)), nullableLong(rs.getObject(6)),
                        rs.getObject(7) == null ? null : rs.getInt(7)), operationId.toString());
        if (operations.size() != 1) throw new IllegalStateException("メール照合の操作進捗を取得できません");
        Operation operation = operations.get(0);
        if (operation.epoch() != snapshot.epoch() || !source.name().equals(operation.source())
                || !target.name().equals(operation.target()) || !"BACKFILL".equals(operation.phase())
                || !Integer.valueOf(1).equals(operation.activeKey())
                || (operation.highWater() == null && operation.cursor() != null)
                || (operation.highWater() != null && operation.highWater() < 0)
                || (operation.cursor() != null && (operation.cursor() < 0
                || operation.cursor() > operation.highWater()))) {
            throw new IllegalStateException("メール照合の操作進捗が一致しません");
        }
        if (operation.highWater() == null) return new PageSummary(0, null, false);
        String select = "SELECT id, email_ciphertext, email_lookup, email_lookup_next FROM users WHERE ";
        String end = " ORDER BY id LIMIT ? FOR UPDATE";
        RowMapper<Row> mapper = (rs, index) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4));
        List<Row> rows = operation.cursor() == null
                ? jdbc.query(select + "id <= ?" + end, mapper, operation.highWater(), batchSize + 1)
                : jdbc.query(select + "id > ? AND id <= ?" + end, mapper,
                        operation.cursor(), operation.highWater(), batchSize + 1);
        int count = Math.min(rows.size(), batchSize);
        for (int i = 0; i < count; i++) {
            Row row = rows.get(i);
            var stored = new UserEmailLookup.SlotValues(row.a(), row.b());
            if (row.ciphertext() == null || stored.at(source) == null) {
                throw new IllegalStateException("メール照合値が欠落しています");
            }
            String email = encryption.decrypt(row.ciphertext());
            UserEmailLookup.SlotValues expected = lookup.dualValues(email, source);
            String currentTarget = stored.at(target);
            if (email == null || !Objects.equals(expected.at(source), stored.at(source))
                    || (currentTarget != null && !Objects.equals(expected.at(target), currentTarget))) {
                throw new IllegalStateException("メール照合値が一致しません");
            }
            String targetColumn = target.column();
            if (currentTarget == null && jdbc.update("UPDATE users SET " + targetColumn + " = ? "
                    + "WHERE id = ? AND " + targetColumn + " IS NULL", expected.at(target), row.id()) != 1) {
                throw new IllegalStateException("メール照合値の補完件数が不正です");
            }
        }
        Long lastId = count == 0 ? operation.cursor() : Long.valueOf(rows.get(count - 1).id());
        if (count > 0 && jdbc.update("UPDATE user_email_rotation_operations SET last_committed_id = ?, "
                        + "updated_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?) AND active_key = 1",
                lastId, operationId.toString()) != 1) {
            throw new IllegalStateException("メール照合の進捗更新件数が不正です");
        }
        return new PageSummary(count, lastId, rows.size() > batchSize);
    }

    private static Long nullableLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }
}
