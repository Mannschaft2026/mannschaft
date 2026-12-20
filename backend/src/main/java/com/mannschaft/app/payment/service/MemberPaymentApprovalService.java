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
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.payment.FeePolicyResolver;
import com.mannschaft.app.payment.PaymentFeeCalculator;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.escrow.EscrowSourceKind;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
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
    private final NameResolverService names;
    private final MemberPaymentApprovalAttemptService attempts;
    private final ConnectChargeService charges;
    private final StringRedisTemplate redis;

    public record Prepared(UUID transactionId, Long itemId, String itemName, Long beneficiaryUserId,
                           String beneficiaryName, String recipient, long faceAmount, long payerFee,
                           long amount, String currency) { }
    private record Quote(PaymentApprovalStore.Binding binding, Prepared prepared, ApprovedChargeSnapshot snapshot,
                         boolean donation) { }
    private record Contents(Long itemId, String itemName, PaymentItemType itemType, java.time.LocalDate startsOn,
                            java.time.LocalDate endsOn, Long beneficiary, String beneficiaryName,
                            String recipient, String stripeAccount, long faceAmount, long payerFee,
                            ApprovedChargeSnapshot snapshot, String tournamentContext) { }

    public Prepared prepare(Long itemId, Long beneficiary, PaymentApprovalActor actor) {
        Quote quote = quote(itemId, beneficiary, actor);
        UUID id = approvals.prepare(quote.binding());
        Prepared p = quote.prepared();
        return new Prepared(id, p.itemId(), p.itemName(), p.beneficiaryUserId(), p.beneficiaryName(),
                p.recipient(), p.faceAmount(), p.payerFee(), p.amount(), p.currency());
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
        return checkoutWithContext(itemId, beneficiary, actor, id, idempotencyKey, null);
    }

    public Prepared prepareWithContext(Long itemId, Long beneficiary, PaymentApprovalActor actor, String context) {
        Quote quote = quote(itemId, beneficiary, actor, null, context);
        Prepared p = quote.prepared();
        return new Prepared(approvals.prepare(quote.binding()), p.itemId(), p.itemName(), p.beneficiaryUserId(),
                p.beneficiaryName(), p.recipient(), p.faceAmount(), p.payerFee(), p.amount(), p.currency());
    }

    public ApiResponse<WebAuthnReauthenticateBeginResponse> beginWithContext(Long itemId, Long beneficiary,
            PaymentApprovalActor actor, UUID id, String context) {
        return approvals.beginPasskey(id, quote(itemId, beneficiary, actor, null, context).binding());
    }

    public void completeWithContext(Long itemId, Long beneficiary, PaymentApprovalActor actor, UUID id,
            WebAuthnReauthenticateCompleteRequest assertion, String context) {
        approvals.completePasskey(id, quote(itemId, beneficiary, actor, null, context).binding(), assertion);
    }

    public MfaEmailSendResponse sendEmailWithContext(Long itemId, Long beneficiary, PaymentApprovalActor actor,
            UUID id, String context) {
        return approvals.sendEmail(id, quote(itemId, beneficiary, actor, null, context).binding());
    }

    public void verifyEmailWithContext(Long itemId, Long beneficiary, PaymentApprovalActor actor, UUID id,
            String code, String context) {
        approvals.verifyEmail(id, quote(itemId, beneficiary, actor, null, context).binding(), code);
    }

    public ConnectCheckoutResponse checkoutWithContext(Long itemId, Long beneficiary, PaymentApprovalActor actor,
            UUID id, String idempotencyKey, String context) {
        return checkoutWithContext(itemId, beneficiary, actor, id, idempotencyKey, context, () -> context);
    }

    public ConnectCheckoutResponse checkoutWithContext(Long itemId, Long beneficiary, PaymentApprovalActor actor,
            UUID id, String idempotencyKey, String context, java.util.function.Supplier<String> freshContext) {
        if (id == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        var existing = attempts.find(id);
        if (existing == null) {
            Quote current = quote(itemId, beneficiary, actor, null, context);
            approvals.consume(id, current.binding());
            attempts.reserve(id, itemId, beneficiary, actor, idempotencyKey,
                    current.binding(), current.snapshot(), current.donation());
        }

        final boolean[] startedNow = {false};
        MemberPaymentApprovalAttemptService.Attempt attempt;
        try {
            attempt = attempts.startSending(id, locked -> {
                boolean reserved = "RESERVED".equals(locked.state());
                Quote current = quote(itemId, beneficiary, actor,
                        reserved ? null : locked.snapshot().recoveryAmount(), freshContext.get());
                attempts.requireSame(locked, id, itemId, beneficiary, actor, idempotencyKey, current.binding());
                if (reserved) {
                    approvals.requireConsumed(id, locked.binding());
                    requireRedisAvailable();
                    startedNow[0] = true;
                }
            });
        } catch (RuntimeException failure) {
            // 条件変更や送信前の障害であっても、既にSENDINGなら決して解放しない。
            attempts.abandonReserved(id, actor, idempotencyKey);
            throw failure;
        }

        String stripeKey = "approval-" + id;
        boolean hasEscrow = charges.hasExistingIdempotencyKey(stripeKey);
        if (!hasEscrow) {
            // Stripe の同一キー保持期間を超えた不明試行は、新しいPIになるため送らない。
            if (!MemberPaymentRetryWindow.permits(false, attempt.sendingStartedAt(),
                    java.time.Instant.now())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            if (!startedNow[0]) requireRedisAvailable();
        }
        ConnectCheckoutResponse result = access.createApprovedConnectCheckout(itemId, beneficiary, actor.userId(),
                stripeKey, attempt.snapshot());
        attempts.recordPayment(id, result.getMemberPaymentId());
        return result;
    }

    private void requireRedisAvailable() {
        String pong = redis.execute((RedisCallback<String>) connection -> connection.ping());
        if (!"PONG".equalsIgnoreCase(pong)) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }

    /** まとめ払いは、同じ正本の明細を親取引へ取り込む。 */
    public record BatchLine(Prepared prepared, PaymentApprovalStore.Binding binding,
                            ApprovedChargeSnapshot snapshot, boolean donation) { }

    public BatchLine quoteBatchLine(Long itemId, Long beneficiary, PaymentApprovalActor actor, Long recoveryOverride) {
        Quote q = quote(itemId, beneficiary, actor, recoveryOverride, null);
        return new BatchLine(q.prepared(), q.binding(), q.snapshot(), q.donation());
    }

    BatchLine quoteAuthorizedBatchLine(Long itemId, Long beneficiary, PaymentApprovalActor actor, Long recoveryOverride) {
        Quote q = quote(itemId, beneficiary, actor, recoveryOverride, null, false);
        return new BatchLine(q.prepared(), q.binding(), q.snapshot(), q.donation());
    }

    /** 照会済み明細の回収配分だけを置換し、認可や価格を二重照会しない。 */
    public BatchLine withRecovery(BatchLine line, long recovery) {
        if (recovery < 0) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        try {
            Contents c = json.readValue(line.binding().contents(), Contents.class);
            ApprovedChargeSnapshot old = line.snapshot();
            if (!old.equals(c.snapshot())) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            var snapshot = new ApprovedChargeSnapshot(old.chargeAmount(), old.currency(), old.payeeConnectAccountId(),
                    old.stripeAccountId(), old.paymentMethodId(), old.confirmImmediately(), old.applicationFeeAmount(),
                    old.feePolicy(), recovery);
            var changed = new Contents(c.itemId(), c.itemName(), c.itemType(), c.startsOn(), c.endsOn(), c.beneficiary(),
                    c.beneficiaryName(), c.recipient(), c.stripeAccount(), c.faceAmount(), c.payerFee(), snapshot,
                    c.tournamentContext());
            var b = line.binding();
            var binding = new PaymentApprovalStore.Binding(b.user(), b.session(), b.operation(), b.scope(), b.purchaseKey(),
                    b.amount(), b.currency(), json.writeValueAsString(changed), b.paymentMethod());
            return new BatchLine(line.prepared(), binding, snapshot, line.donation());
        } catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    private Quote quote(Long itemId, Long beneficiary, PaymentApprovalActor actor) {
        return quote(itemId, beneficiary, actor, null, null);
    }

    private Quote quote(Long itemId, Long beneficiary, PaymentApprovalActor actor, Long recoveryOverride, String context) {
        return quote(itemId, beneficiary, actor, recoveryOverride, context, true);
    }

    private Quote quote(Long itemId, Long beneficiary, PaymentApprovalActor actor, Long recoveryOverride, String context,
                        boolean requireAuthorization) {
        if (requireAuthorization) access.requirePurchasable(itemId, beneficiary, actor.userId());
        PaymentItemEntity item = items.findByIdOrThrow(itemId);
        if (!Boolean.TRUE.equals(item.getIsActive()) || !"JPY".equalsIgnoreCase(item.getCurrency())
                || item.getAmount() == null || (item.getTermEndsOn() != null
                && item.getTermEndsOn().isBefore(java.time.LocalDate.now(com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE)))) {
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
        com.mannschaft.app.payment.FeeBreakdown fee;
        try { fee = calculator.calculate(face, policy); }
        catch (IllegalArgumentException ex) { throw new BusinessException(ConnectPaymentErrorCode.FEE_EXCEEDS_FACE_AMOUNT); }
        long outstanding = recoveryBalances.findByConnectAccountIdAndCurrencyAndDeletedAtIsNull(account.getId(), "JPY")
                .map(b -> b.getOutstandingAmount() == null ? 0L : b.getOutstandingAmount()).orElse(0L);
        long recovery = recoveryOverride != null ? recoveryOverride
                : FeeRecoveryCalculator.recoveryToApply(outstanding, fee.chargeAmount(), fee.applicationFeeAmount());
        var snapshot = new ApprovedChargeSnapshot(fee.chargeAmount(), "JPY", account.getId(),
                account.getStripeAccountId(), null, false, fee.applicationFeeAmount(), policy, recovery);
        String recipient = names.resolveScopeName(kind == ScopeKind.TEAM ? "TEAM" : "ORGANIZATION", scopeId);
        String beneficiaryName = names.resolveUserFullName(beneficiary);
        String contents;
        try { contents = json.writeValueAsString(new Contents(itemId, item.getName(), item.getType(),
                item.getTermStartsOn(), item.getTermEndsOn(), beneficiary, beneficiaryName, recipient,
                account.getStripeAccountId(), face, fee.payerFee(), snapshot, context)); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
        var binding = new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(),
                context == null ? "MEMBERSHIP_CHECKOUT" : "TOURNAMENT_FEE_CHECKOUT", kind + ":" + scopeId, itemId.toString(), fee.chargeAmount(), "JPY",
                contents, "STRIPE_ELEMENT_ONE_TIME");
        return new Quote(binding, new Prepared(null, itemId, item.getName(), beneficiary, beneficiaryName,
                recipient, face, fee.payerFee(), fee.chargeAmount(), "JPY"), snapshot,
                item.getType() == PaymentItemType.DONATION);
    }
}
