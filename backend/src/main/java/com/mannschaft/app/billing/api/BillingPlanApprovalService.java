package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingChangePreviewEntity;
import com.mannschaft.app.billing.BillingChangePreviewRepository;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingPayerHandoverRequestRepository;
import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.PayerHandoverStatus;
import com.mannschaft.app.billing.ScopeMemberCountService;
import com.mannschaft.app.common.BusinessException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 見積りと現在の契約・価格・Customer から本人確認の内容を再構成する。 */
@Service
@RequiredArgsConstructor
class BillingPlanApprovalService {
    private final BillingContractRepository contracts;
    private final BillingChangePreviewRepository previews;
    private final BillingPriceBandVersionRepository bands;
    private final BillingCustomerJpaRepository customers;
    private final BillingPayerHandoverRequestRepository handovers;
    private final BillingAccessGuard access;
    private final ScopeMemberCountService members;
    private final PaymentApprovalService approvals;
    private final BillingPlanApprovalAttemptRepository attempts;
    private final ObjectMapper mapper;
    private final Clock clock;

    record Details(UUID contractId, UUID previewId, long contractVersion, String fromPlan, String toPlan,
                   UUID fromBand, UUID toBand, String stripePrice, long fromAmount, long nextAmount,
                   long initialAmount, String currency, long amountExcludingTax, long taxAmount, String invoiceTaxName, Integer invoiceTaxRate,
                   Instant stripePeriodStart, Instant stripePeriodEnd,
                   java.util.List<com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine> lines,
                   com.mannschaft.app.payment.stripe.StripePaymentProvider.FutureInvoicePreview nextInvoice,
                   String taxSnapshot, UUID priceVersion, Instant periodStart, Instant nextAt, Instant prorationAt,
                   Integer members, Long payer, UUID customerId, String stripeCustomer, String subscription) { }
    record Resolved(PaymentApprovalStore.ApprovalBinding binding, Details details) { }
    record Prepared(UUID transactionId, UUID contractId, UUID previewId, String fromPlan, String toPlan,
                    long amount, String currency, long nextAmount, Instant nextAt, Instant expiresAt,
                    java.util.List<com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine> lines,
                    java.util.List<com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine> nextLines) { }

    BillingContractEntity authorize(long actorId, UUID contractId) {
        var contract = contracts.findByIdAndDeletedAtIsNull(contractId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        if (!access.canManageByActorId(actorId, contract.getScopeKind(), contract.getScopeId())) {
            throw access.isScopeMember(actorId, contract.getScopeKind(), contract.getScopeId())
                    ? new BusinessException(EntitlementErrorCode.SCOPE_FORBIDDEN)
                    : new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
        requireDedicatedPayer(actorId, contract);
        return contract;
    }

    static void requireDedicatedPayer(long actorId, BillingContractEntity contract) {
        if (contract.getInitialCardRegistrationId() != null && !Objects.equals(contract.getPayerUserId(), actorId)) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
    }

    BillingCustomerEntity requireCurrentCustomer(BillingContractEntity contract) {
        if (contract.getBillingCustomerId() == null || contract.getPspCustomerRef() == null
                || contract.getPspCustomerRef().isBlank()) throw required();
        var customer = customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                        contract.getBillingCustomerId(), contract.getScopeKind(), contract.getScopeId(), "ACTIVE")
                .filter(c -> c.getPspCustomerRef() != null && !c.getPspCustomerRef().isBlank())
                .orElseThrow(BillingPlanApprovalService::required);
        boolean sameCustomer = Objects.equals(customer.getPspCustomerRef(), contract.getPspCustomerRef());
        if (contract.getInitialCardRegistrationId() == null) {
            if (!sameCustomer) throw required();
            return customer;
        }

        // 専用 Customer は引継ぎで作った契約にだけ属する。論理 Customer の Stripe ID で置換しない。
        if (sameCustomer || contract.getHandoverRequestId() == null
                || (contract.getScopeKind() != EntitlementScopeKind.TEAM
                    && contract.getScopeKind() != EntitlementScopeKind.ORG)
                || contract.getPayerUserId() == null || contract.getPspSubscriptionRef() == null
                || contract.getPspSubscriptionRef().isBlank()
                || handovers.findById(contract.getHandoverRequestId())
                .filter(h -> h.getStatus() == PayerHandoverStatus.COMPLETED)
                .filter(h -> Objects.equals(h.getNewContractId(), contract.getId()))
                .filter(h -> h.getScopeKind() == contract.getScopeKind() && Objects.equals(h.getScopeId(), contract.getScopeId()))
                .filter(h -> Objects.equals(h.getNewPayerUserId(), contract.getPayerUserId()))
                .filter(h -> Objects.equals(h.getPspNewSubscriptionRef(), contract.getPspSubscriptionRef()))
                .isEmpty()) throw required();
        return customer;
    }

    Resolved resolve(PaymentApprovalActor actor, UUID contractId, UUID previewId) {
        BillingContractEntity contract = authorize(actor.userId(), contractId);
        BillingChangePreviewEntity preview = previews.findByIdAndContractIdAndDeletedAtIsNull(previewId, contractId)
                .filter(p -> Objects.equals(p.getActorId(), actor.userId()))
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        Instant now = clock.instant();
        if (preview.getConsumedAt() != null || preview.getExpiresAt() == null || !preview.getExpiresAt().isAfter(now)
                || contract.getStatus() != ContractStatus.ACTIVE || contract.getCancelledAt() != null
                || !Objects.equals(preview.getContractVersion(), contract.getVersion())
                || preview.getScopeKind() != contract.getScopeKind() || !Objects.equals(preview.getScopeId(), contract.getScopeId())
                || !Objects.equals(preview.getBillingCustomerId(), contract.getBillingCustomerId())
                || !Objects.equals(preview.getMemberCount(), members.countActiveMembers(contract.getScopeKind(), contract.getScopeId()))
                || contract.getPspSubscriptionRef() == null || contract.getPspSubscriptionRef().isBlank()
                || contract.getPayerUserId() == null) throw required();
        Instant periodEnd = contract.getCurrentPeriodEnd() == null ? null : contract.getCurrentPeriodEnd().atZone(clock.getZone()).toInstant();
        if (!Objects.equals(preview.getPeriodEnd(), periodEnd)) throw required();
        var customer = requireCurrentCustomer(contract);
        var from = bands.findByIdAndDeletedAtIsNull(preview.getFromPriceBandVersionId()).orElseThrow(BillingPlanApprovalService::required);
        var to = bands.findByIdAndDeletedAtIsNull(preview.getToPriceBandVersionId())
                .filter(b -> b.getStatus() == BillingPriceVersionStatus.ACTIVE)
                .filter(b -> b.getStripePriceRef() != null && !b.getStripePriceRef().isBlank())
                .filter(b -> b.getEffectiveFrom() != null && !b.getEffectiveFrom().isAfter(now))
                .filter(b -> b.getEffectiveUntil() == null || b.getEffectiveUntil().isAfter(now))
                .filter(b -> b.getScopeKind() == contract.getScopeKind() && Objects.equals(b.getProductKey(), preview.getProductKey()))
                .orElseThrow(BillingPlanApprovalService::required);
        BillingPlanChangePreviewService.AmountSnapshot amount = readAmount(preview.getAmountSnapshot());
        if (amount.stripeAmountDueNow() < 0 || amount.lines() == null || amount.currency() == null || amount.currency().isBlank()
                || amount.fromAmountIncludingTax() != from.getAmountIncludingTax()
                || amount.toAmountIncludingTax() != to.getAmountIncludingTax()
                || to.getCurrency() == null || !amount.currency().equalsIgnoreCase(to.getCurrency())) throw required();
        var next = amount.nextInvoice();
        if (next == null || next.currency() == null || !next.currency().equalsIgnoreCase(amount.currency())
                || next.amountDue() == null || next.amountDue() < 0 || next.totalExcludingTax() == null
                || next.taxAmount() == null || next.lines() == null || next.lines().isEmpty()
                || preview.getPeriodEnd() == null
                || next.lines().stream().anyMatch(line -> line.periodStart() == null
                        || line.periodStart().longValue() != preview.getPeriodEnd().getEpochSecond())) throw required();
        var tax = readTax(preview.getTaxSnapshot());
        if (!Objects.equals(tax.taxName(), to.getTaxNameSnapshot())
                || !Objects.equals(tax.taxRateBasisPoints(), to.getTaxRateBasisPoints())) throw required();
        String currency = amount.currency().toUpperCase(Locale.ROOT);
        var details = new Details(contractId, previewId, preview.getContractVersion(), contract.getPlanKey(), preview.getProductKey(),
                from.getId(), to.getId(), to.getStripePriceRef(), amount.fromAmountIncludingTax(), amount.toAmountIncludingTax(),
                amount.stripeAmountDueNow(), currency, amount.amountExcludingTax(), amount.taxAmount(),
                amount.invoiceTaxName(), amount.invoiceTaxRate(), amount.stripePeriodStart(), amount.stripePeriodEnd(), amount.lines(), next,
                preview.getTaxSnapshot(), to.getPriceVersionId(),
                preview.getPeriodStart(), preview.getPeriodEnd(), preview.getProrationAt(),
                preview.getMemberCount(), contract.getPayerUserId(), customer.getId(), contract.getPspCustomerRef(), contract.getPspSubscriptionRef());
        String contents = json(details);
        String scope = contract.getScopeKind().name() + ":" + contract.getScopeId();
        String paymentMethod = "SUBSCRIPTION:" + contract.getPspSubscriptionRef();
        PaymentApprovalStore.ApprovalBinding binding = amount.stripeAmountDueNow() == 0
                ? new PaymentApprovalStore.ZeroAmountBinding(actor.userId().toString(), actor.sessionHash(), "BILLING_PLAN_CHANGE",
                    scope, previewId.toString(), currency, contents, paymentMethod)
                : new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(), "BILLING_PLAN_CHANGE",
                    scope, previewId.toString(), amount.stripeAmountDueNow(), currency, contents, paymentMethod);
        return new Resolved(binding, details);
    }

    Prepared prepare(PaymentApprovalActor actor, UUID contractId, UUID previewId) {
        Resolved resolved = resolve(actor, contractId, previewId);
        var d = resolved.details();
        var expiry = previews.findByIdAndContractIdAndDeletedAtIsNull(previewId, contractId).orElseThrow(BillingPlanApprovalService::required).getExpiresAt();
        return new Prepared(approvals.prepare(resolved.binding()), contractId, previewId, d.fromPlan(), d.toPlan(),
                d.initialAmount(), d.currency(), d.nextInvoice().amountDue(), d.nextAt(), expiry, d.lines(), d.nextInvoice().lines());
    }

    void record(PaymentApprovalActor actor, UUID approvalId, UUID previewId, UUID contractId, UUID changeId, Details details) {
        attempts.saveAndFlush(BillingPlanApprovalAttemptEntity.builder().approvalId(approvalId).previewId(previewId)
                .contractId(contractId).changeId(changeId).billingCustomerId(details.customerId())
                .stripeCustomerRef(details.stripeCustomer()).actorId(actor.userId()).sessionHash(actor.sessionHash())
                .createdAt(clock.instant()).build());
    }

    void requireAttempt(PaymentApprovalActor actor, UUID contractId, UUID changeId, UUID approvalId, UUID previewId) {
        var attempt = requireOwnedAttempt(actor, contractId, changeId, approvalId, previewId);
        if (!Objects.equals(attempt.getSessionHash(), actor.sessionHash())) throw required();
    }

    BillingPlanApprovalAttemptEntity requireOwnedAttempt(PaymentApprovalActor actor, UUID contractId, UUID changeId,
                                                           UUID approvalId, UUID previewId) {
        BillingContractEntity contract = authorize(actor.userId(), contractId);
        if (changeId == null && approvalId == null) throw required();
        var attempt = (changeId == null ? attempts.findByApprovalId(approvalId) : attempts.findByChangeId(changeId))
                .orElseThrow(BillingPlanApprovalService::required);
        if (!Objects.equals(attempt.getActorId(), actor.userId())
                || !Objects.equals(attempt.getContractId(), contractId)
                || (approvalId != null && !Objects.equals(attempt.getApprovalId(), approvalId))
                || (previewId != null && !Objects.equals(attempt.getPreviewId(), previewId))
                || !Objects.equals(attempt.getBillingCustomerId(), contract.getBillingCustomerId())
                || !Objects.equals(attempt.getStripeCustomerRef(), contract.getPspCustomerRef())) throw required();
        requireCurrentCustomer(contract);
        return attempt;
    }

    private BillingPlanChangePreviewService.AmountSnapshot readAmount(String value) {
        try { return mapper.readValue(value, BillingPlanChangePreviewService.AmountSnapshot.class); }
        catch (JsonProcessingException | IllegalArgumentException e) { throw required(); }
    }
    private BillingPlanChangePreviewService.TaxSnapshot readTax(String value) {
        try { return mapper.readValue(value, BillingPlanChangePreviewService.TaxSnapshot.class); }
        catch (JsonProcessingException | IllegalArgumentException e) { throw required(); }
    }
    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("承認内容を直列化できません", e); }
    }
    private static BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
