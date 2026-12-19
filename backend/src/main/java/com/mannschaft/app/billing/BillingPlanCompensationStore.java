package com.mannschaft.app.billing;

import org.springframework.jdbc.core.JdbcTemplate;

/** 未配線の保存足場。署名検証・所有権・全明細の照合と切替不能の確証は呼出側の責務。 */
final class BillingPlanCompensationStore {
    private final JdbcTemplate jdbc;
    BillingPlanCompensationStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    record Snapshot(String state, String paidEvent, String switchKey, String refundKey, String refundRef) { }
    Snapshot read(String id) {
        return jdbc.queryForObject("SELECT state, paid_event_ref, switch_key, refund_key, refund_ref FROM billing_plan_compensation_attempts WHERE operation_id=?",
                (rs, row) -> new Snapshot(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)), id);
    }

    void create(String id, String contract, String customer, String subscription, String invoice, String intent, String method, long amount, String currency) {
        jdbc.update("""
                INSERT INTO billing_plan_compensation_attempts
                (operation_id, state, contract_ref, customer_ref, subscription_ref, invoice_ref, intent_ref, payment_method_ref, amount, currency)
                VALUES (?, 'WAITING_PAYMENT', ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, contract, customer, subscription, invoice, intent, method, amount, currency);
    }

    /** 呼出元は署名付きイベントの真正性と全明細を先に照合する。 */
    boolean recordPaid(String id, String event, String contract, String customer, String subscription, String invoice, String intent, String method, long amount, String currency) {
        return jdbc.update("""
                UPDATE billing_plan_compensation_attempts SET state='PAID', paid_event_ref=?
                WHERE operation_id=? AND state='WAITING_PAYMENT' AND contract_ref=? AND customer_ref=? AND subscription_ref=? AND invoice_ref=? AND intent_ref=?
                  AND payment_method_ref=? AND amount=? AND currency=?
                """, event, id, contract, customer, subscription, invoice, intent, method, amount, currency) == 1;
    }
    boolean recordedPaidMatches(String id, String event, String contract, String customer, String subscription,
                                String invoice, String intent, String method, long amount, String currency) {
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM billing_plan_compensation_attempts WHERE operation_id=? AND paid_event_ref=?
                  AND contract_ref=? AND customer_ref=? AND subscription_ref=? AND invoice_ref=? AND intent_ref=?
                  AND payment_method_ref=? AND amount=? AND currency=? AND state <> 'WAITING_PAYMENT'
                """, Integer.class, id, event, contract, customer, subscription, invoice, intent, method, amount, currency);
        return n != null && n == 1;
    }
    boolean startSwitch(String id, String key) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='SWITCH_CALLING', switch_key=? WHERE operation_id=? AND state='PAID'", key, id) == 1;
    }
    boolean switchUnknown(String id, String key) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='SWITCH_UNKNOWN' WHERE operation_id=? AND state='SWITCH_CALLING' AND switch_key=?", id, key) == 1;
    }
    /** 照合で切替が確実に不可能と証明された場合のみ呼ぶ。単なる失敗や timeout は対象外。 */
    boolean switchImpossible(String id, String key) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='SWITCH_IMPOSSIBLE' WHERE operation_id=? AND state='SWITCH_UNKNOWN' AND switch_key=?", id, key) == 1;
    }
    boolean startRefund(String id, String key) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='REFUND_CALLING', refund_key=? WHERE operation_id=? AND state='SWITCH_IMPOSSIBLE'", key, id) == 1;
    }
    /** 呼出元は Stripe の返金成功・同一 PI・全額を照合する。 */
    boolean refundConfirmed(String id, String key, String refund, String intent, long amount, String currency) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='REFUNDED', refund_ref=? WHERE operation_id=? AND state='REFUND_CALLING' AND refund_key=? AND intent_ref=? AND amount=? AND currency=?", refund, id, key, intent, amount, currency) == 1;
    }
}
