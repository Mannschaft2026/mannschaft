package com.mannschaft.app.personreport.listener;

import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.auth.service.UserRowLockService;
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
    private final UserRowLockService userRowLockService;

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onWithdrawal(WithdrawalRequestedEvent event) {
        Long userId = event.getUserId();
        // 受付も両当事者の users 行を保持する。退会の commit まで同じロックを保持する。
        userRowLockService.lock(userId);
        jdbc.update("UPDATE person_report_history SET actor_user_id = NULL WHERE actor_user_id = ?", userId);
        jdbc.update("""
                INSERT INTO person_report_history (report_id, actor_user_id, action, created_at)
                SELECT id, NULL, 'WITHDRAWN', CURRENT_TIMESTAMP(6) FROM person_reports
                WHERE status = 'OPEN' AND (reporter_user_id = ? OR target_user_id = ?)
                """, userId, userId);
        jdbc.update("""
                UPDATE person_reports SET reporter_user_id = NULL, target_user_id = NULL,
                    reason = NULL, description = NULL,
                    status = CASE WHEN status = 'OPEN' THEN 'WITHDRAWN' ELSE status END,
                    updated_at = CURRENT_TIMESTAMP(6)
                WHERE reporter_user_id = ? OR target_user_id = ?
                """, userId, userId);
    }
}
