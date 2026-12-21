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
        long retiringEpoch = Math.incrementExact(expectedPromotedEpoch);
        if (isResuming(snapshot, operation, retiringEpoch, "RETIRE_DDL_INTENT", "CLEAR_OLD")) return retiringEpoch;
        rotation.requireMaintenanceKeys(snapshot);
        boolean directionMatches = operation.isActiveIn("PROMOTED") && operation.target().equals(snapshot.activeSlot())
                || operation.isActiveIn("CUT_BACK") && operation.source().equals(snapshot.activeSlot());
        if (!"PROMOTED".equals(snapshot.state()) || snapshot.epoch() != expectedPromotedEpoch
                || !Long.valueOf(expectedPromotedEpoch).equals(operation.promotedEpoch()) || !directionMatches) {
            throw new IllegalStateException("メール照合の廃止状態または世代が一致しません");
        }
        var now = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
        if (now == null || operation.retireAfter() == null || operation.retireAfter().isAfter(now)
                || operation.approvalRef() == null || operation.approvalRef().isBlank()) {
            throw new IllegalStateException("メール照合の保持期限または承認を満たしていません");
        }
        requireSchema(snapshot, false);
        verifier.verifyAll(snapshot, false);
        return startDisposal(operationId, snapshot, retiringEpoch, "RETIRE_DDL_INTENT", null);
    }

    long abort(UUID operationId, long expectedEpoch, String approvalRef) {
        validate(operationId, expectedEpoch, 1);
        if (!UserEmailRotationPromotion.isApprovalRef(approvalRef)) {
            throw new IllegalArgumentException("メール照合の中止承認が不正です");
        }
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        long retiringEpoch = Math.incrementExact(expectedEpoch);
        if (isResuming(snapshot, operation, retiringEpoch, "ABORT_DDL_INTENT", "CLEAR_ABORT")) {
            if (!approvalRef.equals(operation.rollbackRef())) throw new IllegalStateException("中止承認が一致しません");
            return retiringEpoch;
        }
        rotation.requireMaintenanceKeys(snapshot);
        boolean dual = "DUAL".equals(snapshot.state()) && operation.sourceEpoch() == expectedEpoch
                && (operation.isActiveIn("BACKFILL") || operation.isActiveIn("VERIFIED")
                    || operation.isActiveIn("DDL_INTENT") || operation.isActiveIn("DDL_APPLIED"));
        boolean verified = "VERIFIED".equals(snapshot.state()) && operation.sourceEpoch() == expectedEpoch - 1
                && operation.isActiveIn("DDL_APPLIED");
        if ((!dual && !verified) || snapshot.epoch() != expectedEpoch
                || !operation.source().equals(snapshot.activeSlot())
                || !operation.target().equals(snapshot.slot().other().name())) {
            throw new IllegalStateException("メール照合の中止状態または世代が一致しません");
        }
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, snapshot.slot(), false);
            var pending = snapshot.slot().other();
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, pending,
                    UserEmailRotationSchemaCheck.isNullable(connection, pending));
            return null;
        });
        // 中止では選択していない版に不整合があっても、残す現行版だけを検算してからその版を消去する。
        verifier.verifyAll(snapshot, UserEmailRotationPageVerifier.PendingRule.ACTIVE_ONLY);
        return startDisposal(operationId, snapshot, retiringEpoch, "ABORT_DDL_INTENT", approvalRef);
    }

    private boolean isResuming(UserEmailRotationState.Snapshot snapshot, UserEmailRotationOperation operation,
            long epoch, String intent, String clearing) {
        if (!"RETIRING".equals(snapshot.state()) || snapshot.epoch() != epoch
                || (!operation.isActiveIn(intent) && !operation.isActiveIn(clearing))) return false;
        requireRetiring(snapshot, operation, epoch);
        return true;
    }

    private long startDisposal(UUID id, UserEmailRotationState.Snapshot snapshot, long epoch,
            String phase, String approvalRef) {
        Long highWater = jdbc.queryForObject("SELECT MAX(id) FROM users", Long.class);
        if (jdbc.update("UPDATE user_email_key_metadata m JOIN user_email_rotation_operations o "
                        + "ON o.id = UUID_TO_BIN(?) SET m.migration_state = 'RETIRING', m.migration_epoch = ?, "
                        + "o.phase = ?, o.retirement_epoch = ?, o.discard_slot = ?, o.high_water_id = ?, "
                        + "o.last_committed_id = NULL, o.rollback_ref = COALESCE(?, o.rollback_ref), "
                        + "o.updated_at = UTC_TIMESTAMP(6) WHERE m.singleton_key = 1 AND o.active_key = 1",
                id.toString(), epoch, phase, epoch, snapshot.slot().other().name(), highWater, approvalRef) != 2) {
            throw new IllegalStateException("メール照合の廃止開始を記録できません");
        }
        return epoch;
    }

    record NullablePlan(UserEmailLookup.Slot slot, boolean applied) { }

    NullablePlan planOldNullable(UUID id, long epoch) {
        validate(id, epoch, 2);
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, id);
        requireRetiring(snapshot, operation, epoch);
        boolean applied = operation.isActiveIn("CLEAR_OLD") || operation.isActiveIn("CLEAR_ABORT");
        if (!applied && !operation.isActiveIn("RETIRE_DDL_INTENT") && !operation.isActiveIn("ABORT_DDL_INTENT")) {
            throw new IllegalStateException("メール照合の廃止 DDL 進捗が一致しません");
        }
        return new NullablePlan(snapshot.slot().other(), applied);
    }

    void recordOldNullable(UUID operationId, long expectedRetiringEpoch) {
        validate(operationId, expectedRetiringEpoch, 2);
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        requireRetiring(snapshot, operation, expectedRetiringEpoch);
        requireSchema(snapshot, true);
        if (operation.isActiveIn("CLEAR_OLD") || operation.isActiveIn("CLEAR_ABORT")) return;
        String next = switch (operation.phase()) {
            case "RETIRE_DDL_INTENT" -> "CLEAR_OLD";
            case "ABORT_DDL_INTENT" -> "CLEAR_ABORT";
            default -> throw new IllegalStateException("メール照合の廃止 DDL 進捗が一致しません");
        };
        if (jdbc.update("UPDATE user_email_rotation_operations SET phase = ?, "
                        + "updated_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?) AND active_key = 1",
                next, operationId.toString()) != 1) {
            throw new IllegalStateException("メール照合の廃止 DDL 結果を記録できません");
        }
    }

    Page clearPage(UUID operationId, long expectedRetiringEpoch, int size) {
        validate(operationId, expectedRetiringEpoch, 2);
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
        var rule = operation.isActiveIn("CLEAR_ABORT") ? UserEmailRotationPageVerifier.PendingRule.ACTIVE_ONLY
                : UserEmailRotationPageVerifier.PendingRule.OPTIONAL;
        for (int index = 0; index < count; index++) {
            Row row = rows.get(index);
            verifier.verifyRow(snapshot, row.ciphertext(), row.lookup(), rule);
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
        validate(operationId, expectedRetiringEpoch, 2);
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        long singleEpoch = Math.incrementExact(expectedRetiringEpoch);
        requireSlot(snapshot, operation);
        if ("SINGLE".equals(snapshot.state()) && snapshot.epoch() == singleEpoch
                && Long.valueOf(expectedRetiringEpoch).equals(operation.retirementEpoch())
                && operation.active() == null && ("DONE".equals(operation.phase()) || "CANCELED".equals(operation.phase()))) {
            rotation.requireLookupState(snapshot);
            requireSchema(snapshot, true);
            return singleEpoch;
        }
        requireRetiring(snapshot, operation, expectedRetiringEpoch);
        requireClearing(operation);
        requireSchema(snapshot, true);
        verifier.verifyAll(snapshot, true);
        String finalPhase = operation.isActiveIn("CLEAR_ABORT") ? "CANCELED" : "DONE";
        if (jdbc.update("UPDATE user_email_key_metadata m JOIN user_email_rotation_operations o "
                        + "ON o.id = UUID_TO_BIN(?) SET m.migration_state = 'SINGLE', m.migration_epoch = ?, "
                        + "m.pending_key_id = NULL, m.pending_key_check = NULL, o.phase = ?, o.active_key = NULL, "
                        + "o.updated_at = UTC_TIMESTAMP(6) WHERE m.singleton_key = 1 AND o.active_key = 1",
                operationId.toString(), singleEpoch, finalPhase) != 2) {
            throw new IllegalStateException("メール照合の廃止完了を記録できません");
        }
        return singleEpoch;
    }

    private void requireRetiring(UserEmailRotationState.Snapshot snapshot,
            UserEmailRotationOperation operation, long expectedEpoch) {
        rotation.requireRetiring(snapshot);
        requireSlot(snapshot, operation);
        if (snapshot.epoch() != expectedEpoch || !Long.valueOf(expectedEpoch).equals(operation.retirementEpoch())) {
            throw new IllegalStateException("メール照合の廃止世代が一致しません");
        }
    }

    private static void requireClearing(UserEmailRotationOperation operation) {
        Long limit = operation.highWater();
        Long cursor = operation.cursor();
        if ((!operation.isActiveIn("CLEAR_OLD") && !operation.isActiveIn("CLEAR_ABORT")) || (limit != null && limit < 0)
                || (cursor != null && (limit == null || cursor < 0 || cursor > limit))) {
            throw new IllegalStateException("メール照合の廃止進捗が一致しません");
        }
    }

    private static void requireSlot(UserEmailRotationState.Snapshot snapshot, UserEmailRotationOperation operation) {
        if (!snapshot.slot().other().name().equals(operation.discardSlot())) {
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
