package com.mannschaft.app.auth.service;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** DDL 前後の記録境界。DDL 自体は実行しない。 */
@Component
final class UserEmailRotationDdlCheckpoint {
    private record Operation(long sourceEpoch, Long verifiedEpoch, Long verifiedCount,
            String source, String target, String phase, Integer active) { }
    private record Counts(long total, long populated) { }

    private final UserEmailRotationQuiescence quiescence;
    private final UserEmailRotationState state;
    private final JdbcTemplate jdbc;

    UserEmailRotationDdlCheckpoint(UserEmailRotationQuiescence quiescence,
            UserEmailRotationState state, JdbcTemplate jdbc) {
        this.quiescence = quiescence;
        this.state = state;
        this.jdbc = jdbc;
    }

    void recordIntent(UUID operationId) {
        advance(operationId, "VERIFIED", "DDL_INTENT", false);
    }

    void recordApplied(UUID operationId) {
        advance(operationId, "DDL_INTENT", "DDL_APPLIED", true);
    }

    private void advance(UUID operationId, String expectedPhase, String nextPhase, boolean requireSchema) {
        requireEvidence(operationId, expectedPhase, requireSchema);
        if (jdbc.update("UPDATE user_email_rotation_operations SET phase = ?, updated_at = UTC_TIMESTAMP(6) "
                        + "WHERE id = UUID_TO_BIN(?) AND active_key = 1 AND phase = ?",
                nextPhase, operationId.toString(), expectedPhase) != 1) {
            throw new IllegalStateException("メール照合の DDL 進捗を記録できません");
        }
    }

    /** ロックは呼出し元の TX 終了まで保持する。 */
    UserEmailRotationState.Snapshot requirePromotionEvidence(UUID operationId) {
        return requireEvidence(operationId, "DDL_APPLIED", true);
    }

    private UserEmailRotationState.Snapshot requireEvidence(UUID operationId, String expectedPhase, boolean requireSchema) {
        if (operationId == null) throw new IllegalArgumentException("メール照合の操作指定が不正です");
        // 停止証明は未実装につき本番では常時拒否する。DDL と昇格を実行する経路は持たない。
        quiescence.requireStopped();
        UserEmailRotationState.Snapshot snapshot = state.lockForVerification();
        if (!"DUAL".equals(snapshot.state())) {
            throw new IllegalStateException("メール照合状態が DDL 記録に適していません");
        }
        List<Operation> rows = jdbc.query("SELECT source_epoch, verified_epoch, verified_count, source_slot, "
                        + "target_slot, phase, active_key FROM user_email_rotation_operations "
                        + "WHERE id = UUID_TO_BIN(?) FOR UPDATE", (rs, row) -> new Operation(rs.getLong(1),
                        number(rs.getObject(2)), number(rs.getObject(3)), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getObject(7) == null ? null : rs.getInt(7)), operationId.toString());
        if (rows.size() != 1) throw new IllegalStateException("メール照合の操作進捗を取得できません");
        Operation operation = rows.get(0);
        UserEmailLookup.Slot source = snapshot.slot();
        UserEmailLookup.Slot target = source.other();
        if (operation.sourceEpoch() != snapshot.epoch() || operation.verifiedEpoch() == null
                || operation.verifiedEpoch() != snapshot.epoch() || operation.verifiedCount() == null
                || !source.name().equals(operation.source()) || !target.name().equals(operation.target())
                || !expectedPhase.equals(operation.phase()) || !Integer.valueOf(1).equals(operation.active())) {
            throw new IllegalStateException("メール照合の操作進捗が一致しません");
        }
        Counts counts = jdbc.queryForObject("SELECT COUNT(*), COUNT(" + target.column() + ") FROM users",
                (rs, row) -> new Counts(rs.getLong(1), rs.getLong(2)));
        if (counts == null || counts.total() != operation.verifiedCount() || counts.populated() != counts.total()) {
            throw new IllegalStateException("メール照合の件数または欠損が一致しません");
        }
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, source, false);
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, target, !requireSchema);
            return null;
        });
        return snapshot;
    }

    private static Long number(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }
}
