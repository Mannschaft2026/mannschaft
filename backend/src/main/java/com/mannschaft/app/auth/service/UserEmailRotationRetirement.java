package com.mannschaft.app.auth.service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** 旧スロットの制約変更と値の消去を、明示された停止下で再開できるようにする。 */
@Component
final class UserEmailRotationRetirement {
    record Page(int count, Long lastId, boolean hasMore) { }
    private record Row(long id, String ciphertext, UserEmailLookup.SlotValues lookup) {
        @Override public String toString() { return "Row[redacted]"; }
    }

    private final JdbcTemplate jdbc;
    private final UserEmailRotationState rotation;
    private final UserEmailRotationQuiescence quiescence;
    private final UserEmailRotationPageVerifier verifier;

    UserEmailRotationRetirement(JdbcTemplate jdbc, UserEmailRotationState rotation,
            UserEmailRotationQuiescence quiescence, UserEmailRotationPageVerifier verifier) {
        this.jdbc = jdbc;
        this.rotation = rotation;
        this.quiescence = quiescence;
        this.verifier = verifier;
    }

    long begin(UUID operationId, long expectedPromotedEpoch) {
        validate(operationId, expectedPromotedEpoch, 2);
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        requireDirection(snapshot, operation);
        long retiringEpoch = Math.incrementExact(expectedPromotedEpoch);
        if ("RETIRING".equals(snapshot.state()) && snapshot.epoch() == retiringEpoch
                && operation.sourceEpoch() == expectedPromotedEpoch - 2
                && (operation.isActiveIn("RETIRE_DDL_INTENT") || operation.isActiveIn("CLEAR_OLD"))) {
            rotation.requireRetiring(snapshot);
            return retiringEpoch;
        }
        rotation.requireMaintenanceKeys(snapshot);
        if (!"PROMOTED".equals(snapshot.state()) || snapshot.epoch() != expectedPromotedEpoch
                || operation.sourceEpoch() != expectedPromotedEpoch - 2 || !operation.isActiveIn("PROMOTED")) {
            throw new IllegalStateException("メール照合の廃止状態または世代が一致しません");
        }
        var now = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
        if (now == null || operation.retireAfter() == null || operation.retireAfter().isAfter(now)
                || operation.approvalRef() == null || operation.approvalRef().isBlank()) {
            throw new IllegalStateException("メール照合の保持期限または承認を満たしていません");
        }
        requireSchema(snapshot, false);
        verifier.verifyAll(snapshot, false);
        Long highWater = jdbc.queryForObject("SELECT MAX(id) FROM users", Long.class);
        if (jdbc.update("UPDATE user_email_key_metadata m JOIN user_email_rotation_operations o "
                        + "ON o.id = UUID_TO_BIN(?) SET m.migration_state = 'RETIRING', m.migration_epoch = ?, "
                        + "o.phase = 'RETIRE_DDL_INTENT', o.high_water_id = ?, o.last_committed_id = NULL, "
                        + "o.updated_at = UTC_TIMESTAMP(6) WHERE m.singleton_key = 1 AND o.active_key = 1",
                operationId.toString(), retiringEpoch, highWater) != 2) {
            throw new IllegalStateException("メール照合の廃止開始を記録できません");
        }
        return retiringEpoch;
    }

    void recordOldNullable(UUID operationId, long expectedRetiringEpoch) {
        validate(operationId, expectedRetiringEpoch, 3);
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        requireRetiring(snapshot, operation, expectedRetiringEpoch);
        requireSchema(snapshot, true);
        if (operation.isActiveIn("CLEAR_OLD")) return;
        if (!operation.isActiveIn("RETIRE_DDL_INTENT")
                || jdbc.update("UPDATE user_email_rotation_operations SET phase = 'CLEAR_OLD', "
                        + "updated_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?) AND active_key = 1",
                operationId.toString()) != 1) {
            throw new IllegalStateException("メール照合の廃止 DDL 結果を記録できません");
        }
    }

    Page clearPage(UUID operationId, long expectedRetiringEpoch, int size) {
        validate(operationId, expectedRetiringEpoch, 3);
        if (size < 1 || size > 1000) throw new IllegalArgumentException("メール照合のページ指定が不正です");
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        requireRetiring(snapshot, operation, expectedRetiringEpoch);
        requireClearing(operation);
        requireSchema(snapshot, true);
        if (operation.highWater() == null) return new Page(0, null, false);

        String header = "SELECT id, email_ciphertext, email_lookup, email_lookup_next FROM users WHERE id <= ?";
        String suffix = " ORDER BY id LIMIT ? FOR UPDATE";
        RowMapper<Row> mapper = (rs, index) -> new Row(rs.getLong(1), rs.getString(2),
                new UserEmailLookup.SlotValues(rs.getString(3), rs.getString(4)));
        List<Row> rows = operation.cursor() == null
                ? jdbc.query(header + suffix, mapper, operation.highWater(), size + 1)
                : jdbc.query(header + " AND id > ?" + suffix, mapper, operation.highWater(), operation.cursor(), size + 1);
        int count = Math.min(size, rows.size());
        var oldSlot = snapshot.slot().other();
        String column = oldSlot.column();
        for (int index = 0; index < count; index++) {
            Row row = rows.get(index);
            verifier.verifyRow(snapshot, row.ciphertext(), row.lookup(), UserEmailRotationPageVerifier.PendingRule.OPTIONAL);
            if (row.lookup().at(oldSlot) != null && jdbc.update("UPDATE users SET " + column + " = NULL "
                    + "WHERE id = ? AND " + column + " IS NOT NULL", row.id()) != 1) {
                throw new IllegalStateException("メール照合の廃止件数が一致しません");
            }
        }
        Long lastId = count == 0 ? operation.cursor() : Long.valueOf(rows.get(count - 1).id());
        if (count > 0 && jdbc.update("UPDATE user_email_rotation_operations SET last_committed_id = ?, "
                        + "updated_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?) AND active_key = 1",
                lastId, operationId.toString()) != 1) {
            throw new IllegalStateException("メール照合の廃止進捗を記録できません");
        }
        return new Page(count, lastId, rows.size() > count);
    }

    long finish(UUID operationId, long expectedRetiringEpoch) {
        validate(operationId, expectedRetiringEpoch, 3);
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        long singleEpoch = Math.incrementExact(expectedRetiringEpoch);
        requireDirection(snapshot, operation);
        if ("SINGLE".equals(snapshot.state()) && snapshot.epoch() == singleEpoch
                && operation.sourceEpoch() == expectedRetiringEpoch - 3
                && operation.active() == null && "DONE".equals(operation.phase())) {
            rotation.requireLookupState(snapshot);
            requireSchema(snapshot, true);
            return singleEpoch;
        }
        requireRetiring(snapshot, operation, expectedRetiringEpoch);
        requireClearing(operation);
        requireSchema(snapshot, true);
        verifier.verifyAll(snapshot, true);
        if (jdbc.update("UPDATE user_email_key_metadata m JOIN user_email_rotation_operations o "
                        + "ON o.id = UUID_TO_BIN(?) SET m.migration_state = 'SINGLE', m.migration_epoch = ?, "
                        + "m.pending_key_id = NULL, m.pending_key_check = NULL, o.phase = 'DONE', o.active_key = NULL, "
                        + "o.updated_at = UTC_TIMESTAMP(6) WHERE m.singleton_key = 1 AND o.active_key = 1",
                operationId.toString(), singleEpoch) != 2) {
            throw new IllegalStateException("メール照合の廃止完了を記録できません");
        }
        return singleEpoch;
    }

    private void requireRetiring(UserEmailRotationState.Snapshot snapshot,
            UserEmailRotationOperation operation, long expectedEpoch) {
        rotation.requireRetiring(snapshot);
        requireDirection(snapshot, operation);
        if (snapshot.epoch() != expectedEpoch || operation.sourceEpoch() != expectedEpoch - 3) {
            throw new IllegalStateException("メール照合の廃止世代が一致しません");
        }
    }

    private static void requireClearing(UserEmailRotationOperation operation) {
        Long limit = operation.highWater();
        Long cursor = operation.cursor();
        if (!operation.isActiveIn("CLEAR_OLD") || (limit != null && limit < 0)
                || (cursor != null && (limit == null || cursor < 0 || cursor > limit))) {
            throw new IllegalStateException("メール照合の廃止進捗が一致しません");
        }
    }

    private static void requireDirection(UserEmailRotationState.Snapshot snapshot,
            UserEmailRotationOperation operation) {
        if (!operation.target().equals(snapshot.activeSlot())
                || !operation.source().equals(snapshot.slot().other().name())) {
            throw new IllegalStateException("メール照合の廃止スロットが一致しません");
        }
    }

    private void requireSchema(UserEmailRotationState.Snapshot snapshot, boolean oldNullable) {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, snapshot.slot(), false);
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, snapshot.slot().other(), oldNullable);
            return null;
        });
    }

    private static void validate(UUID operationId, long epoch, long minimumEpoch) {
        if (operationId == null || epoch < minimumEpoch) {
            throw new IllegalArgumentException("メール照合の廃止指定が不正です");
        }
    }
}
