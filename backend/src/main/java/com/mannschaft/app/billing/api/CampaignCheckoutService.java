package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.billing.BillingContractOperationRepository;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingOperationActorKind;
import com.mannschaft.app.billing.BillingOperationKind;
import com.mannschaft.app.billing.BillingOperationStatus;
import com.mannschaft.app.billing.BillingContractService;
import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingTaxBehavior;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.BillingQuoteResponse;
import com.mannschaft.app.billing.api.dto.CreateBillingQuoteRequest;
import com.mannschaft.app.billing.campaign.DiscountCampaignRules;
import com.mannschaft.app.billing.campaign.DiscountCampaignPurchaseReadiness;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignCodeRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignProductRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRevisionEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRevisionRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignScopeRepository;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeInvoice;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeInvoice.Amounts;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeInvoice.Facts;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeInvoice.Terms;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeSchedule;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.stripe.exception.StripeException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 割引の見積と購入を、基準価格および同じ外部操作へ関連付ける。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class CampaignCheckoutService implements DiscountCampaignPurchaseReadiness {
    private static final ZoneId JST = UserZoneLocalDateTimeParser.SERVER_ZONE;
    private static final List<String> COUNTED = List.of("RESERVED", "CONFIRMED", "APPLIED", "REVIEW");
    private final CampaignPurchaseRepository purchases;
    private final DiscountCampaignRepository campaigns;
    private final DiscountCampaignRevisionRepository revisions;
    private final DiscountCampaignCodeRepository codes;
    private final DiscountCampaignProductRepository products;
    private final DiscountCampaignScopeRepository scopes;
    private final BillingQuoteRepository quotes;
    private final BillingQuoteCalculator quoteCalculator;
    private final BillingCheckoutAccessGuard scopesGuard;
    private final WithdrawalStateQueryService withdrawalState;
    private final BillingCheckoutCustomerRepository customers;
    private final BillingCustomerJpaRepository billingCustomers;
    private final BillingCheckoutPriceRepository sellable;
    private final BillingPriceBandVersionRepository bands;
    private final BillingCheckoutContractRepository pendingContracts;
    private final BillingContractRepository contracts;
    private final BillingContractOperationRepository operations;
    private final BillingContractService contractService;
    private final CampaignStripeInvoice invoices;
    private final CampaignStripeSchedule stripe;
    private final SecretTokenVault tokens;
    private final PaymentApprovalService approvals;
    private final FeatureFlagService flags;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Environment environment;
    private final Clock clock;
    private final java.util.concurrent.atomic.AtomicInteger expiryPage = new java.util.concurrent.atomic.AtomicInteger();

    record Snapshot(Terms terms, Amounts first, Amounts next, Amounts initialRegular, Amounts nextRegular,
                    String customer, String taxName, int taxBps, boolean live, Instant renewal, Instant normalRenewal,
                    Confirmation confirmation) {
        Snapshot withConfirmation(Confirmation value) {
            return new Snapshot(terms, first, next, initialRegular, nextRegular, customer, taxName, taxBps,
                    live, renewal, normalRenewal, value);
        }
    }

    record Confirmation(UUID approvalId, String bindingHash, String paymentMethodHash) { }

    public record Result(UUID id, String state, BillingQuoteResponse.Money initialTotal,
                         BillingQuoteResponse.Money nextMonthlyTotal, Instant expiresAt, String checkoutUrl,
                         BillingQuoteResponse.CampaignDiscount campaignDiscount) { }

    BillingQuoteResponse quote(BillingQuoteSnapshot quote, String code) {
        requireEnabled();
        if (code.length() > 128) throw ineligible();
        var codeRow = codes.findByCodeHash(tokens.hash(code)).orElseThrow(this::ineligible);
        var revision = revisions.findById(codeRow.getRevisionId()).orElseThrow(this::ineligible);
        requireEligibility(quote, revision, clock.instant());
        var band = bands.findByIdAndDeletedAtIsNull(quote.priceBandVersionId()).orElseThrow(this::ineligible);
        Terms terms = terms(band, revision);
        boolean inclusive = terms.inclusive();
        int bps = band.getTaxRateBasisPoints();
        var customer = customer(quote);
        String operation = UUID.randomUUID().toString();
        long base = inclusive ? quote.initialTotal().amountIncludingTax() : quote.initialTotal().amountExcludingTax();
        Facts first = invoices.draft(customer.stripeCustomerRef(), terms, base, operation);
        try {
            verify(first, terms, customer.stripeCustomerRef(), operation);
            ensureMinimum(first.amounts().total());
            if (!"draft".equals(first.state()) || first.amounts().base() != base) throw unavailable();
            boolean repeating = "MONTHS".equals(revision.getDuration());
            Instant normal = normalRenewal(quote.prorationAt(), quote.periodEnd(),
                    repeating ? revision.getMonths() : 0);
            Terms regular = new Terms(terms.product(), terms.price(), terms.taxRate(), null, terms.inclusive());
            long monthlyBase = inclusive ? quote.nextMonthlyTotal().amountIncludingTax()
                    : quote.nextMonthlyTotal().amountExcludingTax();
            String customerRef = customer.stripeCustomerRef();
            Amounts firstRegular = preview(base, regular, customerRef, operation + ":initial-regular");
            Amounts nextRegular = preview(monthlyBase, regular, customerRef, operation + ":renewal-regular");
            Amounts next = normal.isAfter(quote.periodEnd())
                    ? preview(monthlyBase, terms, customerRef, operation + ":renewal-discount") : nextRegular;
            ensureMinimum(next.total());
            var snap = new Snapshot(terms, first.amounts(), next, firstRegular, nextRegular, customerRef,
                    band.getTaxNameSnapshot(), bps, first.liveMode(), quote.periodEnd(), normal, null);
            BillingQuoteSnapshot saved = tx.execute(status -> {
                var savedQuote = quotes.save(quote);
                Instant now = clock.instant();
                purchases.save(CampaignPurchaseEntity.builder()
                        .campaignId(revision.getCampaignId()).revisionId(revision.getId()).quoteId(savedQuote.quoteId())
                        .actorId(quote.actorId()).scopeKind(quote.scopeKind().name()).scopeId(quote.scopeId())
                        .organizationId(quote.scopeKind() == EntitlementScopeKind.ORG ? quote.scopeId() : null)
                        .productKind(quote.productKind().name()).productKey(quote.productKey()).status("QUOTED")
                        .quoteSnapshot(encode(snap)).currency("jpy").expectedAmount(first.amounts().total())
                        .payBefore(quote.expiresAt()).operationKey(operation).stripeInvoiceId(first.id())
                        .createdAt(now).updatedAt(now).build());
                return savedQuote;
            });
            return new BillingQuoteResponse(saved.quoteId(), quote.productKind(), quote.productKey(),
                    money(snap, snap.first()), money(snap, snap.next()), saved.expiresAt(), saved.periodStart(),
                    saved.periodEnd(), discount(snap));
        } catch (RuntimeException failure) {
            try {
                invoices.deleteDraft(first.id(), operation);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @Override
    public boolean canAcceptPurchases(UUID revisionId) {
        // 公開 API の機能フラグは Controller で確認し、この取引では購入経路の設定を検証する。
        if (!checkoutConfigured()) return false;
        var revision = revisions.findById(revisionId).orElse(null);
        if (revision == null || !clock.instant().isBefore(revision.getEndsAt())) return false;
        var targets = products.findByRevisionId(revisionId);
        var eligibleScopes = scopes.findByRevisionId(revisionId);
        if (targets.isEmpty() || eligibleScopes.isEmpty()) return false;
        Instant from = clock.instant().isAfter(revision.getStartsAt()) ? clock.instant() : revision.getStartsAt();
        for (var target : targets) {
            for (var scope : eligibleScopes) {
                var matching = bands.findCampaignBands(BillingProductKind.valueOf(target.getProductKind()),
                        target.getProductKey(), EntitlementScopeKind.valueOf(scope.getScopeKind()),
                        List.of(BillingPriceVersionStatus.ACTIVE, BillingPriceVersionStatus.SCHEDULED),
                        from, revision.getEndsAt());
                if (matching.isEmpty() || matching.stream().anyMatch(band -> !readyBand(band, revision))) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean readyBand(BillingPriceBandVersionEntity band, DiscountCampaignRevisionEntity revision) {
        try {
            Terms terms = terms(band, revision);
            if (!"MONTHS".equals(revision.getDuration()) || revision.getDiscountBps() == 10000) return true;
            long base = terms.inclusive() ? band.getAmountIncludingTax() : band.getAmountExcludingTax();
            // 切り捨て側の金額でもStripeの最低決済額に達する価格だけを公開可能にする。
            long net = Math.multiplyExact(base, 10000 - revision.getDiscountBps()) / 10000;
            long total = terms.inclusive() ? net : Math.addExact(net, Math.multiplyExact(net, band.getTaxRateBasisPoints()) / 10000);
            return total >= 50;
        } catch (BusinessException | ArithmeticException ex) {
            return false;
        }
    }

    private Terms terms(BillingPriceBandVersionEntity band, DiscountCampaignRevisionEntity revision) {
        boolean inclusive = band.getTaxBehavior() == BillingTaxBehavior.INCLUSIVE;
        int bps = band.getTaxRateBasisPoints();
        String behavior = inclusive ? "inclusive" : "exclusive";
        String rateId = environment.getProperty("mannschaft.billing.campaign.tax-rates." + behavior + "." + bps);
        if (rateId == null || rateId.isBlank() || band.getStripePriceRef() == null) throw unavailable();
        long monthlyAmount = inclusive ? band.getAmountIncludingTax() : band.getAmountExcludingTax();
        return invoices.resolve(band.getStripePriceRef(), monthlyAmount, rateId, inclusive, bps,
                revision.getDiscountBps(), revision.getId() + ":" + band.getId());
    }

    private Amounts preview(long base, Terms terms, String customer, String operation) {
        Facts preview = invoices.draft(customer, terms, base, operation);
        try {
            verify(preview, terms, customer, operation);
            if (!"draft".equals(preview.state()) || preview.amounts().base() != base) throw unavailable();
            return preview.amounts();
        } finally {
            invoices.deleteDraft(preview.id(), operation);
        }
    }

    Optional<BillingCheckoutApplicationService.CheckoutSessionResponse> start(long actor, UUID quoteId) {
        var row = purchases.findByQuoteId(quoteId);
        if (row.isEmpty()) return Optional.empty();
        requireEnabled();
        CampaignPurchaseEntity found = owned(actor, row.get().getId());
        if (!clock.instant().isBefore(found.getPayBefore())) throw ineligible();
        var quote = quotes.findById(quoteId).orElseThrow(this::ineligible);
        verifyFresh(quote);
        var p = tx.execute(status -> {
            if (!withdrawalState.lockAndIsActive(actor)) throw ineligible();
            var campaign = campaigns.findByIdForUpdate(found.getCampaignId()).orElseThrow(this::ineligible);
            var locked = purchases.findByIdForUpdate(found.getId()).orElseThrow(this::ineligible);
            if ("RESERVED".equals(locked.getStatus())) return locked;
            if (!"QUOTED".equals(locked.getStatus()) || !"PUBLISHED".equals(campaign.getStatus())
                    || !clock.instant().isBefore(locked.getPayBefore())) throw ineligible();
            var revision = revisions.findById(locked.getRevisionId()).orElseThrow(this::ineligible);
            requireEligibility(quote, revision, clock.instant());
            if (revision.getUsageLimit() != null
                    && purchases.countByCampaignIdAndStatusIn(campaign.getId(), COUNTED) >= revision.getUsageLimit()) {
                throw ineligible();
            }
            locked.reserve(pendingContracts.reservePendingContract(quote, actor), clock.instant());
            return locked;
        });
        Snapshot snap = decode(p);
        try {
            var setup = p.getStripeSessionId() == null ? stripe.createSetup(new CampaignStripeSchedule.Setup(
                    snap.customer(), returnUrl(p), returnUrl(p), setupExpiry(snap).getEpochSecond(),
                    Map.of("campaignOperation", p.getOperationKey())), external(p, "setup"))
                    : stripe.retrieveSetup(p.getStripeSessionId());
            if (!Objects.equals(snap.customer(), setup.customer()) || !Objects.equals(snap.live(), setup.live())) {
                throw unavailable();
            }
            if (p.getStripeSessionId() == null) tx.executeWithoutResult(status -> purchases.findByIdForUpdate(p.getId())
                    .orElseThrow(this::ineligible).attachSetup(setup.id(), clock.instant()));
            return Optional.of(new BillingCheckoutApplicationService.CheckoutSessionResponse(
                    setup.url(), p.getPayBefore(), p.getId()));
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    public boolean isCampaignQuote(UUID quoteId) {
        return purchases.findByQuoteId(quoteId).isPresent();
    }

    public Result status(long actor, UUID id) {
        return progress(owned(actor, id), null, null);
    }

    public Result confirm(PaymentApprovalActor actor, UUID id, UUID approvalId) {
        requireEnabled();
        if (approvalId == null) throw approvalRequired();
        return progress(owned(actor.userId(), id), actor, approvalId);
    }

    public PaymentApprovalStore.ApprovalBinding confirmationBinding(PaymentApprovalActor actor, UUID id) {
        requireEnabled();
        var purchase = owned(actor.userId(), id);
        if (!"RESERVED".equals(purchase.getStatus()) || purchase.getStripeSessionId() == null
                || purchase.getStripeInvoiceId() == null || !clock.instant().isBefore(purchase.getPayBefore())) {
            throw ineligible();
        }
        var snapshot = decode(purchase);
        verifyFresh(quotes.findById(purchase.getQuoteId()).orElseThrow(this::ineligible));
        try {
            var setup = stripe.retrieveSetup(purchase.getStripeSessionId());
            String method = confirmedMethod(snapshot, setup);
            var invoice = invoices.retrieve(purchase.getStripeInvoiceId());
            if (method == null || !"draft".equals(invoice.state()) || !matches(purchase, snapshot, invoice)) {
                throw ineligible();
            }
            return binding(actor, purchase, snapshot, method);
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    private PaymentApprovalStore.ApprovalBinding binding(PaymentApprovalActor actor, CampaignPurchaseEntity purchase,
                                                           Snapshot snapshot, String method) {
        String user = actor.userId().toString();
        String operation = "billing-campaign-purchase-confirm";
        String scope = purchase.getScopeKind() + ":" + purchase.getScopeId();
        String key = purchase.getId().toString();
        String currency = snapshot.first().currency();
        String contents = tokens.hash(serialize(List.of(purchase.getQuoteId(), purchase.getCampaignId(),
                purchase.getRevisionId(), purchase.getProductKind(), purchase.getProductKey(),
                purchase.getStripeSessionId(), purchase.getStripeInvoiceId(), purchase.getPayBefore(),
                snapshot.withConfirmation(null))));
        if (snapshot.first().total() == 0) {
            return new PaymentApprovalStore.ZeroAmountBinding(user, actor.sessionHash(), operation, scope, key,
                    currency, contents, method);
        }
        return new PaymentApprovalStore.Binding(user, actor.sessionHash(), operation, scope, key,
                snapshot.first().total(), currency, contents, method);
    }

    private Result progress(CampaignPurchaseEntity p, PaymentApprovalActor actor, UUID approvalId) {
        var snap = decode(p);
        if ("APPLIED".equals(p.getStatus()) || "REVIEW".equals(p.getStatus())) {
            return result(p, snap, p.getStatus(), null);
        }
        if (p.getStripeSessionId() == null || "RELEASED".equals(p.getStatus())) {
            return result(p, snap, "EXPIRED", null);
        }
        try {
            var setup = stripe.retrieveSetup(p.getStripeSessionId());
            if (!Objects.equals(snap.customer(), setup.customer()) || !Objects.equals(snap.live(), setup.live())) {
                return review(p, snap);
            }
            if (!"complete".equals(setup.status()) || setup.setupIntent() == null) {
                return clock.instant().isBefore(p.getPayBefore())
                        ? result(p, snap, "SETUP_REQUIRED", setup.url()) : result(p, snap, "EXPIRED", null);
            }
            String method = confirmedMethod(snap, setup);
            if (method == null) return result(p, snap, "PENDING", null);
            return processInvoice(p, snap, method, actor, approvalId);
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    private String confirmedMethod(Snapshot snap, CampaignStripeSchedule.SetupFacts setup) throws StripeException {
        if (!"complete".equals(setup.status()) || setup.setupIntent() == null
                || !snap.customer().equals(setup.customer()) || !Objects.equals(snap.live(), setup.live())) return null;
        var intent = stripe.retrieveSetupIntent(setup.setupIntent(), snap.customer());
        return "succeeded".equals(intent.status()) && Objects.equals(snap.live(), intent.live())
                ? intent.paymentMethod() : null;
    }

    /** 署名検証済みの通知から照合を始め、金額・顧客・状態はStripeから再取得する。 */
    public boolean observePaid(String invoiceId, String subscription, String customer, boolean live) {
        var found = purchases.findByStripeInvoiceId(invoiceId);
        if (found.isPresent()) {
            var p = found.get();
            var snap = decode(p);
            if (!snap.customer().equals(customer) || snap.live() != live) return false;
            if ("RELEASED".equals(p.getStatus())) {
                var invoice = invoices.retrieve(invoiceId);
                if ("paid".equals(invoice.state())) review(p, snap);
            }
            if ("CONFIRMED".equals(p.getStatus())) {
                try {
                    reconcilePaid(p, snap, invoices.retrieve(invoiceId));
                } catch (StripeException ex) {
                    throw unavailable();
                }
            }
            return true;
        }

        if (subscription == null || contracts.findByPspSubscriptionRefAndDeletedAtIsNull(subscription).isPresent()) {
            return false;
        }
        var owner = billingCustomers.findByPspCustomerRefAndDeletedAtIsNull(customer);
        if (owner.isEmpty() || !purchases.existsByScopeKindAndScopeIdAndStatus(
                owner.get().getScopeKind().name(), owner.get().getScopeId(), "APPLIED")) return false;
        String schedule = invoices.scheduleOf(subscription, customer, live);
        if (schedule == null) return false;
        var renewal = purchases.findByStripeScheduleId(schedule);
        if (renewal.isEmpty() || !"APPLIED".equals(renewal.get().getStatus())) return false;
        var p = renewal.get();
        var snap = decode(p);
        if (!snap.customer().equals(customer) || snap.live() != live
                || !p.getScopeKind().equals(owner.get().getScopeKind().name())
                || !p.getScopeId().equals(owner.get().getScopeId())) return false;
        Facts invoice = invoices.retrieve(invoiceId);
        Instant expectedEnd = snap.renewal().atZone(JST).plusMonths(1).toInstant();
        boolean valid = invoice.id().equals(invoiceId) && invoice.liveMode() == live
                && customer.equals(invoice.customer()) && subscription.equals(invoice.subscription())
                && snap.terms().price().equals(invoice.price()) && snap.terms().product().equals(invoice.product())
                && snap.terms().taxRate().equals(invoice.taxRate()) && snap.terms().inclusive() == invoice.inclusive()
                && "subscription_create".equals(invoice.billingReason()) && "paid".equals(invoice.state())
                && snap.next().equals(invoice.amounts()) && collected(invoice, snap.next().total())
                && (invoice.paid() == 0 || "succeeded".equals(invoice.paymentStatus()))
                && expectedEnd.equals(invoice.periodEnd());
        if (!valid) throw unavailable();
        if (invoice.paid() > 0) {
            try {
                String method = confirmedMethod(snap, stripe.retrieveSetup(p.getStripeSessionId()));
                if (method == null || !method.equals(invoice.paymentMethod())) throw unavailable();
            } catch (StripeException ex) {
                throw unavailable();
            }
        }
        tx.executeWithoutResult(status -> {
            var locked = purchases.findByIdForUpdate(p.getId()).orElseThrow(this::ineligible);
            boolean earnedAfterStop = verifiedSystemStop(locked);
            if (locked.getCancelStartedAt() != null && !earnedAfterStop) throw unavailable();
            contractService.bindCampaignRenewal(locked.getContractId(), customer, subscription, expectedEnd,
                    earnedAfterStop);
        });
        return true;
    }

    private boolean verifiedSystemStop(CampaignPurchaseEntity p) {
        return p.getCancelConfirmedAt() != null && p.getCancelOperationId() != null
                && operations.findById(p.getCancelOperationId()).filter(op ->
                        p.getContractId().equals(op.getContractId()) && op.getKind() == BillingOperationKind.CANCEL
                                && op.getActorKind() == BillingOperationActorKind.SYSTEM
                                && op.getStatus() == BillingOperationStatus.APPLIED).isPresent();
    }

    private void reconcilePaid(CampaignPurchaseEntity p, Snapshot snap, Facts invoice) throws StripeException {
        if (!"paid".equals(invoice.state()) || !matches(p, snap, invoice) || p.getStripeSessionId() == null) {
            review(p, snap);
            return;
        }
        String method = confirmedMethod(snap, stripe.retrieveSetup(p.getStripeSessionId()));
        if (method == null) throw unavailable();
        if (!approvedMethod(snap, method)) {
            review(p, snap);
            return;
        }
        settle(p, snap, invoice, method);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "新しい受付を停止してもStripeに発行済みの請求と予約を照合するため")
    @BatchEndpoint(name = "billing-campaign-purchase-recovery", description = "割引購入の期限後に請求を照合する")
    @Scheduled(cron = "${mannschaft.billing.campaign.reconcile-cron:0 * * * * *}")
    @SchedulerLock(name = "billing_campaign_purchase_recovery", lockAtMostFor = "PT10M")
    public void releaseExpiredPurchases() {
        int page = expiryPage.getAndIncrement();
        var overdue = purchases.findByStatusInAndPayBeforeLessThanEqualOrderByPayBeforeAscIdAsc(
                List.of("QUOTED", "RESERVED", "CONFIRMED"), clock.instant(), PageRequests.of(page, 50));
        if (overdue.size() < 50) expiryPage.set(0);
        for (var p : overdue) {
            try {
                releaseExpired(p);
            } catch (RuntimeException | StripeException ex) {
                log.warn("割引購入の期限後照合を再試行します: purchaseId={}", p.getId());
            }
        }
    }

    private void releaseExpired(CampaignPurchaseEntity p) throws StripeException {
        if (!invoices.deleteDraft(p.getStripeInvoiceId(), p.getOperationKey())) {
            var snap = decode(p);
            var invoice = invoices.retrieve(p.getStripeInvoiceId());
            if (!matches(p, snap, invoice)) {
                review(p, snap);
                return;
            }
            if ("open".equals(invoice.state()) && (invoice.paymentStatus() == null
                    || List.of("requires_payment_method", "requires_action", "canceled")
                            .contains(invoice.paymentStatus()))) {
                invoice = invoices.voidInvoice(invoice.id(), p.getOperationKey());
            }
            if ("paid".equals(invoice.state())) {
                reconcilePaid(p, snap, invoice);
                return;
            }
            if (!"void".equals(invoice.state())) return;
        }
        tx.executeWithoutResult(status -> {
            var locked = purchases.findByIdForUpdate(p.getId()).orElseThrow(this::ineligible);
            if (List.of("QUOTED", "RESERVED", "CONFIRMED").contains(locked.getStatus())) {
                if (locked.getContractId() != null) pendingContracts.abandonPendingContract(locked.getContractId());
                locked.transition("RELEASED", clock.instant());
            }
        });
    }

    private Result processInvoice(CampaignPurchaseEntity p, Snapshot snap, String method,
                                  PaymentApprovalActor actor, UUID approvalId) throws StripeException {
        Facts invoice = invoices.retrieve(p.getStripeInvoiceId());
        if (!matches(p, snap, invoice)) return review(p, snap);
        if ("RESERVED".equals(p.getStatus())) {
            if (!"draft".equals(invoice.state())) {
                var current = purchases.findById(p.getId()).orElseThrow(this::ineligible);
                if (!"RESERVED".equals(current.getStatus())) return progress(current, actor, approvalId);
                return review(p, snap);
            }
            if (!clock.instant().isBefore(p.getPayBefore())) return result(p, snap, "EXPIRED", null);
            if (actor == null) return result(p, snap, "CONSENT_REQUIRED", null);
            var quote = quotes.findById(p.getQuoteId()).orElseThrow(this::ineligible);
            verifyFresh(quote);
        }
        if (actor != null) {
            snap = authorizeConfirmation(p, snap, method, actor, approvalId);
            // Another request can complete the idempotent Stripe operation while this one waits for the lock.
            invoice = invoices.retrieve(p.getStripeInvoiceId());
            if (!matches(p, snap, invoice)) return review(p, snap);
        }
        if (!approvedMethod(snap, method)) return review(p, snap);
        if ("draft".equals(invoice.state())) {
            if (actor == null || !clock.instant().isBefore(p.getPayBefore())) return result(p, snap, "PENDING", null);
            invoice = invoices.finalizeInvoice(invoice.id(), method, p.getOperationKey());
            if (!matches(p, snap, invoice)) return review(p, snap);
        }
        if ("paid".equals(invoice.state())) {
            return settle(p, snap, invoice, method);
        }
        if ("open".equals(invoice.state()) && clock.instant().isBefore(p.getPayBefore())) {
            boolean canResume = actor != null || snap.confirmation() == null;
            return result(p, snap, canResume ? "PAYMENT_REQUIRED" : "PENDING",
                    canResume ? invoice.hostedUrl() : null);
        }
        return result(p, snap, "PENDING", null);
    }

    private Snapshot authorizeConfirmation(CampaignPurchaseEntity purchase, Snapshot snapshot, String method,
                                           PaymentApprovalActor actor, UUID approvalId) {
        var expected = binding(actor, purchase, snapshot, method);
        return tx.execute(status -> {
            if (!withdrawalState.lockAndIsActive(actor.userId())) throw ineligible();
            scopesGuard.check(actor.userId(), EntitlementScopeKind.valueOf(purchase.getScopeKind()), purchase.getScopeId());
            var locked = purchases.findByIdForUpdate(purchase.getId()).orElseThrow(this::ineligible);
            var current = decode(locked);
            var actual = binding(actor, locked, current, method);
            if (!expected.equals(actual)) throw approvalRequired();
            var confirmation = new Confirmation(approvalId, tokens.hash(serialize(actual)), tokens.hash(method));
            if ("CONFIRMED".equals(locked.getStatus())) {
                if (!confirmation.equals(current.confirmation())) throw approvalRequired();
                return current;
            }
            if (!"RESERVED".equals(locked.getStatus()) || !clock.instant().isBefore(locked.getPayBefore())) {
                throw ineligible();
            }
            approvals.consume(approvalId, actual);
            var confirmed = current.withConfirmation(confirmation);
            locked.confirm(serialize(confirmed), clock.instant());
            return confirmed;
        });
    }

    private boolean approvedMethod(Snapshot snapshot, String method) {
        return snapshot.confirmation() == null || snapshot.confirmation().paymentMethodHash().equals(tokens.hash(method));
    }

    private Result settle(CampaignPurchaseEntity p, Snapshot snap, Facts invoice, String method)
            throws StripeException {
        boolean payment = snap.first().total() == 0 ? invoice.paymentMethod() == null
                : method.equals(invoice.paymentMethod()) && "succeeded".equals(invoice.paymentStatus());
        if (!collected(invoice, snap.first().total()) || !payment || invoice.paidAt() == null || !invoice.paidAt().isBefore(p.getPayBefore())
                || !clock.instant().isBefore(snap.renewal())) return review(p, snap);
        if (!Boolean.TRUE.equals(tx.execute(status -> withdrawalState.lockAndIsActive(p.getActorId())))) {
            return review(p, snap);
        }
        try {
            scopesGuard.check(p.getActorId(), EntitlementScopeKind.valueOf(p.getScopeKind()), p.getScopeId());
        } catch (BusinessException ex) {
            if (ex.getErrorCode() != EntitlementErrorCode.SCOPE_FORBIDDEN) throw ex;
            return review(p, snap);
        }
        var terms = snap.terms();
        var schedule = stripe.createSchedule(new CampaignStripeSchedule.Schedule(snap.customer(), method,
                terms.price(), terms.taxRate(), snap.normalRenewal().isAfter(snap.renewal()) ? terms.coupon() : null,
                snap.renewal().getEpochSecond(),
                snap.normalRenewal().getEpochSecond(), Map.of("campaignOperation", p.getOperationKey())),
                external(p, "schedule"));
        if (!"not_started".equals(schedule.status()) || !Objects.equals(snap.live(), schedule.live())
                || !snap.customer().equals(schedule.customer())
                || !p.getOperationKey().equals(schedule.metadata().get("campaignOperation"))) return review(p, snap);
        tx.executeWithoutResult(status -> {
            var locked = purchases.findByIdForUpdate(p.getId()).orElseThrow(this::ineligible);
            if ("APPLIED".equals(locked.getStatus())) return;
            if (!"CONFIRMED".equals(locked.getStatus())) throw ineligible();
            contractService.activateCampaignInitial(locked.getContractId(), snap.customer(), snap.renewal());
            locked.apply(schedule.id(), clock.instant());
        });
        return result(p, snap, "APPLIED", null);
    }

    private boolean collected(Facts invoice, long expected) {
        return invoice.paid() == expected && invoice.amountReceived() == expected && !invoice.paidOutOfBand()
                && invoice.startingBalance() == 0 && Objects.equals(0L, invoice.endingBalance());
    }

    private Instant setupExpiry(Snapshot snap) {
        Instant boundary = snap.renewal().minusSeconds(60);
        Instant maximum = clock.instant().plus(23, ChronoUnit.HOURS).plus(59, ChronoUnit.MINUTES);
        return boundary.isBefore(maximum) ? boundary : maximum;
    }

    private String external(CampaignPurchaseEntity p, String step) {
        return "campaign:" + p.getOperationKey() + ":" + step;
    }

    private String returnUrl(CampaignPurchaseEntity p) {
        String origin = environment.getRequiredProperty("app.base-url").replaceFirst("/$", "");
        return origin + "/billing/campaign-purchase/" + p.getId();
    }

    private CampaignPurchaseEntity owned(long actor, UUID id) {
        var p = purchases.findById(id).filter(found -> found.getActorId() == actor).orElseThrow(this::ineligible);
        scopesGuard.check(actor, EntitlementScopeKind.valueOf(p.getScopeKind()), p.getScopeId());
        return p;
    }

    private void verifyFresh(BillingQuoteSnapshot quote) {
        if (!clock.instant().isBefore(quote.expiresAt())) throw ineligible();
        var request = new CreateBillingQuoteRequest(quote.scopeKind(), quote.scopeId(), quote.productKind().name(),
                quote.productKey(), null);
        var current = quoteCalculator.calculate(quote.actorId(), request, clock.instant());
        if (!Objects.equals(current.requestHash(), quote.requestHash())
                || !Objects.equals(current.billingCustomerId(), quote.billingCustomerId())
                || !Objects.equals(current.stripePriceRef(), quote.stripePriceRef())
                || !Objects.equals(current.periodEnd(), quote.periodEnd())
                || !Objects.equals(current.initialTotal(), quote.initialTotal())) throw ineligible();
    }

    private BillingCheckoutCustomer customer(BillingQuoteSnapshot q) {
        return customers.findScopeOwnedActive(q.scopeKind(), q.scopeId(), q.billingCustomerId())
                .orElseThrow(this::ineligible);
    }

    private void requireEligibility(BillingQuoteSnapshot q, DiscountCampaignRevisionEntity revision, Instant now) {
        boolean valid = campaigns.findById(revision.getCampaignId())
                .filter(c -> "PUBLISHED".equals(c.getStatus()) && revision.getId().equals(c.getCurrentRevisionId())).isPresent()
                && DiscountCampaignRules.accepts(revision.getStartsAt(), revision.getEndsAt(), now)
                && codes.findByRevisionId(revision.getId()).filter(code -> code.getStoppedAt() == null).isPresent()
                && scopes.findByRevisionId(revision.getId()).stream().anyMatch(s -> q.scopeKind().name().equals(s.getScopeKind()))
                && products.findByRevisionId(revision.getId()).stream().anyMatch(product ->
                    q.productKind().name().equals(product.getProductKind()) && q.productKey().equals(product.getProductKey()))
                && sellable.isExistingSellablePrice(q.priceBandVersionId(), q.stripePriceRef())
                && contracts.findByScopeKindAndScopeIdAndDeletedAtIsNullOrderByContractedAtDesc(q.scopeKind(), q.scopeId())
                    .stream().noneMatch(c -> (q.productKey().equals(c.getPlanKey()) || q.productKey().equals(c.getFeatureKey()))
                        && (c.getStatus() != ContractStatus.CANCELLED || c.getPspSubscriptionRef() != null
                            || purchases.findByContractId(c.getId()).filter(p -> "APPLIED".equals(p.getStatus())).isPresent()));
        if (!valid) throw ineligible();
    }

    static Instant normalRenewal(Instant prorationAt, Instant next, int months) {
        if (months == 0) return next;
        var cutoff = prorationAt.atZone(JST).toLocalDate().plusMonths(months);
        var firstNormal = cutoff.withDayOfMonth(1);
        if (!firstNormal.equals(cutoff)) firstNormal = firstNormal.plusMonths(1);
        Instant start = firstNormal.atStartOfDay(JST).toInstant();
        return start.isBefore(next) ? next : start;
    }

    private boolean matches(CampaignPurchaseEntity p, Snapshot snap, Facts invoice) {
        return Objects.equals(invoice.id(), p.getStripeInvoiceId()) && Objects.equals(invoice.liveMode(), snap.live())
                && Objects.equals(invoice.amounts(), snap.first())
                && correlates(invoice, snap.terms(), snap.customer(), p.getOperationKey())
                && (invoice.due() == snap.first().total() || "paid".equals(invoice.state()));
    }

    private void verify(Facts facts, Terms terms, String customer, String operation) {
        if (!correlates(facts, terms, customer, operation) || facts.due() != facts.amounts().total()) throw unavailable();
        if (terms.coupon() == null && facts.amounts().discount() != 0) throw unavailable();
    }

    static void ensureMinimum(long total) {
        if (total > 0 && total < 50) {
            throw new BusinessException(EntitlementErrorCode.CAMPAIGN_BELOW_MINIMUM);
        }
    }

    private boolean correlates(Facts f, Terms terms, String customer, String operation) {
        return customer.equals(f.customer()) && operation.equals(f.operation()) && terms.product().equals(f.product())
                && terms.taxRate().equals(f.taxRate()) && terms.inclusive() == f.inclusive()
                && "jpy".equals(f.amounts().currency()) && f.startingBalance() == 0
                && f.amounts().net() + f.amounts().tax() == f.amounts().total()
                && f.amounts().total() >= 0;
    }

    private Result review(CampaignPurchaseEntity p, Snapshot snapshot) {
        tx.executeWithoutResult(status -> {
            var locked = purchases.findByIdForUpdate(p.getId()).orElseThrow(this::ineligible);
            if (!"APPLIED".equals(locked.getStatus())) locked.transition("REVIEW", clock.instant());
        });
        return result(p, snapshot, "REVIEW", null);
    }

    private Result result(CampaignPurchaseEntity p, Snapshot s, String state, String url) {
        return new Result(p.getId(), state, money(s, s.first()), money(s, s.next()), p.getPayBefore(), url, discount(s));
    }

    private BillingQuoteResponse.CampaignDiscount discount(Snapshot snap) {
        return new BillingQuoteResponse.CampaignDiscount(snap.first().discount(), snap.next().discount(),
                money(snap, snap.initialRegular()), money(snap, snap.nextRegular()));
    }

    private BillingQuoteResponse.Money money(Snapshot s, Amounts m) {
        return new BillingQuoteResponse.Money(m.currency(), m.total(), m.net(), m.tax(), s.taxName(), s.taxBps());
    }

    private Snapshot decode(CampaignPurchaseEntity p) {
        try { return json.readValue(p.getQuoteSnapshot(), Snapshot.class); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("割引見積を照合できません", ex); }
    }

    private String encode(Snapshot snapshot) {
        return serialize(snapshot);
    }

    private String serialize(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("割引購入の確認情報を保存できません", ex); }
    }

    private BusinessException approvalRequired() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }

    private void requireEnabled() {
        if (!enabled()) throw ineligible();
    }

    private boolean enabled() {
        return checkoutConfigured()
                && flags.isEnabled("FEATURE_EXTENDED_SCOPE_ENABLED") && flags.isEnabled("FEATURE_PROMOTION_ENABLED");
    }

    private boolean checkoutConfigured() {
        return environment.getProperty("mannschaft.billing.campaign.checkout-enabled", Boolean.class, false);
    }

    private BusinessException ineligible() {
        return new BusinessException(EntitlementErrorCode.CAMPAIGN_INELIGIBLE);
    }

    private BusinessException unavailable() {
        return new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE);
    }
}
