package com.mannschaft.app.auth.service;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 停止を証明できる場合だけ全ページを同一 TX で検算し、DDL 前の証拠を保存する。 */
@Component
final class UserEmailRotationFullVerifier {
    private record Operation(long epoch, String source, String target, String phase, Integer active) { }

    private final UserEmailRotationQuiescence quiescence;
    private final UserEmailRotationState state;
    private final UserEmailRotationPageVerifier pages;
    private final JdbcTemplate jdbc;

    UserEmailRotationFullVerifier(UserEmailRotationQuiescence quiescence, UserEmailRotationState state,
            UserEmailRotationPageVerifier pages, JdbcTemplate jdbc) {
        this.quiescence = quiescence;
        this.state = state;
        this.pages = pages;
        this.jdbc = jdbc;
    }

    void verify(UUID operationId, int pageSize, long expectedCount) {
        if (operationId == null || pageSize < 1 || pageSize > 1000 || expectedCount < 0) {
            throw new IllegalArgumentException("全件検算の指定が不正です");
        }
        // 現段階では常時拒否する。未対応の直接 writer の停止証明は状態行ロックでは代替できない。
        quiescence.requireStopped();
        UserEmailRotationState.Snapshot snapshot = state.lockForVerification();
        if (!"DUAL".equals(snapshot.state())) {
            throw new IllegalStateException("メール照合状態が全件検算に適していません");
        }
        List<Operation> operations = jdbc.query("SELECT source_epoch, source_slot, target_slot, phase, active_key "
                + "FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?) FOR UPDATE",
                (rs, row) -> new Operation(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getObject(5) == null ? null : rs.getInt(5)), operationId.toString());
        if (operations.size() != 1 || operations.get(0).epoch() != snapshot.epoch()
                || !snapshot.slot().name().equals(operations.get(0).source())
                || !snapshot.slot().other().name().equals(operations.get(0).target())
                || !"VERIFY".equals(operations.get(0).phase()) || !Integer.valueOf(1).equals(operations.get(0).active())) {
            throw new IllegalStateException("メール照合の操作進捗が一致しません");
        }
        long verified = 0;
        Long cursor = null;
        boolean more;
        do {
            UserEmailRotationPageVerifier.PageSummary page = pages.verifyPage(snapshot, cursor, pageSize, UserEmailRotationPageVerifier.PendingRule.REQUIRED);
            verified = Math.addExact(verified, page.count());
            cursor = page.lastId();
            more = page.hasMore();
        } while (more);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM users", Long.class);
        if (total == null || total != verified || verified != expectedCount) {
            throw new IllegalStateException("メール照合の全件数が一致しません");
        }
        if (jdbc.update("UPDATE user_email_rotation_operations SET phase = 'VERIFIED', verified_epoch = ?, "
                        + "verified_count = ?, updated_at = UTC_TIMESTAMP(6) "
                        + "WHERE id = UUID_TO_BIN(?) AND active_key = 1 AND phase = 'VERIFY'",
                snapshot.epoch(), verified, operationId.toString()) != 1) {
            throw new IllegalStateException("メール照合の検算結果を保存できません");
        }
    }
}
