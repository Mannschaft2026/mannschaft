package com.mannschaft.app.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.FeePolicyResolver;
import com.mannschaft.app.payment.PaymentFeeCalculator;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.PaymentRequestStatus;
import com.mannschaft.app.payment.PaymentRequestPaymentAttemptStatus;
import com.mannschaft.app.payment.entity.PaymentRequestPaymentAttemptEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.PaymentRequestEntity;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.escrow.EscrowSourceKind;
import com.mannschaft.app.payment.repository.PaymentRequestRepository;
import com.mannschaft.app.payment.repository.PaymentRequestPaymentAttemptRepository;
import com.mannschaft.app.payment.recovery.FeeRecoveryBalanceRepository;
import com.mannschaft.app.payment.recovery.FeeRecoveryCalculator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** チーム宛請求の認可済み内容を共通本人確認の束縛に変換する。 */
@Service
@RequiredArgsConstructor
public class PaymentRequestApprovalService {
    private final PaymentRequestRepository requests;
    private final PaymentRequestPaymentAttemptRepository attempts;
    private final ConnectAccountRepository accounts;
    private final NameResolverService names;
    private final ScopeContentAccessGate access;
    private final FeePolicyResolver policies;
    private final PaymentFeeCalculator calculator;
    private final FeeRecoveryBalanceRepository recoveryBalances;
    private final PaymentApprovalService approvals;
    private final ObjectMapper mapper;

    public record Details(PaymentApprovalStore.Binding binding, ApprovedChargeSnapshot snapshot,
                          String title, String payeeName, long faceAmount, long payerFee, String identity) { }
    public record Prepared(UUID transactionId, String title, String payeeName, long faceAmount,
                           long payerFee, long amount, String currency) { }
    record IssuerDisplay(Long organizationId, String name) { }

    private PaymentRequestEntity loadRequest(UUID id) {
        return requests.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOUND));
    }

    private void requirePayableRequest(PaymentRequestEntity request, Long teamId, Long userId) {
        if (request.getPayerScopeKind() != ScopeKind.TEAM || !teamId.equals(request.getPayerScopeId())) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
        }
        try { access.checkAdminOrAboveForWrite(userId, teamId, "TEAM"); }
        catch (BusinessException e) { throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM, e); }
        if (!"JPY".equals(request.getCurrency()) || request.getFaceAmount() == null || request.getFaceAmount() <= 0) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        if (request.getStatus() != PaymentRequestStatus.SENT && request.getStatus() != PaymentRequestStatus.VIEWED
                && request.getStatus() != PaymentRequestStatus.OVERDUE
                && request.getStatus() != PaymentRequestStatus.PROCESSING && request.getStatus() != PaymentRequestStatus.PAID) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_INVALID_STATUS);
        }
        if (request.getIssuerScopeKind() != ScopeKind.ORG || !request.getOrganizationId().equals(request.getIssuerScopeId())) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_CONNECT_NOT_READY);
        }
    }

    /** 決済の書込みTXへ入る前に、認可済みの発行組織の表示名だけを読む。 */
    IssuerDisplay issuerDisplayForPayment(Long teamId, UUID id, Long userId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var request = loadRequest(id);
        requirePayableRequest(request, teamId, userId);
        return readIssuerDisplay(request.getIssuerScopeId());
    }

    private IssuerDisplay readIssuerDisplay(Long issuerId) {
        String name = Optional.ofNullable(names.resolveOrganizationNames(List.of(issuerId)).get(issuerId))
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_CONNECT_NOT_READY));
        return new IssuerDisplay(issuerId, name);
    }

    Details details(PaymentRequestEntity request, Long teamId, UUID id, Long userId, String session, IssuerDisplay display) {
        requirePayableRequest(request, teamId, userId);
        return terms(request, teamId, id, userId, session, display);
    }

    private Details terms(PaymentRequestEntity request, Long teamId, UUID id, Long userId, String session,
                          IssuerDisplay display) {
        if (!request.getIssuerScopeId().equals(display.organizationId())) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_CONNECT_NOT_READY);
        }
        var payee = accounts.findById(request.getPayeeConnectAccountId())
                .filter(a -> a.getScopeKind() == ScopeKind.ORG && request.getIssuerScopeId().equals(a.getScopeId()))
                .filter(a -> Boolean.TRUE.equals(a.getPayoutsEnabled()) && a.getDeletedAt() == null)
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_CONNECT_NOT_READY));
        String name = display.name();
        var policy = policies.resolve(EscrowSourceKind.MEMBERSHIP, null);
        var fee = calculator.calculate(request.getFaceAmount().longValue(), policy);
        long outstanding = recoveryBalances.findByConnectAccountIdAndCurrencyAndDeletedAtIsNull(payee.getId(), "jpy")
                .map(b -> b.getOutstandingAmount() == null ? 0L : b.getOutstandingAmount()).orElse(0L);
        long recovery = FeeRecoveryCalculator.recoveryToApply(outstanding, fee.chargeAmount(), fee.applicationFeeAmount());
        var snapshot = new ApprovedChargeSnapshot(fee.chargeAmount(), "JPY", payee.getId(),
                payee.getStripeAccountId(), null, false, fee.applicationFeeAmount(), policy, recovery);
        try {
            String identity = mapper.writeValueAsString(List.of(teamId, id, request.getTitle(),
                    java.util.Objects.toString(request.getDescription(), ""), request.getDueDate().toString(),
                    request.getFaceAmount(), payee.getId().toString(), payee.getStripeAccountId(), name));
            String contents = mapper.writeValueAsString(List.of(identity, fee.payerFee(), fee.applicationFeeAmount(),
                    policy.policyKey(), policy.percentRate().toPlainString(), policy.flatFeeMinor(), recovery));
            var binding = new PaymentApprovalStore.Binding(userId.toString(), session, "TEAM_PAYMENT_REQUEST",
                    teamId.toString(), id.toString(), fee.chargeAmount(), "JPY", contents, "STRIPE_ELEMENT_ONE_TIME");
            return new Details(binding, snapshot, request.getTitle(), name, request.getFaceAmount(), fee.payerFee(), identity);
        } catch (JsonProcessingException e) { throw new IllegalStateException("承認内容を作成できません", e); }
    }

    public Prepared prepare(Long teamId, UUID id, Long userId, String session) {
        Details d = confirmationDetails(teamId, id, userId, session);
        return new Prepared(approvals.prepare(d.binding()), d.title(), d.payeeName(), d.faceAmount(),
                d.payerFee(), d.binding().amount(), d.binding().currency());
    }

    public Details confirmationDetails(Long teamId, UUID id, Long userId, String session) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        // 表示条件と再開試行を同じ請求スナップショットから選ぶ。送信時は行ロック下で再照合する。
        PaymentRequestEntity request = loadRequest(id);
        requirePayableRequest(request, teamId, userId);
        Details current = terms(request, teamId, id, userId, session, readIssuerDisplay(request.getIssuerScopeId()));
        if (request.getStatus() == PaymentRequestStatus.PROCESSING && request.getCurrentPaymentAttemptId() != null) {
            return resumeDetails(current, attempts.findById(request.getCurrentPaymentAttemptId())
                    .orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED)), userId, session);
        }
        if (request.getStatus() == PaymentRequestStatus.PAID || request.getStatus() == PaymentRequestStatus.PROCESSING) {
            throw new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_INVALID_STATUS);
        }
        return current;
    }

    Details resumeDetails(Details current, PaymentRequestPaymentAttemptEntity attempt, Long userId, String session) {
        if (!userId.equals(attempt.getPayerUserId()) || attempt.getStatus() != PaymentRequestPaymentAttemptStatus.REQUIRES_ACTION
                || attempt.getEscrowTransactionId() == null || attempt.getStripePaymentIntentId() == null
                || attempt.getApprovedChargeSnapshot() == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        try {
            ApprovedChargeSnapshot snapshot = mapper.readValue(attempt.getApprovedChargeSnapshot(), ApprovedChargeSnapshot.class);
            if (!"JPY".equals(snapshot.currency()) || snapshot.chargeAmount() < current.faceAmount()
                    || !snapshot.payeeConnectAccountId().equals(current.snapshot().payeeConnectAccountId())
                    || !snapshot.stripeAccountId().equals(current.snapshot().stripeAccountId())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            String contents = mapper.writeValueAsString(List.of(current.identity(), snapshot, attempt.getStripePaymentIntentId(),
                    attempt.getEscrowTransactionId()));
            var binding = new PaymentApprovalStore.Binding(userId.toString(), session, "TEAM_PAYMENT_REQUEST_RESUME",
                    current.binding().scope(), attempt.getId().toString(), snapshot.chargeAmount(), snapshot.currency(),
                    contents, "STRIPE_ELEMENT_EXISTING");
            return new Details(binding, snapshot, current.title(), current.payeeName(), current.faceAmount(),
                    snapshot.chargeAmount() - current.faceAmount(), current.identity());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("再開する決済の承認情報を復元できません", e);
        }
    }
}
