package com.mannschaft.app.payment.api;

import java.sql.Connection;
import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
     * 休止を所有する呼び出し元の確定取引上で読み取り、支払い領域では取引を開始せず状態も変更しない。
     * REPEATABLE READ の取引が確定するまで、新規行や状態変更を待たせる。
     */
    public boolean hasValidPayment(long organizationId, LocalDate businessDate) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !Integer.valueOf(Connection.TRANSACTION_REPEATABLE_READ)
                        .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())) {
            throw new IllegalStateException("支払い保護の判定には主DBの REPEATABLE READ 書込み取引が必要です");
        }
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
