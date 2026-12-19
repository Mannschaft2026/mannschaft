package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingChangePreviewRepository;
import com.mannschaft.app.billing.BillingContractChangeRepository;
import com.mannschaft.app.billing.BillingContractChangeStatus;
import com.mannschaft.app.common.BusinessException;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 別の署名済みトークンで同じ 3DS 試行を継続するための再確認。新しい変更は作らない。 */
@Service
@RequiredArgsConstructor
class BillingPlanContinuationApprovalService {
    private final BillingPlanApprovalService plans;
    private final BillingContractChangeRepository changes;
    private final BillingChangePreviewRepository previews;
    private final PaymentApprovalService approvals;
    private final com.mannschaft.app.billing.BillingPlanChangeGateway gateway;
    private final ObjectMapper mapper;
    private final Clock clock;

    record Context(UUID contractId, UUID changeId, UUID previewId, UUID operationId, UUID customerId,
                   String customerRef, String subscriptionRef, String invoiceRef, long changeVersion,
                   String fromPlan, String toPlan, Instant expiresAt, Instant nextAt, String amountSnapshot, String intentRef, String paymentMethodRef, String paymentMethodBrand, String paymentMethodLast4) { }
    record Resolved(PaymentApprovalStore.ApprovalBinding binding, Context context,
                    BillingPlanChangePreviewService.AmountSnapshot amount) { }
    record Prepared(UUID transactionId, UUID contractId, UUID changeId, String fromPlan, String toPlan,
                    long amount, String currency, long nextAmount, Instant nextAt, Instant expiresAt,
                    java.util.List<com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine> lines,
                    java.util.List<com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine> nextLines,
                    String paymentMethodBrand, String paymentMethodLast4) { }

    Resolved resolve(PaymentApprovalActor actor, UUID contractId, UUID changeId) {
        var attempt = plans.requireOwnedAttempt(actor, contractId, changeId, null, null);
        var contract = plans.authorize(actor.userId(), contractId);
        var change = changes.findByIdAndDeletedAtIsNull(changeId)
                .filter(c -> Objects.equals(c.getContractId(), contractId))
                .filter(c -> Objects.equals(c.getCreatedBy(), actor.userId()))
                .filter(c -> Objects.equals(c.getBillingCustomerId(), attempt.getBillingCustomerId()))
                .filter(c -> Objects.equals(c.getStripeSubscriptionRef(), contract.getPspSubscriptionRef()))
                .filter(c -> c.getStatus() == BillingContractChangeStatus.REQUIRES_ACTION)
                .filter(c -> c.getStripeInvoiceRef() != null && !c.getStripeInvoiceRef().isBlank())
                .filter(c -> c.getPendingUpdateExpiresAt() != null && c.getPendingUpdateExpiresAt().isAfter(clock.instant()))
                .orElseThrow(BillingPlanContinuationApprovalService::required);
        var preview = previews.findByIdAndContractIdAndDeletedAtIsNull(attempt.getPreviewId(), contractId)
                .filter(p -> Objects.equals(p.getActorId(), actor.userId()))
                .filter(p -> Objects.equals(p.getBillingCustomerId(), attempt.getBillingCustomerId()))
                .filter(p -> Objects.equals(p.getToPriceBandVersionId(), change.getToPriceBandVersionId()))
                .filter(p -> Objects.equals(p.getFromPriceBandVersionId(), change.getFromPriceBandVersionId()))
                .orElseThrow(BillingPlanContinuationApprovalService::required);
        BillingPlanChangePreviewService.AmountSnapshot amount;
        try { amount = mapper.readValue(preview.getAmountSnapshot(), BillingPlanChangePreviewService.AmountSnapshot.class); }
        catch (JsonProcessingException | IllegalArgumentException e) { throw required(); }
        if (amount.stripeAmountDueNow() < 0 || amount.currency() == null || amount.currency().isBlank()
                || amount.lines() == null || amount.nextInvoice() == null || amount.nextInvoice().amountDue() == null
                || amount.nextInvoice().lines() == null) throw required();
        var action = gateway.retrievePaymentAction(change.getStripeSubscriptionRef(), change.getStripeInvoiceRef())
                .orElseThrow(BillingPlanContinuationApprovalService::required);
        if (action.intentRef() == null || action.intentRef().isBlank() || action.paymentMethodRef() == null
                || !Objects.equals(action.paymentMethodRef(), attempt.getPaymentMethodRef())
                || !Objects.equals(action.invoiceRef(), change.getStripeInvoiceRef())
                || !Objects.equals(action.customerRef(), attempt.getStripeCustomerRef())
                || !Objects.equals(action.subscriptionRef(), change.getStripeSubscriptionRef())
                || !Objects.equals(action.operationRef(), change.getOperationId().toString())
                || action.intentAmount() == null || action.invoiceAmount() == null
                || action.intentAmount() != amount.stripeAmountDueNow() || action.invoiceAmount() != amount.stripeAmountDueNow()
                || action.intentCurrency() == null || !amount.currency().equalsIgnoreCase(action.intentCurrency())
                || action.invoiceCurrency() == null || !amount.currency().equalsIgnoreCase(action.invoiceCurrency())
                || !Objects.equals(action.lines(), amount.lines())) throw required();
        var display = gateway.paymentMethodDisplay(action.paymentMethodRef(), attempt.getStripeCustomerRef());
        if (display == null || display.brand() == null || display.brand().isBlank() || display.last4() == null
                || !display.last4().matches("[0-9]{4}")) throw required();
        plans.pinPaymentIntent(changeId, action.intentRef());
        var context = new Context(contractId, changeId, preview.getId(), change.getOperationId(), attempt.getBillingCustomerId(),
                attempt.getStripeCustomerRef(), change.getStripeSubscriptionRef(), change.getStripeInvoiceRef(), change.getVersion(),
                change.getFromPlanKey(), change.getToPlanKey(), change.getPendingUpdateExpiresAt(), preview.getPeriodEnd(), preview.getAmountSnapshot(), action.intentRef(), action.paymentMethodRef(), display.brand(), display.last4());
        String contents;
        try { contents = mapper.writeValueAsString(context); }
        catch (JsonProcessingException e) { throw new IllegalStateException("継続確認内容を直列化できません", e); }
        String currency = amount.currency().toUpperCase(Locale.ROOT);
        String scope = contract.getScopeKind().name() + ":" + contract.getScopeId();
        String paymentMethod = action.paymentMethodRef();
        PaymentApprovalStore.ApprovalBinding binding = amount.stripeAmountDueNow() == 0
                ? new PaymentApprovalStore.ZeroAmountBinding(actor.userId().toString(), actor.sessionHash(), "BILLING_PLAN_ACTION_CONTINUE",
                    scope, changeId.toString(), currency, contents, paymentMethod)
                : new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(), "BILLING_PLAN_ACTION_CONTINUE",
                    scope, changeId.toString(), amount.stripeAmountDueNow(), currency, contents, paymentMethod);
        return new Resolved(binding, context, amount);
    }

    Prepared prepare(PaymentApprovalActor actor, UUID contractId, UUID changeId) {
        Resolved resolved = resolve(actor, contractId, changeId);
        var c = resolved.context();
        var a = resolved.amount();
        return new Prepared(approvals.prepare(resolved.binding()), contractId, changeId, c.fromPlan(), c.toPlan(),
                a.stripeAmountDueNow(), a.currency().toUpperCase(Locale.ROOT), a.nextInvoice().amountDue(), c.nextAt(), c.expiresAt(),
                a.lines(), a.nextInvoice().lines(), c.paymentMethodBrand(), c.paymentMethodLast4());
    }

    Context requireApproved(PaymentApprovalActor actor, UUID contractId, UUID changeId, UUID transactionId) {
        if (transactionId == null) throw required();
        var resolved = resolve(actor, contractId, changeId);
        var binding = resolved.binding();
        try {
            approvals.requireConsumed(transactionId, binding);
        } catch (BusinessException e) {
            if (e.getErrorCode() != PaymentApprovalErrorCode.REQUIRED) throw e;
            // 同じ内容の検証済み承認だけを初回に原子的に消費する。再取得は期限内の消費済み状態を再照合する。
            approvals.consume(transactionId, binding);
        }
        return resolved.context();
    }

    private static BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
