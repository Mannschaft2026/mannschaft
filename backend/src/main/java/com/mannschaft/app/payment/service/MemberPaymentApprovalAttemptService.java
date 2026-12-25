package com.mannschaft.app.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import java.util.List;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Consumer;
import org.springframework.jdbc.core.RowMapper;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.mannschaft.app.auth.service.UserOperationAdmission.ConnectionBudget.TWO;

/** 承認と会費義務を永続試行に結び、別承認からの並行起票を防ぐ。 */
@Service
public class MemberPaymentApprovalAttemptService {
    private final JdbcTemplate jdbc;
    private final MemberPaymentRepository payments;
    private final ObjectMapper json;
    private final UserOperationGuard activeUsers;
    private final TransactionTemplate transaction;
    private final SecretTokenVault vault = new SecretTokenVault();

    public record Attempt(UUID approvalId, Long payerId, Long beneficiaryId, Long itemId, String sessionHash,
                          String clientKeyHash, PaymentApprovalStore.Binding binding,
                          ApprovedChargeSnapshot snapshot, Long memberPaymentId,
                          String state, Instant sendingStartedAt) { }

    public MemberPaymentApprovalAttemptService(JdbcTemplate jdbc, MemberPaymentRepository payments,
            ObjectMapper json, PlatformTransactionManager manager, UserOperationGuard activeUsers) {
        this.activeUsers = activeUsers;
        this.jdbc = jdbc;
        this.payments = payments;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private final RowMapper<Attempt> attemptMapper = (rs, row) -> new Attempt(
            UUID.fromString(rs.getString("approval_id")), rs.getLong("payer_user_id"),
            rs.getLong("beneficiary_user_id"), rs.getLong("payment_item_id"), rs.getString("session_hash"),
            rs.getString("client_key_hash"), read(rs.getString("binding_json"), PaymentApprovalStore.Binding.class),
            read(rs.getString("snapshot_json"), ApprovedChargeSnapshot.class),
            rs.getObject("member_payment_id", Long.class), rs.getString("attempt_state"),
            sendingStartedAt(rs));

    private static Instant sendingStartedAt(ResultSet result) throws SQLException {
        var stored = result.getObject("sending_started_at", LocalDateTime.class);
        return stored == null ? null : stored.toInstant(ZoneOffset.UTC);
    }

    public Attempt find(UUID approvalId) {
        List<Attempt> found = jdbc.query("SELECT * FROM member_payment_approval_attempts WHERE approval_id = ?",
                attemptMapper, approvalId.toString());
        return found.isEmpty() ? null : found.get(0);
    }

    /** 行ロック下で最新の認可と束縛を検証し、Stripe起票の前に送信開始を確定する。 */
    public Attempt startSending(UUID id, Consumer<Attempt> validate) {
        return transaction.execute(status -> {
            List<Attempt> found = jdbc.query("SELECT * FROM member_payment_approval_attempts WHERE approval_id = ? FOR UPDATE",
                    attemptMapper, id.toString());
            if (found.isEmpty()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            Attempt attempt = found.get(0);
            if (attempt.binding() == null || attempt.snapshot() == null
                    || (!"RESERVED".equals(attempt.state()) && !"SENDING".equals(attempt.state()))) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            validate.accept(attempt);
            if ("RESERVED".equals(attempt.state())) {
                jdbc.update("UPDATE member_payment_approval_attempts "
                        + "SET attempt_state = 'SENDING', sending_started_at = UTC_TIMESTAMP(6) "
                        + "WHERE approval_id = ? AND attempt_state = 'RESERVED'", id.toString());
                return jdbc.queryForObject("SELECT * FROM member_payment_approval_attempts WHERE approval_id = ?",
                        attemptMapper, id.toString());
            }
            return attempt;
        });
    }

    /** 外部送信開始前のみ放棄する。別本人・別キーや SENDING は変更できない。 */
    public void abandonReserved(UUID id, PaymentApprovalActor actor, String clientKey) {
        transaction.executeWithoutResult(status -> jdbc.update("UPDATE member_payment_approval_attempts "
                + "SET attempt_state = 'ABANDONED', active_obligation = NULL "
                + "WHERE approval_id = ? AND attempt_state = 'RESERVED' AND payer_user_id = ? "
                + "AND session_hash = ? AND client_key_hash = ?",
                id.toString(), actor.userId(), actor.sessionHash(), vault.hash(clientKey)));
    }

    /** 承認を厳格消費した後にだけ呼ぶ。失敗時は同じ承認の無条件再利用を許さない。 */
    public void reserve(UUID approvalId, Long itemId, Long beneficiary, PaymentApprovalActor actor,
                        String clientKey, PaymentApprovalStore.Binding binding, ApprovedChargeSnapshot snapshot,
                        boolean donation) {
        if (!actor.userId().toString().equals(binding.user()) || !actor.sessionHash().equals(binding.session())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        String obligation = donation ? null : beneficiary + ":" + itemId;
        try {
            activeUsers.withActiveUsers(List.of(actor.userId(), beneficiary), TWO, () -> {
                transaction.executeWithoutResult(status -> {
                    if ("MEMBERSHIP_BATCH_CHECKOUT".equals(binding.operation())) {
                        requireBatchLine(approvalId, actor, beneficiary, itemId);
                    }
                    if (obligation != null) {
                        releaseFinishedObligation(obligation, itemId, beneficiary);
                        if (payments.existsValidPaidPayment(beneficiary, itemId)
                                || payments.existsByUserIdAndPaymentItemIdAndStatus(beneficiary, itemId, PaymentStatus.PENDING)) {
                            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                        }
                    }
                    jdbc.update("INSERT INTO member_payment_approval_attempts "
                                    + "(id, approval_id, active_obligation, payer_user_id, beneficiary_user_id, payment_item_id, "
                                    + "session_hash, client_key_hash, binding_json, snapshot_json, created_at, updated_at) "
                                    + "VALUES (UNHEX(REPLACE(?, '-', '')),?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                            com.mannschaft.app.common.UuidV7.generate().toString(), approvalId.toString(), obligation, actor.userId(), beneficiary, itemId, actor.sessionHash(),
                            vault.hash(clientKey), write(binding), write(snapshot));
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

    /** 退会時の親承認消去と、個別試行への束縛の複写を直列化する。 */
    private void requireBatchLine(UUID lineId, PaymentApprovalActor actor, Long beneficiary, Long itemId) {
        var matching = jdbc.queryForList("""
                SELECT batch.approval_id
                FROM member_payment_batch_approval_attempts batch
                JOIN member_payment_batch_approval_lines line ON line.approval_id = batch.approval_id
                WHERE line.line_id = ? AND batch.payer_user_id = ? AND batch.session_hash = ?
                    AND line.beneficiary_user_id = ? AND line.payment_item_id = ?
                FOR UPDATE
                """, String.class, lineId.toString(), actor.userId(), actor.sessionHash(), beneficiary, itemId);
        if (matching.isEmpty()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }

    /** 送信前に放棄した明細だけ、同一親承認・同一利用者で再予約する。 */
    public void reopen(UUID id, Long itemId, Long beneficiary, PaymentApprovalActor actor, String clientKey,
                       PaymentApprovalStore.Binding binding, boolean donation) {
        try {
            transaction.executeWithoutResult(status -> {
                var found = jdbc.query("SELECT * FROM member_payment_approval_attempts WHERE approval_id = ? FOR UPDATE",
                        attemptMapper, id.toString());
                if (found.isEmpty() || !"ABANDONED".equals(found.get(0).state())) {
                    throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                }
                requireSame(found.get(0), id, itemId, beneficiary, actor, clientKey, binding);
                String obligation = donation ? null : beneficiary + ":" + itemId;
                if (obligation != null) {
                    releaseFinishedObligation(obligation, itemId, beneficiary);
                    if (payments.existsValidPaidPayment(beneficiary, itemId)
                            || payments.existsByUserIdAndPaymentItemIdAndStatus(beneficiary, itemId, PaymentStatus.PENDING)) {
                        throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                    }
                }
                jdbc.update("UPDATE member_payment_approval_attempts SET active_obligation = ?, "
                        + "attempt_state = 'RESERVED', created_at = UTC_TIMESTAMP(6) WHERE approval_id = ?",
                        obligation, id.toString());
            });
        } catch (DataIntegrityViolationException conflict) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    /** 現在の認可確認後、保存済み本人・セッション・クライアントキー・承認内容をすべて照合する。 */
    public void requireSame(Attempt attempt, UUID id, Long itemId, Long beneficiary, PaymentApprovalActor actor,
                            String clientKey, PaymentApprovalStore.Binding current) {
        if (attempt.binding() == null || !attempt.approvalId().equals(id) || !attempt.itemId().equals(itemId)
                || !attempt.beneficiaryId().equals(beneficiary) || !attempt.payerId().equals(actor.userId())
                || !attempt.sessionHash().equals(actor.sessionHash())
                || !attempt.clientKeyHash().equals(vault.hash(clientKey)) || !attempt.binding().equals(current)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    public void recordPayment(UUID id, Long paymentId) {
        if (paymentId == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        transaction.executeWithoutResult(status -> {
            var found = jdbc.query("SELECT * FROM member_payment_approval_attempts WHERE approval_id = ? FOR UPDATE",
                    attemptMapper, id.toString());
            if (found.isEmpty() || !"SENDING".equals(found.get(0).state())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            Long existing = found.get(0).memberPaymentId();
            if (existing != null && !existing.equals(paymentId)) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            if (existing == null) {
                jdbc.update("UPDATE member_payment_approval_attempts SET member_payment_id = ? WHERE approval_id = ?",
                        paymentId, id.toString());
            }
        });
    }

    private record Obligation(String approvalId, String state, Long paymentId, boolean expiredReservation) { }

    private void releaseFinishedObligation(String obligation, Long itemId, Long beneficiary) {
        var rows = jdbc.query("SELECT approval_id, attempt_state, member_payment_id, "
                        + "created_at < DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 5 MINUTE) AS expired_reservation "
                        + "FROM member_payment_approval_attempts WHERE active_obligation = ? FOR UPDATE",
                (rs, row) -> new Obligation(rs.getString("approval_id"), rs.getString("attempt_state"),
                        rs.getObject("member_payment_id", Long.class), rs.getBoolean("expired_reservation")), obligation);
        if (rows.isEmpty()) return;
        Obligation old = rows.get(0);
        // 承認の有効期限が切れた送信前予約は、ロック下で放棄すれば新しい承認に移れる。
        if ("RESERVED".equals(old.state()) && old.expiredReservation()) {
            jdbc.update("UPDATE member_payment_approval_attempts SET active_obligation = NULL, "
                    + "attempt_state = 'ABANDONED' WHERE approval_id = ? AND attempt_state = 'RESERVED'", old.approvalId());
            return;
        }
        if (old.paymentId() == null) return;
        var payment = payments.findById(old.paymentId()).orElse(null);
        if (payment == null || !beneficiary.equals(payment.getUserId()) || !itemId.equals(payment.getPaymentItemId())) return;
        boolean released = payment.getStatus() == PaymentStatus.REFUNDED || payment.getStatus() == PaymentStatus.CANCELLED
                || (payment.getStatus() == PaymentStatus.PAID && !payments.existsValidPaidPayment(beneficiary, itemId));
        if (released) jdbc.update("UPDATE member_payment_approval_attempts SET active_obligation = NULL "
                + "WHERE active_obligation = ?", obligation);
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
