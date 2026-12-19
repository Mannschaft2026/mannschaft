package com.mannschaft.app.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.FeePolicyResolver;
import com.mannschaft.app.payment.PaymentFeeCalculator;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.escrow.EscrowSourceKind;
import com.mannschaft.app.payment.recovery.FeeRecoveryBalanceRepository;
import com.mannschaft.app.payment.recovery.FeeRecoveryCalculator;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 単発会費の認可済み取引を、本人確認と決済の両方で再評価する。 */
@Service
@RequiredArgsConstructor
public class MemberPaymentApprovalService {
    private final PaymentApprovalService approvals;
    private final PaymentItemAccessFacade access;
    private final PaymentItemService items;
    private final ConnectAccountRepository accounts;
    private final FeePolicyResolver policies;
    private final PaymentFeeCalculator calculator;
    private final FeeRecoveryBalanceRepository recoveryBalances;
    private final ObjectMapper json;

    public record Prepared(UUID transactionId, Long itemId, String itemName, Long beneficiaryUserId,
                           String recipient, long faceAmount, long payerFee, long amount, String currency) { }
    private record Quote(PaymentApprovalStore.Binding binding, Prepared prepared, ApprovedChargeSnapshot snapshot) { }
    private record Contents(Long itemId, String itemName, Long beneficiary, String recipient,
                            long faceAmount, long payerFee, ApprovedChargeSnapshot snapshot) { }

    public Prepared prepare(Long itemId, Long beneficiary, PaymentApprovalActor actor) {
        Quote quote = quote(itemId, beneficiary, actor);
        UUID id = approvals.prepare(quote.binding());
        Prepared p = quote.prepared();
        return new Prepared(id, p.itemId(), p.itemName(), p.beneficiaryUserId(), p.recipient(),
                p.faceAmount(), p.payerFee(), p.amount(), p.currency());
    }

    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(Long itemId, Long beneficiary,
            PaymentApprovalActor actor, UUID id) {
        return approvals.beginPasskey(id, quote(itemId, beneficiary, actor).binding());
    }

    public void complete(Long itemId, Long beneficiary, PaymentApprovalActor actor, UUID id,
            WebAuthnReauthenticateCompleteRequest assertion) {
        approvals.completePasskey(id, quote(itemId, beneficiary, actor).binding(), assertion);
    }

    public MfaEmailSendResponse sendEmail(Long itemId, Long beneficiary, PaymentApprovalActor actor, UUID id) {
        return approvals.sendEmail(id, quote(itemId, beneficiary, actor).binding());
    }

    public void verifyEmail(Long itemId, Long beneficiary, PaymentApprovalActor actor, UUID id, String code) {
        approvals.verifyEmail(id, quote(itemId, beneficiary, actor).binding(), code);
    }

    public ConnectCheckoutResponse checkout(Long itemId, Long beneficiary, PaymentApprovalActor actor,
            UUID id, String idempotencyKey) {
        if (id == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        Quote quote = quote(itemId, beneficiary, actor);
        approvals.consume(id, quote.binding());
        // 取引固有の承認IDをStripeのキーにする。外部指定キーを別承認から共有させない。
        return access.createApprovedConnectCheckout(itemId, beneficiary, actor.userId(), "approval-" + id, quote.snapshot());
    }

    private Quote quote(Long itemId, Long beneficiary, PaymentApprovalActor actor) {
        access.requirePurchasable(itemId, beneficiary, actor.userId());
        PaymentItemEntity item = items.findByIdOrThrow(itemId);
        if (!"JPY".equalsIgnoreCase(item.getCurrency()) || item.getAmount() == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        long face;
        try { face = item.getAmount().longValueExact(); }
        catch (ArithmeticException ex) { throw new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
        if (face <= 0) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        ScopeKind kind = item.getTeamId() != null ? ScopeKind.TEAM : ScopeKind.ORG;
        Long scopeId = item.getTeamId() != null ? item.getTeamId() : item.getOrganizationId();
        if (scopeId == null) throw new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY);
        var account = accounts.findByScopeKindAndScopeIdAndDeletedAtIsNull(kind, scopeId)
                .filter(a -> Boolean.TRUE.equals(a.getPayoutsEnabled()))
                .orElseThrow(() -> new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY));
        var policy = policies.resolve(EscrowSourceKind.MEMBERSHIP, null);
        var fee = calculator.calculate(face, policy);
        long outstanding = recoveryBalances.findByConnectAccountIdAndCurrencyAndDeletedAtIsNull(account.getId(), "JPY")
                .map(b -> b.getOutstandingAmount() == null ? 0L : b.getOutstandingAmount()).orElse(0L);
        long recovery = FeeRecoveryCalculator.recoveryToApply(outstanding, fee.chargeAmount(), fee.applicationFeeAmount());
        var snapshot = new ApprovedChargeSnapshot(fee.chargeAmount(), "JPY", account.getId(),
                account.getStripeAccountId(), null, false, fee.applicationFeeAmount(), policy, recovery);
        String contents;
        try { contents = json.writeValueAsString(new Contents(itemId, item.getName(), beneficiary,
                account.getStripeAccountId(), face, fee.payerFee(), snapshot)); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
        var binding = new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(),
                "MEMBERSHIP_CHECKOUT", kind + ":" + scopeId, itemId.toString(), fee.chargeAmount(), "JPY",
                contents, "STRIPE_ELEMENT_ONE_TIME");
        return new Quote(binding, new Prepared(null, itemId, item.getName(), beneficiary,
                account.getStripeAccountId(), face, fee.payerFee(), fee.chargeAmount(), "JPY"), snapshot);
    }
}
