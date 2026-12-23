package com.mannschaft.app.payment.api;

import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 組織休止の確定取引で、有効な支払いがあれば組織を保護する。 */
@Component
@NamedInterface("scope-inactivity-archive")
public class OrganizationArchivePaymentCheck {
    private final JdbcTemplate jdbc;

    public OrganizationArchivePaymentCheck(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 支払項目と支払記録の索引範囲を現在読取で確保する。
     * REPEATABLE READ の呼び出し側取引が確定するまで、新規行や状態変更を待たせる。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasValidPayment(long organizationId, LocalDate businessDate) {
        var items = jdbc.query("""
                SELECT id, deleted_at IS NULL, COALESCE(grace_period_days, 0)
                FROM payment_items FORCE INDEX (idx_pi_organization_id)
                WHERE organization_id = ? ORDER BY id FOR SHARE
                """, (rs, row) -> new PaymentItem(rs.getLong(1), rs.getBoolean(2), rs.getInt(3)),
                organizationId);
        for (var item : items) {
            if (!item.active()) {
                continue;
            }
            // 無効な行も取得・ロックする。休止が確定するまで PAID への変更を待たせる。
            var validPayments = jdbc.query("""
                    SELECT status = 'PAID' AND (valid_until IS NULL OR valid_until >= ?)
                    FROM member_payments FORCE INDEX (idx_mp_payment_item)
                    WHERE payment_item_id = ? FOR SHARE
                    """, (rs, row) -> rs.getBoolean(1), businessDate.minusDays(item.graceDays()), item.id());
            if (validPayments.contains(true)) {
                return true;
            }
        }
        return false;
    }

    private record PaymentItem(long id, boolean active, int graceDays) {
    }
}
