package com.mannschaft.app.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.mannschaft.app.auth.service.UserOperationAdmission.ConnectionBudget.TWO;

/** まとめ承認を消費した後、全明細の試行IDを単一トランザクションで確保する。 */
@Service
public class MemberPaymentBatchAttemptService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final UserOperationGuard activeUsers;
    private final TransactionTemplate transaction;
    public record Batch(UUID approvalId, Long payerId, String sessionHash, PaymentApprovalStore.Binding binding,
                        List<Line> lines) { }
    public record Line(UUID lineId, Long beneficiaryId, Long itemId,
                       MemberPaymentApprovalService.BatchLine original, Long memberPaymentId) { }

    public MemberPaymentBatchAttemptService(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager manager, UserOperationGuard activeUsers) {
        this.activeUsers = activeUsers;
        this.jdbc = jdbc;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 利用者の承認を厳格消費してから呼ぶ。全明細の登録失敗時は親もロールバックする。 */
    public void reserve(UUID id, PaymentApprovalActor actor, MemberPaymentBatchApprovalService.Cart cart) {
        if (!actor.userId().toString().equals(cart.binding().user()) || !actor.sessionHash().equals(cart.binding().session())
                || !"MEMBERSHIP_BATCH_CHECKOUT".equals(cart.binding().operation()) || cart.lines() == null || cart.lines().isEmpty()) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var participants = java.util.stream.Stream.concat(java.util.stream.Stream.of(actor.userId()),
                cart.lines().stream().map(line -> line.prepared().beneficiaryUserId())).toList();
        try {
            activeUsers.withActiveUsers(participants, TWO, () -> {
                transaction.executeWithoutResult(status -> {
                    jdbc.update("INSERT INTO member_payment_batch_approval_attempts "
                                    + "(id, approval_id, payer_user_id, session_hash, binding_json, created_at) "
                                    + "VALUES (UNHEX(REPLACE(?, '-', '')),?,?,?,?,UTC_TIMESTAMP(6))",
                            UuidV7.generate().toString(), id.toString(), actor.userId(), actor.sessionHash(), write(cart.binding()));
                    for (var line : cart.lines()) {
                        jdbc.update("INSERT INTO member_payment_batch_approval_lines "
                                        + "(id, line_id, approval_id, beneficiary_user_id, payment_item_id, line_json, created_at) "
                                        + "VALUES (UNHEX(REPLACE(?, '-', '')),?,?,?,?,?,UTC_TIMESTAMP(6))",
                                UuidV7.generate().toString(), UuidV7.generate().toString(), id.toString(), line.prepared().beneficiaryUserId(),
                                line.prepared().itemId(), write(line));
                    }
                });
                return null;
            });
        } catch (BusinessException failure) {
            if (failure.getErrorCode() == UserOperationErrorCode.NOT_ALLOWED) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            throw failure;
        } catch (DataIntegrityViolationException conflict) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    public Batch findOwned(UUID id, PaymentApprovalActor actor) {
        var parents = jdbc.query("SELECT * FROM member_payment_batch_approval_attempts WHERE approval_id = ?",
                (rs, row) -> new Batch(id, rs.getLong("payer_user_id"), rs.getString("session_hash"),
                        read(rs.getString("binding_json"), PaymentApprovalStore.Binding.class), List.of()), id.toString());
        if (parents.isEmpty()) return null;
        Batch parent = parents.get(0);
        if (!parent.payerId().equals(actor.userId()) || !parent.sessionHash().equals(actor.sessionHash())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var lines = jdbc.query("SELECT * FROM member_payment_batch_approval_lines WHERE approval_id = ? "
                        + "ORDER BY beneficiary_user_id, payment_item_id",
                (rs, row) -> new Line(UUID.fromString(rs.getString("line_id")), rs.getLong("beneficiary_user_id"),
                        rs.getLong("payment_item_id"), read(rs.getString("line_json"), MemberPaymentApprovalService.BatchLine.class),
                        rs.getObject("member_payment_id", Long.class)), id.toString());
        return new Batch(id, parent.payerId(), parent.sessionHash(), parent.binding(), List.copyOf(lines));
    }

    /** 成功済み明細の支払いIDを一度だけ記録し、同一結果の再送は許容する。 */
    public void recordPayment(UUID approvalId, UUID lineId, Long paymentId, PaymentApprovalActor actor) {
        if (paymentId == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        try {
            transaction.executeWithoutResult(status -> {
                var rows = jdbc.query("SELECT l.member_payment_id FROM member_payment_batch_approval_lines l "
                                + "JOIN member_payment_batch_approval_attempts b ON b.approval_id = l.approval_id "
                                + "WHERE b.approval_id = ? AND b.payer_user_id = ? AND b.session_hash = ? "
                                + "AND l.line_id = ? FOR UPDATE",
                        (rs, row) -> rs.getObject(1, Long.class), approvalId.toString(), actor.userId(),
                        actor.sessionHash(), lineId.toString());
                if (rows.isEmpty() || (rows.get(0) != null && !rows.get(0).equals(paymentId))) {
                    throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                }
                if (rows.get(0) == null) {
                    jdbc.update("UPDATE member_payment_batch_approval_lines SET member_payment_id = ? WHERE line_id = ?",
                            paymentId, lineId.toString());
                }
            });
        } catch (DataIntegrityViolationException conflict) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }
    private <T> T read(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }
}
