package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.PaymentRequestPaymentAttemptStatus;
import com.mannschaft.app.payment.PaymentRequestStatus;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.PaymentRequestEntity;
import com.mannschaft.app.payment.entity.PaymentRequestPaymentAttemptEntity;
import com.mannschaft.app.payment.entity.PaymentRequestResumeGrantEntity;
import com.mannschaft.app.payment.repository.PaymentRequestPaymentAttemptRepository;
import com.mannschaft.app.payment.repository.PaymentRequestRepository;
import com.mannschaft.app.payment.repository.PaymentRequestResumeGrantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.UUID;

/**
 * 決済開始前後の短い DB transaction を担う。
 *
 * <p>Stripe I/O はここに置かない。prepare の commit 後に Coordinator が Stripe を呼び、attach は別 transaction
 * で相関情報だけを永続化する。</p>
 */
@Service
@RequiredArgsConstructor
public class PaymentRequestPaymentTransactionService {

    private final PaymentRequestRepository paymentRequestRepository;
    private final PaymentRequestPaymentAttemptRepository attemptRepository;
    private final PaymentRequestResumeGrantRepository resumeGrants;
    private final ConnectAccountRepository connectAccountRepository;
    private final AccessControlService accessControlService;
    private final PaymentRequestApprovalService approvalDetails;
    private final PaymentApprovalService approvals;
    private final ObjectMapper mapper;

    @Transactional
    public PreparedPayment prepare(Long teamId, UUID requestId, Long actorUserId, String session,
                                   String clientKey, UUID approvalId) {
        PaymentRequestEntity request = paymentRequestRepository.findByIdAndDeletedAtIsNullForUpdate(requestId)
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOUND));
        requirePayerTeamAndAdmin(request, teamId, actorUserId);

        var details = approvalDetails.details(teamId, requestId, actorUserId, session, true);
        String bindingHash = sha256(details.identity());
        String clientKeyHash = sha256(clientKey);
        Optional<PaymentRequestPaymentAttemptEntity> existing =
                attemptRepository.findByPaymentRequestIdAndClientKeyHash(requestId, clientKeyHash);
        if (existing.isPresent()) {
            if (approvalId == null || !approvalId.equals(existing.get().getApprovalId())
                    || !actorUserId.equals(existing.get().getPayerUserId())
                    || !session.equals(existing.get().getApprovalSessionHash())
                    || !bindingHash.equals(existing.get().getApprovalBindingHash())
                    || !existing.get().getId().equals(request.getCurrentPaymentAttemptId())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            if (existing.get().getStatus() == PaymentRequestPaymentAttemptStatus.FAILED) {
                throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_INVALID_STATUS);
            }
            return prepared(request, request.getPayeeConnectAccountId(), existing.get(),
                    readSnapshot(existing.get().getApprovedChargeSnapshot()));
        }
        ConnectAccountEntity payee = requireReadyPayee(request);
        if (request.getStatus() == PaymentRequestStatus.PROCESSING) {
            return resume(request, actorUserId, session, clientKeyHash, approvalId, details, bindingHash);
        }
        if (request.getStatus() == PaymentRequestStatus.PAID) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_ALREADY_PAID);
        }
        if (request.getStatus() != PaymentRequestStatus.SENT
                && request.getStatus() != PaymentRequestStatus.VIEWED
                && request.getStatus() != PaymentRequestStatus.OVERDUE) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_INVALID_STATUS);
        }

        approvals.consume(approvalId, details.binding());
        UUID attemptId = UuidV7.generate();
        PaymentRequestPaymentAttemptEntity attempt = PaymentRequestPaymentAttemptEntity.builder()
                .organizationId(request.getOrganizationId())
                .paymentRequestId(requestId)
                .payerUserId(actorUserId)
                .approvalId(approvalId)
                .approvalSessionHash(session)
                .approvalBindingHash(bindingHash)
                .approvedChargeSnapshot(writeJson(details.snapshot()))
                .clientKeyHash(clientKeyHash)
                .stripeIdempotencyKey("prpay-" + attemptId)
                .previousStatus(request.getStatus())
                .status(PaymentRequestPaymentAttemptStatus.CREATING)
                .build();
        attempt.setId(attemptId);
        request.markAsProcessing(attemptId, null);
        paymentRequestRepository.save(request);
        attemptRepository.save(attempt);
        return prepared(request, payee.getId(), attempt, details.snapshot());
    }

    private PreparedPayment resume(PaymentRequestEntity request, Long actorUserId, String session,
            String clientKeyHash, UUID approvalId, PaymentRequestApprovalService.Details current, String bindingHash) {
        if (approvalId == null || request.getCurrentPaymentAttemptId() == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        // Webhook は試行を先にロックする。再開承認は請求行のロックで直列化し、逆順の二重ロックを避ける。
        PaymentRequestPaymentAttemptEntity attempt = attemptRepository.findById(request.getCurrentPaymentAttemptId())
                .orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        if (!request.getId().equals(attempt.getPaymentRequestId()) || !bindingHash.equals(attempt.getApprovalBindingHash())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var details = approvalDetails.resumeDetails(current, attempt, actorUserId, session);
        var prior = resumeGrants.findByAttemptIdAndClientKeyHash(attempt.getId(), clientKeyHash);
        if (prior.isPresent()) {
            if (!approvalId.equals(prior.get().getApprovalId()) || !session.equals(prior.get().getSessionHash())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            approvals.requireConsumed(approvalId, details.binding());
        } else {
            approvals.consume(approvalId, details.binding());
            resumeGrants.save(new PaymentRequestResumeGrantEntity(approvalId, attempt.getId(), session, clientKeyHash));
        }
        return prepared(request, request.getPayeeConnectAccountId(), attempt, details.snapshot());
    }

    @Transactional
    PaymentRequestPaymentAttemptEntity attach(UUID attemptId, String paymentIntentId, UUID escrowId) {
        PaymentRequestPaymentAttemptEntity attempt = attemptRepository.findByIdForUpdate(attemptId)
                .orElseThrow(() -> new IllegalStateException("決済試行が見つかりません"));
        PaymentRequestEntity request = paymentRequestRepository
                .findByIdAndDeletedAtIsNullForUpdate(attempt.getPaymentRequestId())
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOUND));
        if (!attemptId.equals(request.getCurrentPaymentAttemptId())) {
            throw new IllegalStateException("現在の決済試行ではありません");
        }
        if (attempt.getStatus() == PaymentRequestPaymentAttemptStatus.CREATING) {
            attempt.attachStripe(paymentIntentId, escrowId);
        }
        request.markAsProcessing(attemptId, escrowId);
        paymentRequestRepository.save(request);
        return attemptRepository.save(attempt);
    }

    private void requirePayerTeamAndAdmin(PaymentRequestEntity request, Long teamId, Long actorUserId) {
        if (request.getPayerScopeKind() != ScopeKind.TEAM || !teamId.equals(request.getPayerScopeId())) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
        }
        try {
            accessControlService.checkAdminOrAbove(actorUserId, teamId, "TEAM");
        } catch (BusinessException e) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM, e);
        }
    }

    private ConnectAccountEntity requireReadyPayee(PaymentRequestEntity request) {
        ConnectAccountEntity payee = connectAccountRepository.findById(request.getPayeeConnectAccountId())
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_CONNECT_NOT_READY));
        if (!Boolean.TRUE.equals(payee.getPayoutsEnabled())) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_CONNECT_NOT_READY);
        }
        return payee;
    }

    private PreparedPayment prepared(
            PaymentRequestEntity request,
            UUID payeeConnectAccountId,
            PaymentRequestPaymentAttemptEntity attempt,
            ApprovedChargeSnapshot snapshot) {
        return new PreparedPayment(
                attempt.getId(),
                request.getId(),
                request.getOrganizationId(),
                request.getFaceAmount().longValue(),
                request.getCurrency(),
                payeeConnectAccountId,
                attempt.getPayerUserId(),
                attempt.getStripeIdempotencyKey(),
                attempt.getStatus(),
                attempt.getStripePaymentIntentId(),
                attempt.getEscrowTransactionId(), snapshot);
    }

    private String writeJson(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("承認内容を保存できません", e); }
    }

    private ApprovedChargeSnapshot readSnapshot(String value) {
        if (value == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        try { return mapper.readValue(value, ApprovedChargeSnapshot.class); }
        catch (JsonProcessingException e) { throw new IllegalStateException("承認内容を復元できません", e); }
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte b : digest) {
                result.append(String.format("%02x", b));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 を利用できません", e);
        }
    }

    /** Coordinator が Stripe I/O に必要とする、commit 済みの決済開始スナップショット。 */
    public record PreparedPayment(
            UUID attemptId,
            UUID paymentRequestId,
            Long organizationId,
            long faceAmount,
            String currency,
            UUID payeeConnectAccountId,
            Long payerUserId,
            String stripeIdempotencyKey,
            PaymentRequestPaymentAttemptStatus attemptStatus,
            String stripePaymentIntentId,
            UUID escrowTransactionId,
            ApprovedChargeSnapshot snapshot) {
    }
}
