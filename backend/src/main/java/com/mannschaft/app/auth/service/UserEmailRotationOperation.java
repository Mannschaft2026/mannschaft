package com.mannschaft.app.auth.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** 管理操作の進捗。metadata をロックした TX で読み、秘密や照合値は格納しない。 */
record UserEmailRotationOperation(long sourceEpoch, String source, String target, String phase, Integer active,
        Long highWater, Long cursor, Long verifiedEpoch, Long verifiedCount,
        Instant retireAfter, String approvalRef, String oldWriter, String oldHost, String writer, String writerHost,
        Long promotedEpoch, Long retirementEpoch, String discardSlot, String rollbackRef) {

    static UserEmailRotationOperation lock(JdbcTemplate jdbc, UUID id) {
        var rows = jdbc.query("SELECT source_epoch, source_slot, target_slot, phase, active_key, high_water_id, "
                        + "last_committed_id, verified_epoch, verified_count, retire_after, approval_ref, "
                        + "legacy_writer_user, legacy_writer_host, current_writer_user, current_writer_host, "
                        + "promoted_epoch, retirement_epoch, discard_slot, rollback_ref "
                        + "FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?) FOR UPDATE",
                (rs, index) -> new UserEmailRotationOperation(rs.getLong(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getObject(5, Integer.class),
                        rs.getObject(6, Long.class), rs.getObject(7, Long.class), rs.getObject(8, Long.class),
                        rs.getObject(9, Long.class), readUtcDateTime(rs, 10), rs.getString(11),
                        rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getObject(16, Long.class),
                        rs.getObject(17, Long.class), rs.getString(18), rs.getString(19)),
                id.toString());
        if (rows.size() != 1) throw new IllegalStateException("メール照合の操作進捗を取得できません");
        return rows.get(0);
    }

    static Instant databaseNow(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", (rs, index) -> readUtcDateTime(rs, 1));
    }

    private static Instant readUtcDateTime(ResultSet rs, int column) throws SQLException {
        // MySQL の DATETIME 列と UTC_TIMESTAMP は、ここでだけ UTC の瞬間として解釈する。
        LocalDateTime utc = rs.getObject(column, LocalDateTime.class);
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }

    boolean isActiveIn(String expectedPhase) {
        return Integer.valueOf(1).equals(active) && expectedPhase.equals(phase);
    }
}
