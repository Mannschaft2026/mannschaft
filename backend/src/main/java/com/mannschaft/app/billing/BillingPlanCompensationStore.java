package com.mannschaft.app.billing;

import com.mannschaft.app.payment.stripe.StripePaymentProvider.PreparedManualPlanInvoice;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

/** 未配線の保存足場。署名検証・所有権・全明細の照合と切替不能の確証は呼出側の責務。 */
final class BillingPlanCompensationStore {
    private final JdbcTemplate jdbc;
    BillingPlanCompensationStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    record Snapshot(String state, String paidEvent, String switchKey, String refundKey, String refundRef) { }
    record OwnedInvoice(java.util.UUID operationId, String state) { }

    /** 追加認証は送信開始済みで、入金確定前の同一承認にだけ返す。 */
    Optional<PreparedManualPlanInvoice> findDispatchedInvoice(Reservation r) {
        return jdbc.query("""
                SELECT invoice_ref, intent_ref FROM billing_plan_compensation_attempts
                WHERE operation_id=? AND approval_id=? AND state='PAY_CALLING'
                  AND BINARY contract_ref=BINARY ? AND BINARY customer_ref=BINARY ? AND BINARY subscription_ref=BINARY ?
                  AND BINARY payment_method_ref=BINARY ? AND amount=? AND BINARY currency=BINARY ? AND price_snapshot_hash=?
                  AND BINARY pay_key=BINARY ? AND invoice_ref IS NOT NULL AND intent_ref IS NOT NULL
                """, (rs, row) -> new PreparedManualPlanInvoice(rs.getString(1), rs.getString(2)),
                r.operationId(), r.approvalId(), r.contract(), r.customer(), r.subscription(), r.paymentMethod(),
                r.amount(), r.currency(), r.priceSnapshotHash(), r.payKey()).stream().findFirst();
    }

    /** 予約段階から旧回収と旧 webhook の対象外にする。状態に依存しない。 */
    boolean existsForOperation(java.util.UUID operationId) {
        java.util.Objects.requireNonNull(operationId, "operationId");
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM billing_plan_compensation_attempts WHERE operation_id=?",
                Integer.class, operationId.toString());
        return count != null && count > 0;
    }

    /** 署名検証後に同一の invoice、Customer、PI が揃ったときだけ所有先を返す。 */
    java.util.Optional<OwnedInvoice> findOwnedInvoice(String invoice, String customer, String intent) {
        requireRef(invoice); requireRef(customer); requireRef(intent);
        var rows = jdbc.query("""
                SELECT operation_id, state FROM billing_plan_compensation_attempts
                WHERE BINARY invoice_ref=BINARY ? AND BINARY customer_ref=BINARY ? AND BINARY intent_ref=BINARY ?
                """, (rs, row) -> new OwnedInvoice(java.util.UUID.fromString(rs.getString(1)), rs.getString(2)),
                invoice, customer, intent);
        if (rows.size() > 1) throw new IllegalStateException("ambiguous invoice ownership");
        return rows.stream().findFirst();
    }
    Snapshot read(String id) {
        return jdbc.queryForObject("SELECT state, paid_event_ref, switch_key, refund_key, refund_ref FROM billing_plan_compensation_attempts WHERE operation_id=?",
                (rs, row) -> new Snapshot(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)), id);
    }

    record Reservation(String operationId, String approvalId, String contract, String customer,
                       String subscription, String paymentMethod, long amount, String currency,
                       String priceSnapshotHash) {
        Reservation {
            requireUuid(operationId); requireUuid(approvalId); requireUuid(contract);
            requireRef(customer); requireRef(subscription); requireRef(paymentMethod);
            if (amount <= 0 || currency == null || !currency.matches("[A-Z]{3}")
                    || priceSnapshotHash == null || !priceSnapshotHash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid approved terms");
            }
        }
        String createKey() { return "plan-invoice:" + operationId + ":create"; }
        String finalizeKey() { return "plan-invoice:" + operationId + ":finalize"; }
        String payKey() { return "plan-invoice:" + operationId + ":pay"; }
    }
    enum ReservationResult { CREATED, REPLAY, CONFLICT }

    /** 既に commit 済みの予約を再構成する。外部送信にはこの返却値の固定キーを使う。 */
    Reservation readReservation(String id) {
        requireUuid(id);
        return jdbc.queryForObject("""
                SELECT operation_id, approval_id, contract_ref, customer_ref, subscription_ref, payment_method_ref,
                       amount, currency, price_snapshot_hash, create_key, finalize_key, pay_key
                FROM billing_plan_compensation_attempts WHERE operation_id=?
                """, (rs, row) -> {
            var r = new Reservation(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getString(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9));
            if (!r.createKey().equals(rs.getString(10)) || !r.finalizeKey().equals(rs.getString(11))
                    || !r.payKey().equals(rs.getString(12))) throw new IllegalStateException("reservation key mismatch");
            return r;
        }, id);
    }

    /** autocommit を必須にし、返却時には予約が確実に commit 済みであることを保証する。 */
    ReservationResult reserve(Reservation r) {
        return jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<ReservationResult>) connection -> {
            if (!connection.getAutoCommit()) throw new IllegalStateException("reservation requires an independent committed transaction");
            try (var statement = connection.prepareStatement("""
                    INSERT INTO billing_plan_compensation_attempts
                    (operation_id, approval_id, state, contract_ref, customer_ref, subscription_ref, payment_method_ref,
                     amount, currency, price_snapshot_hash, create_key, finalize_key, pay_key)
                    VALUES (?, ?, 'RESERVED', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                int n = 1;
                statement.setString(n++, r.operationId()); statement.setString(n++, r.approvalId());
                statement.setString(n++, r.contract()); statement.setString(n++, r.customer());
                statement.setString(n++, r.subscription()); statement.setString(n++, r.paymentMethod());
                statement.setLong(n++, r.amount()); statement.setString(n++, r.currency());
                statement.setString(n++, r.priceSnapshotHash()); statement.setString(n++, r.createKey());
                statement.setString(n++, r.finalizeKey()); statement.setString(n, r.payKey());
                try { statement.executeUpdate(); return ReservationResult.CREATED; }
                catch (java.sql.SQLIntegrityConstraintViolationException e) {
                    return sameReservation(connection, r) ? ReservationResult.REPLAY : ReservationResult.CONFLICT;
                }
            }
        });
    }

    private static boolean sameReservation(java.sql.Connection connection, Reservation r) throws java.sql.SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT COUNT(*) FROM billing_plan_compensation_attempts WHERE operation_id=? AND approval_id=?
                AND BINARY contract_ref=BINARY ? AND BINARY customer_ref=BINARY ? AND BINARY subscription_ref=BINARY ?
                AND BINARY payment_method_ref=BINARY ? AND amount=? AND BINARY currency=BINARY ? AND price_snapshot_hash=?
                AND create_key=? AND finalize_key=? AND pay_key=?
                """)) {
            int n = 1; statement.setString(n++, r.operationId()); statement.setString(n++, r.approvalId());
            statement.setString(n++, r.contract()); statement.setString(n++, r.customer());
            statement.setString(n++, r.subscription()); statement.setString(n++, r.paymentMethod());
            statement.setLong(n++, r.amount()); statement.setString(n++, r.currency());
            statement.setString(n++, r.priceSnapshotHash()); statement.setString(n++, r.createKey());
            statement.setString(n++, r.finalizeKey()); statement.setString(n, r.payKey());
            try (var rows = statement.executeQuery()) { return rows.next() && rows.getInt(1) == 1; }
        }
    }

    /** finalize の結果は同じ予約・同じ明細正本に一度だけ結び付ける。戻り値は DB commit 後のみ返る。 */
    ReservationResult bindFinalized(Reservation r, String invoice, String intent) {
        requireRef(invoice); requireRef(intent);
        return jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<ReservationResult>) connection -> {
            if (!connection.getAutoCommit()) throw new IllegalStateException("binding requires an independent committed transaction");
            try (var statement = connection.prepareStatement("""
                    UPDATE billing_plan_compensation_attempts SET state='WAITING_PAYMENT', invoice_ref=?, intent_ref=?
                    WHERE operation_id=? AND state='RESERVED' AND approval_id=? AND price_snapshot_hash=?
                    AND BINARY contract_ref=BINARY ? AND BINARY customer_ref=BINARY ? AND BINARY subscription_ref=BINARY ?
                    AND BINARY payment_method_ref=BINARY ? AND amount=? AND BINARY currency=BINARY ?
                    """)) {
                int n=1; statement.setString(n++, invoice); statement.setString(n++, intent);
                statement.setString(n++, r.operationId()); statement.setString(n++, r.approvalId());
                statement.setString(n++, r.priceSnapshotHash()); statement.setString(n++, r.contract());
                statement.setString(n++, r.customer()); statement.setString(n++, r.subscription());
                statement.setString(n++, r.paymentMethod()); statement.setLong(n++, r.amount()); statement.setString(n, r.currency());
                try { if (statement.executeUpdate() == 1) return ReservationResult.CREATED; }
                catch (java.sql.SQLIntegrityConstraintViolationException e) { return ReservationResult.CONFLICT; }
            }
            if (!sameReservation(connection, r)) return ReservationResult.CONFLICT;
            try (var statement = connection.prepareStatement("SELECT COUNT(*) FROM billing_plan_compensation_attempts WHERE operation_id=? AND state <> 'RESERVED' AND BINARY invoice_ref=BINARY ? AND BINARY intent_ref=BINARY ?")) {
                statement.setString(1, r.operationId()); statement.setString(2, invoice); statement.setString(3, intent);
                try (var rows = statement.executeQuery()) { return rows.next() && rows.getInt(1) == 1 ? ReservationResult.REPLAY : ReservationResult.CONFLICT; }
            }
        });
    }
    private static void requireUuid(String value) {
        try { if (value == null || !java.util.UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException(); }
        catch (RuntimeException e) { throw new IllegalArgumentException("invalid identifier", e); }
    }
    private static void requireRef(String value) {
        if (value == null || value.isBlank() || value.length() > 255) throw new IllegalArgumentException("invalid reference");
    }

    /** 旧 fixture 用 API は承認条件を持たないため使用禁止。 */
    @Deprecated
    void create(String id, String contract, String customer, String subscription, String invoice, String intent, String method, long amount, String currency) {
        throw new IllegalStateException("approved reservation required");
    }

    /** 送信開始を一度だけ確保する。Stripe 送信前に commit されている必要がある。 */
    boolean claimPaymentDispatch(String id, String payKey) {
        requireUuid(id); requireRef(payKey);
        return jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
            if (!connection.getAutoCommit()) throw new IllegalStateException("payment claim requires an independent committed transaction");
            try (var statement = connection.prepareStatement("""
                    UPDATE billing_plan_compensation_attempts SET state='PAY_CALLING'
                    WHERE operation_id=? AND state='WAITING_PAYMENT' AND BINARY pay_key=BINARY ?
                    """)) {
                statement.setString(1, id); statement.setString(2, payKey);
                return statement.executeUpdate() == 1;
            }
        });
    }

    /** 呼出元は署名付きイベントの真正性と全明細を先に照合する。 */
    boolean recordPaid(String id, String event, String contract, String customer, String subscription, String invoice, String intent, String method, long amount, String currency) {
        return jdbc.update("""
                UPDATE billing_plan_compensation_attempts SET state='PAID', paid_event_ref=?
                WHERE operation_id=? AND state='PAY_CALLING' AND BINARY contract_ref=BINARY ? AND BINARY customer_ref=BINARY ? AND BINARY subscription_ref=BINARY ? AND BINARY invoice_ref=BINARY ? AND BINARY intent_ref=BINARY ?
                  AND BINARY payment_method_ref=BINARY ? AND amount=? AND BINARY currency=BINARY ?
                """, event, id, contract, customer, subscription, invoice, intent, method, amount, currency) == 1;
    }
    boolean recordedPaidMatches(String id, String event, String contract, String customer, String subscription,
                                String invoice, String intent, String method, long amount, String currency) {
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM billing_plan_compensation_attempts WHERE operation_id=? AND paid_event_ref=?
                  AND BINARY contract_ref=BINARY ? AND BINARY customer_ref=BINARY ? AND BINARY subscription_ref=BINARY ? AND BINARY invoice_ref=BINARY ? AND BINARY intent_ref=BINARY ?
                  AND BINARY payment_method_ref=BINARY ? AND amount=? AND BINARY currency=BINARY ? AND state NOT IN ('RESERVED', 'WAITING_PAYMENT', 'PAY_CALLING')
                """, Integer.class, id, event, contract, customer, subscription, invoice, intent, method, amount, currency);
        return n != null && n == 1;
    }
    boolean startSwitch(String id, String key) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='SWITCH_CALLING', switch_key=? WHERE operation_id=? AND state='PAID'", key, id) == 1;
    }
    boolean switchUnknown(String id, String key) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='SWITCH_UNKNOWN' WHERE operation_id=? AND state='SWITCH_CALLING' AND BINARY switch_key=BINARY ?", id, key) == 1;
    }
    /** 契約 tx2 と同じ transaction でだけ確定し、失敗時は一緒に rollback される。 */
    boolean switchApplied(String id, String key) {
        requireUuid(id); requireRef(key);
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("contract transaction required");
        }
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='SWITCH_APPLIED' WHERE operation_id=? AND state IN ('SWITCH_CALLING','SWITCH_UNKNOWN') AND BINARY switch_key=BINARY ?", id, key) == 1;
    }
    /** 照合で切替が確実に不可能と証明された場合のみ呼ぶ。単なる失敗や timeout は対象外。 */
    boolean switchImpossible(String id, String key) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='SWITCH_IMPOSSIBLE' WHERE operation_id=? AND state='SWITCH_UNKNOWN' AND BINARY switch_key=BINARY ?", id, key) == 1;
    }
    boolean startRefund(String id, String key) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='REFUND_CALLING', refund_key=? WHERE operation_id=? AND state='SWITCH_IMPOSSIBLE'", key, id) == 1;
    }
    /** 呼出元は Stripe の返金成功・同一 PI・全額を照合する。 */
    boolean refundConfirmed(String id, String key, String refund, String intent, long amount, String currency) {
        return jdbc.update("UPDATE billing_plan_compensation_attempts SET state='REFUNDED', refund_ref=? WHERE operation_id=? AND state='REFUND_CALLING' AND BINARY refund_key=BINARY ? AND intent_ref=? AND amount=? AND currency=?", refund, id, key, intent, amount, currency) == 1;
    }
}
