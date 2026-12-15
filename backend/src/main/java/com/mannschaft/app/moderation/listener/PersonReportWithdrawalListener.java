package com.mannschaft.app.moderation.listener;

import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import java.nio.ByteBuffer;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 退会受付と同じトランザクションで個人情報を消去する。取消時に復元しない。 */
@Component
@RequiredArgsConstructor
public class PersonReportWithdrawalListener {
    private final JdbcTemplate jdbc;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "退会受付時の人通報の個人情報消去を停止中も必ず実行する")
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onWithdrawal(WithdrawalRequestedEvent event) {
        Long userId = event.getUserId();
        jdbc.update("UPDATE person_report_history SET actor_user_id = NULL WHERE actor_user_id = ?", userId);
        var reportIds = jdbc.query("""
                SELECT id FROM person_reports
                WHERE status = 'OPEN' AND (reporter_user_id = ? OR target_user_id = ?)
                FOR UPDATE
                """, (rs, row) -> rs.getBytes(1), userId, userId);
        for (byte[] reportId : reportIds) {
            var id = UuidV7.generate();
            byte[] idBytes = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                    .putLong(id.getLeastSignificantBits()).array();
            jdbc.update("INSERT INTO person_report_history (id, report_id, actor_user_id, action, created_at, updated_at) VALUES (?, ?, NULL, 'WITHDRAWN', CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))", idBytes, reportId);
        }
        jdbc.update("""
                UPDATE person_reports SET reporter_user_id = NULL, target_user_id = NULL,
                    reason = NULL, description = NULL,
                    status = CASE WHEN status = 'OPEN' THEN 'WITHDRAWN' ELSE status END,
                    updated_at = CURRENT_TIMESTAMP(6)
                WHERE reporter_user_id = ? OR target_user_id = ?
                """, userId, userId);
    }
}
