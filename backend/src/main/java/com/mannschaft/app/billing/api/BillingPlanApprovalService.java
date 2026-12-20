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
import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.ScopeMemberCountService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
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
public class BillingPlanApprovalService {
    private final BillingContractRepository contracts;
    private final BillingChangePreviewRepository previews;
    private final BillingPriceBandVersionRepository bands;
    private final BillingCustomerJpaRepository customers;
    private final BillingAccessGuard access;
    private final ScopeMemberCountService members;
    private final PaymentApprovalService approvals;
    private final com.mannschaft.app.billing.BillingPlanChangeGateway planChangeGateway;
    private final BillingPlanApprovalAttemptRepository attempts;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final SecretTokenVault vault = new SecretTokenVault();

    public record Details(UUID contractId, UUID previewId, long contractVersion, String fromPlan, String toPlan,
                   UUID fromBand, UUID toBand, String stripePrice, long fromAmount, long nextAmount,
                   long initialAmount, String currency, long amountExcludingTax, long taxAmount, String invoiceTaxName, Integer invoiceTaxRate,
                   Instant stripePeriodStart, Instant stripePeriodEnd,
                   java.util.List<com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine> lines,
                   com.mannschaft.app.payment.stripe.StripePaymentProvider.FutureInvoicePreview nextInvoice,
                   String taxSnapshot, UUID priceVersion, Instant periodStart, Instant nextAt, Instant prorationAt,
                   Integer members, Long payer, UUID customerId, String stripeCustomer, String subscription, String paymentMethod, String paymentMethodBrand, String paymentMethodLast4) { }
    record Resolved(PaymentApprovalStore.ApprovalBinding binding, Details details) { }
    public record ConsumedManualInvoiceApproval(UUID approvalId, Details details, String detailsSeal, Instant expiresAt) { }
    record Prepared(UUID transactionId, UUID contractId, UUID previewId, String fromPlan, String toPlan,
                    long amount, String currency, long nextAmount, Instant nextAt, Instant expiresAt,
                    java.util.List<com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine> lines,
                    java.util.List<com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine> nextLines,
                    String paymentMethodBrand, String paymentMethodLast4) { }

    BillingContractEntity authorize(long actorId, UUID contractId) {
        var contract = contracts.findByIdAndDeletedAtIsNull(contractId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        if (!access.canManageByActorId(actorId, contract.getScopeKind(), contract.getScopeId())) {
            throw access.isScopeMember(actorId, contract.getScopeKind(), contract.getScopeId())
                    ? new BusinessException(EntitlementErrorCode.SCOPE_FORBIDDEN)
                    : new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
        return contract;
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
        var customer = customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                preview.getBillingCustomerId(), contract.getScopeKind(), contract.getScopeId(), "ACTIVE")
                .filter(c -> c.getPspCustomerRef() != null && !c.getPspCustomerRef().isBlank())
                .filter(c -> Objects.equals(c.getPspCustomerRef(), contract.getPspCustomerRef()))
                .orElseThrow(BillingPlanApprovalService::required);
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
        String paymentMethod = planChangeGateway.effectivePaymentMethod(contract.getPspSubscriptionRef(), customer.getPspCustomerRef());
        if (paymentMethod == null || paymentMethod.isBlank()) throw required();
        var display = planChangeGateway.paymentMethodDisplay(paymentMethod, customer.getPspCustomerRef());
        if (display == null || display.brand() == null || display.brand().isBlank() || display.last4() == null
                || !display.last4().matches("[0-9]{4}")) throw required();
        var details = new Details(contractId, previewId, preview.getContractVersion(), contract.getPlanKey(), preview.getProductKey(),
                from.getId(), to.getId(), to.getStripePriceRef(), amount.fromAmountIncludingTax(), amount.toAmountIncludingTax(),
                amount.stripeAmountDueNow(), currency, amount.amountExcludingTax(), amount.taxAmount(),
                amount.invoiceTaxName(), amount.invoiceTaxRate(), amount.stripePeriodStart(), amount.stripePeriodEnd(), amount.lines(), next,
                preview.getTaxSnapshot(), to.getPriceVersionId(),
                preview.getPeriodStart(), preview.getPeriodEnd(), preview.getProrationAt(),
                preview.getMemberCount(), contract.getPayerUserId(), customer.getId(), customer.getPspCustomerRef(), contract.getPspSubscriptionRef(), paymentMethod, display.brand(), display.last4());
        return new Resolved(binding(actor, contract, details), details);
    }

    private PaymentApprovalStore.ApprovalBinding binding(PaymentApprovalActor actor, BillingContractEntity contract, Details details) {
        String contents = json(details);
        String scope = contract.getScopeKind().name() + ":" + contract.getScopeId();
        return details.initialAmount() == 0
                ? new PaymentApprovalStore.ZeroAmountBinding(actor.userId().toString(), actor.sessionHash(), "BILLING_PLAN_CHANGE",
                    scope, details.previewId().toString(), details.currency(), contents, details.paymentMethod())
                : new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(), "BILLING_PLAN_CHANGE",
                    scope, details.previewId().toString(), details.initialAmount(), details.currency(), contents, details.paymentMethod());
    }

    Prepared prepare(PaymentApprovalActor actor, UUID contractId, UUID previewId) {
        Resolved resolved = resolve(actor, contractId, previewId);
        var d = resolved.details();
        var expiry = previews.findByIdAndContractIdAndDeletedAtIsNull(previewId, contractId).orElseThrow(BillingPlanApprovalService::required).getExpiresAt();
        return new Prepared(approvals.prepare(resolved.binding()), contractId, previewId, d.fromPlan(), d.toPlan(),
                d.initialAmount(), d.currency(), d.nextInvoice().amountDue(), d.nextAt(), expiry, d.lines(), d.nextInvoice().lines(), d.paymentMethodBrand(), d.paymentMethodLast4());
    }

    void record(PaymentApprovalActor actor, UUID approvalId, UUID previewId, UUID contractId, UUID changeId, Details details) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("承認済み見積りの保存には予約 transaction が必要です");
        }
        if (details == null || !Objects.equals(details.contractId(), contractId)
                || !Objects.equals(details.previewId(), previewId)) throw required();
        String approvedJson = json(details);
        requireSafeSnapshot(approvedJson);
        attempts.saveAndFlush(BillingPlanApprovalAttemptEntity.builder().approvalId(approvalId).previewId(previewId)
                .contractId(contractId).changeId(changeId).billingCustomerId(details.customerId())
                .stripeCustomerRef(details.stripeCustomer()).paymentMethodRef(details.paymentMethod()).approvedDetailsJson(approvedJson).actorId(actor.userId()).sessionHash(actor.sessionHash())
                .createdAt(clock.instant()).build());
    }

    /** 内部決済処理専用。旧行の欠落・破損と試行正本との不一致は失敗にする。 */
    public Details requireApprovedDetails(UUID changeId) {
        if (changeId == null) throw required();
        var attempt = attempts.findByChangeId(changeId).orElseThrow(BillingPlanApprovalService::required);
        return readApprovedDetails(attempt);
    }

    /** 手動請求書の追加認証専用。予約済みの承認を再現し、元の承認の期限を使う。 */
    public ConsumedManualInvoiceApproval requireConsumedManualInvoiceApproval(
            PaymentApprovalActor actor, BillingContractEntity contract, UUID changeId) {
        var attempt = requireOwnedAttempt(actor, contract.getId(), changeId, null, null);
        if (!Objects.equals(actor.sessionHash(), attempt.getSessionHash())) throw required();
        var details = readApprovedDetails(attempt);
        var preview = previews.findByIdAndContractIdAndDeletedAtIsNull(details.previewId(), contract.getId())
                .filter(p -> Objects.equals(p.getActorId(), actor.userId()) && p.getConsumedAt() != null
                        && p.getScopeKind() == contract.getScopeKind() && Objects.equals(p.getScopeId(), contract.getScopeId())
                        && Objects.equals(p.getBillingCustomerId(), contract.getBillingCustomerId()))
                .orElseThrow(BillingPlanApprovalService::required);
        Instant previewExpiry = preview.getExpiresAt();
        Instant now = clock.instant();
        if (previewExpiry == null || !previewExpiry.isAfter(now)
                || details.initialAmount() <= 0 || !"JPY".equals(details.currency())) throw required();
        Instant approvalExpiry = approvals.requireConsumedExpiry(attempt.getApprovalId(), binding(actor, contract, details));
        if (!approvalExpiry.isAfter(clock.instant())) throw required();
        return new ConsumedManualInvoiceApproval(attempt.getApprovalId(), details, detailsSeal(details),
                approvalExpiry.isBefore(previewExpiry) ? approvalExpiry : previewExpiry);
    }

    String detailsSeal(Details details) {
        return vault.hash(json(details));
    }

    private Details readApprovedDetails(BillingPlanApprovalAttemptEntity attempt) {
        if (attempt.getApprovedDetailsJson() == null || attempt.getApprovedDetailsJson().isBlank()) throw required();
        requireSafeSnapshot(attempt.getApprovedDetailsJson());
        final Details details;
        try { details = mapper.readValue(attempt.getApprovedDetailsJson(), Details.class); }
        catch (JsonProcessingException | IllegalArgumentException e) { throw required(); }
        if (details == null || !Objects.equals(details.contractId(), attempt.getContractId())
                || !Objects.equals(details.previewId(), attempt.getPreviewId())
                || !Objects.equals(details.customerId(), attempt.getBillingCustomerId())
                || !Objects.equals(details.stripeCustomer(), attempt.getStripeCustomerRef())
                || !Objects.equals(details.paymentMethod(), attempt.getPaymentMethodRef())
                || details.lines() == null || details.nextInvoice() == null || details.nextInvoice().lines() == null
                || details.stripePrice() == null || details.stripePrice().isBlank()
                || details.subscription() == null || details.subscription().isBlank()
                || details.currency() == null || details.currency().isBlank()) throw required();
        return details;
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
        customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(attempt.getBillingCustomerId(),
                contract.getScopeKind(), contract.getScopeId(), "ACTIVE")
                .filter(c -> Objects.equals(c.getPspCustomerRef(), attempt.getStripeCustomerRef()))
                .orElseThrow(BillingPlanApprovalService::required);
        return attempt;
    }

    @org.springframework.transaction.annotation.Transactional
    public void pinPaymentIntent(UUID changeId, String intentRef) {
        if (attempts.pinPaymentIntent(changeId, intentRef) != 1) throw required();
    }

    /** 任意明細文言を含むため、秘密・URL・カード番号らしい文字列は保存せず停止する。 */
    private void requireSafeSnapshot(String value) {
        try { validateSnapshotNode(mapper.readTree(value)); }
        catch (JsonProcessingException | IllegalArgumentException e) { throw required(); }
    }
    private void validateSnapshotNode(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null) throw required();
        if (node.isTextual()) {
            String value = node.textValue();
            String lower = value.toLowerCase(Locale.ROOT);
            if (value.contains("://") || lower.contains("www.") || lower.contains("client_secret")
                    || lower.contains("_secret_") || lower.contains("sk_live_") || lower.contains("sk_test_")
                    || value.matches("(?s).*(?<![0-9])(?:[0-9][ -]?){13,19}(?![0-9]).*")) throw required();
        } else if (node.isContainerNode()) {
            node.elements().forEachRemaining(this::validateSnapshotNode);
        }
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
