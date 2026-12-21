package com.mannschaft.app.auth.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 停止下で検算済み状態を確定し、操作の証拠と照合鍵を同じ TX で昇格する。 */
@Component
final class UserEmailRotationPromotion {
    private final JdbcTemplate jdbc;
    private final UserEmailKeySet keys;
    private final UserEmailRotationState rotation;
    private final UserEmailRotationDdlCheckpoint checkpoints;
    private final UserEmailRotationQuiescence quiescence;
    private final UserEmailRotationPageVerifier verifier;

    UserEmailRotationPromotion(JdbcTemplate jdbc, UserEmailKeySet keys, UserEmailRotationState rotation,
            UserEmailRotationDdlCheckpoint checkpoints, UserEmailRotationQuiescence quiescence,
            UserEmailRotationPageVerifier verifier) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.rotation = rotation;
        this.checkpoints = checkpoints;
        this.quiescence = quiescence;
        this.verifier = verifier;
    }

    long markVerified(UUID operationId, long expectedDualEpoch) {
        if (expectedDualEpoch < 0) throw new IllegalArgumentException("検証世代の指定が不正です");
        if (operationId == null) throw new IllegalArgumentException("検証操作の指定が不正です");
        quiescence.requireStopped();
        var current = rotation.lockForMaintenance();
        long verifiedEpoch = Math.incrementExact(expectedDualEpoch);
        if ("VERIFIED".equals(current.state()) && current.epoch() == verifiedEpoch) {
            rotation.requireMaintenanceKeys(current);
            var operation = UserEmailRotationOperation.lock(jdbc, operationId);
            if (operation.isActiveIn("DDL_APPLIED") && operation.source().equals(current.activeSlot())
                    && operation.target().equals(current.slot().other().name()) && operation.sourceEpoch() == expectedDualEpoch
                    && Long.valueOf(expectedDualEpoch).equals(operation.verifiedEpoch()) && operation.verifiedCount() != null) {
                requireBothConstraints(current);
                return verifiedEpoch;
            }
            throw new IllegalStateException("メール照合の検証済み操作が一致しません");
        }
        var snapshot = checkpoints.requirePromotionEvidence(operationId);
        if (snapshot.epoch() != expectedDualEpoch) throw new IllegalStateException("メール照合世代が一致しません");
        if (jdbc.update("UPDATE user_email_key_metadata SET migration_state = 'VERIFIED', migration_epoch = ? "
                + "WHERE singleton_key = 1", verifiedEpoch) != 1) {
            throw new IllegalStateException("メール照合の検証済み状態を記録できません");
        }
        return verifiedEpoch;
    }

    long promote(UUID operationId, long expectedVerifiedEpoch, String targetKeyId,
            Instant retainUntil, String approvalRef) {
        if (operationId == null || expectedVerifiedEpoch < 1 || targetKeyId == null || !targetKeyId.equals(keys.nextId())
                || retainUntil == null || !isApprovalRef(approvalRef)) {
            throw new IllegalArgumentException("メール照合の昇格指定が不正です");
        }
        var retention = LocalDateTime.ofInstant(retainUntil, ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        long promotedEpoch = Math.incrementExact(expectedVerifiedEpoch);
        if (operation.sourceEpoch() != expectedVerifiedEpoch - 1 || operation.verifiedEpoch() == null
                || operation.verifiedEpoch() != operation.sourceEpoch() || operation.verifiedCount() == null) {
            throw new IllegalStateException("メール照合の昇格証拠が一致しません");
        }
        if ("PROMOTED".equals(snapshot.state()) && snapshot.epoch() == promotedEpoch
                && operation.isActiveIn("PROMOTED") && operation.target().equals(snapshot.activeSlot())
                && operation.source().equals(snapshot.slot().other().name()) && targetKeyId.equals(snapshot.activeKeyId())
                && keys.next("users.email.lookup-key-check:v1").equals(snapshot.activeKeyCheck())
                && keys.currentId().equals(snapshot.pendingKeyId())
                && keys.current("users.email.lookup-key-check:v1").equals(snapshot.pendingKeyCheck())
                && retention.equals(operation.retireAfter()) && approvalRef.equals(operation.approvalRef())) {
            return promotedEpoch;
        }

        rotation.requireMaintenanceKeys(snapshot);
        if (!"VERIFIED".equals(snapshot.state()) || snapshot.epoch() != expectedVerifiedEpoch
                || !operation.isActiveIn("DDL_APPLIED") || !operation.source().equals(snapshot.activeSlot())
                || !operation.target().equals(snapshot.slot().other().name())
                || !targetKeyId.equals(snapshot.pendingKeyId())) {
            throw new IllegalStateException("メール照合の昇格状態または世代が一致しません");
        }
        var now = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
        if (now == null || !retention.isAfter(now)) throw new IllegalArgumentException("旧鍵の保持期限が不正です");
        requireBothConstraints(snapshot);
        verifier.verifyAll(snapshot, false);
        if (jdbc.update("UPDATE user_email_key_metadata m JOIN user_email_rotation_operations o "
                        + "ON o.id = UUID_TO_BIN(?) SET m.migration_state = 'PROMOTED', "
                        + "m.migration_epoch = ?, m.active_slot = ?, m.active_key_id = ?, m.lookup_key_check = ?, "
                        + "m.pending_key_id = ?, m.pending_key_check = ?, o.phase = 'PROMOTED', o.retire_after = ?, "
                        + "o.approval_ref = ?, o.promoted_epoch = ?, o.updated_at = UTC_TIMESTAMP(6) "
                    + "WHERE m.singleton_key = 1 AND o.active_key = 1",
                operationId.toString(), promotedEpoch, operation.target(), snapshot.pendingKeyId(),
                snapshot.pendingKeyCheck(), snapshot.activeKeyId(), snapshot.activeKeyCheck(), retention, approvalRef, promotedEpoch) != 2) {
            throw new IllegalStateException("メール照合の昇格結果を記録できません");
        }
        return promotedEpoch;
    }

    long cutBack(UUID operationId, long expectedEpoch, String previousKeyId, Instant retainUntil, String approvalRef) {
        if (operationId == null || expectedEpoch < 2 || previousKeyId == null || !previousKeyId.equals(keys.nextId())
                || retainUntil == null || !isApprovalRef(approvalRef)) {
            throw new IllegalArgumentException("メール照合の切戻し指定が不正です");
        }
        LocalDateTime retention = LocalDateTime.ofInstant(retainUntil, ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        quiescence.requireStopped();
        var snapshot = rotation.lockForMaintenance();
        var operation = UserEmailRotationOperation.lock(jdbc, operationId);
        long cutBackEpoch = Math.incrementExact(expectedEpoch);
        if ("PROMOTED".equals(snapshot.state()) && operation.isActiveIn("CUT_BACK")
                && snapshot.epoch() == cutBackEpoch && Long.valueOf(cutBackEpoch).equals(operation.promotedEpoch())
                && operation.source().equals(snapshot.activeSlot()) && previousKeyId.equals(snapshot.activeKeyId())
                && keys.next("users.email.lookup-key-check:v1").equals(snapshot.activeKeyCheck())
                && keys.currentId().equals(snapshot.pendingKeyId())
                && keys.current("users.email.lookup-key-check:v1").equals(snapshot.pendingKeyCheck())
                && approvalRef.equals(operation.rollbackRef()) && retention.equals(operation.retireAfter())) {
            return cutBackEpoch;
        }
        rotation.requireMaintenanceKeys(snapshot);
        if (!"PROMOTED".equals(snapshot.state()) || snapshot.epoch() != expectedEpoch
                || !Long.valueOf(expectedEpoch).equals(operation.promotedEpoch()) || !operation.isActiveIn("PROMOTED")
                || !operation.target().equals(snapshot.activeSlot())
                || !operation.source().equals(snapshot.slot().other().name())
                || !previousKeyId.equals(snapshot.pendingKeyId())) {
            throw new IllegalStateException("メール照合の切戻し状態または世代が一致しません");
        }
        var now = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
        if (now == null || operation.retireAfter() == null || !operation.retireAfter().isAfter(now)
                || !retention.isAfter(now)) {
            throw new IllegalStateException("メール照合の切戻し期限または保持期限を満たしていません");
        }
        requireBothConstraints(snapshot);
        verifier.verifyAll(snapshot, false);
        if (jdbc.update("UPDATE user_email_key_metadata m JOIN user_email_rotation_operations o "
                        + "ON o.id = UUID_TO_BIN(?) SET m.migration_epoch = ?, m.active_slot = ?, "
                        + "m.active_key_id = ?, m.lookup_key_check = ?, m.pending_key_id = ?, m.pending_key_check = ?, "
                        + "o.phase = 'CUT_BACK', o.rollback_ref = ?, o.promoted_epoch = ?, o.retire_after = ?, "
                        + "o.updated_at = UTC_TIMESTAMP(6) WHERE m.singleton_key = 1 AND o.active_key = 1",
                operationId.toString(), cutBackEpoch, operation.source(), snapshot.pendingKeyId(), snapshot.pendingKeyCheck(),
                snapshot.activeKeyId(), snapshot.activeKeyCheck(), approvalRef, cutBackEpoch, retention) != 2) {
            throw new IllegalStateException("メール照合の切戻し結果を記録できません");
        }
        return cutBackEpoch;
    }

    static boolean isApprovalRef(String value) {
        return value != null && value.matches("[a-zA-Z0-9._/-]{1,80}");
    }

    private void requireBothConstraints(UserEmailRotationState.Snapshot snapshot) {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, snapshot.slot(), false);
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, snapshot.slot().other(), false);
            return null;
        });
    }
}
