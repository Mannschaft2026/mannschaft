package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.ScopeMemberCountService;
import com.mannschaft.app.billing.api.dto.BillingQuoteResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** 保存済み見積・現在の認可・価格・Customer を本人確認へ束縛する。 */
@Service
@RequiredArgsConstructor
public class BillingCheckoutApprovalService {
    @org.springframework.beans.factory.annotation.Value("${mannschaft.billing.approved-checkout-test-enabled:false}")
    private boolean approvedCheckoutTestEnabled;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.mannschaft.app.payment.stripe.StripeEnvironmentIdentifier stripeEnvironment;

    boolean approvedCheckoutTestEnabled() {
        return approvedCheckoutTestEnabled && stripeEnvironment != null && "test".equals(stripeEnvironment.environmentId());
    }

    Prepared prepareForCurrentGate(long userId, String session, UUID quoteId) {
        return approvedCheckoutTestEnabled() ? prepareForApprovedCheckout(userId, session, quoteId) : prepare(userId, session, quoteId);
    }

    Resolved resolveForCurrentGate(long userId, String session, UUID quoteId) {
        return resolve(userId, session, quoteId, approvedCheckoutTestEnabled());
    }

    private final BillingQuoteRepository quotes;
    private final BillingCheckoutAccessGuard guard;
    private final BillingCheckoutCustomerRepository customers;
    private final BillingCheckoutPriceRepository prices;
    private final BillingPriceBandVersionRepository bands;
    private final ScopeMemberCountService memberCount;
    private final PaymentApprovalService approvals;
    private final BillingQuoteJpaRepository quoteRows;
    private final BillingApprovedCheckoutStripeGateway stripeGateway;
    private final BillingCheckoutTaxRateBindingService taxBinding;
    private final ObjectMapper mapper;
    @Qualifier("wallClock") private final Clock clock;

    /** Checkout 前に表示する金額はすべて保存済み見積が正本。 */
    @Schema(name = "BillingCheckoutApprovalPrepared")
    public record Prepared(UUID transactionId, UUID quoteId, EntitlementScopeKind scopeKind, long scopeId,
                           String productKind, String productKey, BillingQuoteResponse.Money initialTotal,
                           BillingQuoteResponse.Money nextMonthlyTotal, Instant periodStart, Instant periodEnd,
                           Instant prorationAt, UUID priceBandVersionId, Instant expiresAt, String interval) { }
    private record Content(UUID quoteId, String scopeKind, long scopeId, String productKind, String productKey,
                           UUID customerId, String stripeCustomer, UUID priceBandId, String stripePrice,
                           Integer memberCount, BillingMoney initial, BillingMoney monthly, String tax,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String stripeTaxRate,
                           Instant periodStart, Instant periodEnd, Instant prorationAt, Long contractVersion,
                           String requestHash, Instant expiresAt, long version) { }
    record Resolved(BillingQuoteSnapshot quote, BillingCheckoutCustomer customer,
                    PaymentApprovalStore.ApprovalBinding binding) { }

    public Prepared prepare(long userId, String session, UUID quoteId) {
        return prepare(resolve(userId, session, quoteId));
    }

    /** 耐久予約専用の承認内容を準備する。未接続の起票経路以外では使用しない。 */
    Prepared prepareForApprovedCheckout(long userId, String session, UUID quoteId) {
        Resolved preliminary = resolve(userId, session, quoteId, false);
        try {
            BillingMoney money = preliminary.quote().nextMonthlyTotal();
            if (money.taxRateBasisPoints() == null || money.taxRateBasisPoints() <= 0) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            String taxRate = stripeGateway.resolveUniqueTaxRate(money.taxName(), money.taxRateBasisPoints());
            taxBinding.bind(quoteId, userId, preliminary.quote().version(), taxRate);
        } catch (com.stripe.exception.StripeException e) {
            throw new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE, e);
        }
        return prepare(resolve(userId, session, quoteId, true));
    }

    private Prepared prepare(Resolved resolved) {
        BillingQuoteSnapshot q = resolved.quote();
        UUID transactionId = approvals.prepare(resolved.binding());
        return new Prepared(transactionId, q.quoteId(), q.scopeKind(), q.scopeId(), q.productKind().name(), q.productKey(),
                money(q.initialTotal()), money(q.nextMonthlyTotal()), q.periodStart(), q.periodEnd(), q.prorationAt(),
                q.priceBandVersionId(), q.expiresAt(), "MONTH");
    }

    void requireConfirmed(long userId, String session, UUID quoteId, UUID approvalId) {
        if (approvalId == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        approvals.requireVerified(approvalId, resolveForCurrentGate(userId, session, quoteId).binding());
    }

    Resolved resolve(long userId, String session, UUID quoteId) {
        return resolve(userId, session, quoteId, false);
    }

    private Resolved resolve(long userId, String session, UUID quoteId, boolean requireTaxRate) {
        BillingQuoteSnapshot quote = quotes.findById(quoteId).filter(found -> found.actorId() == userId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.QUOTE_EXPIRED));
        guard.check(userId, quote.scopeKind(), quote.scopeId());
        int currentMembers = memberCount.countActiveMembers(quote.scopeKind(), quote.scopeId());
        return resolveWithMemberCount(userId, session, quoteId, requireTaxRate,
                quote.scopeKind(), quote.scopeId(), currentMembers);
    }

    Resolved resolveWithMemberCount(long userId, String session, UUID quoteId, boolean requireTaxRate,
                                    EntitlementScopeKind expectedKind, long expectedScopeId, int currentMembers) {
        Instant now = clock.instant();
        BillingQuoteSnapshot q = quotes.findById(quoteId).filter(found -> found.actorId() == userId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.QUOTE_EXPIRED));
        if (q.scopeKind() != expectedKind || q.scopeId() != expectedScopeId) {
            throw new BusinessException(EntitlementErrorCode.QUOTE_EXPIRED);
        }
        guard.check(userId, q.scopeKind(), q.scopeId());
        String stripeTaxRate = null;
        if (requireTaxRate) {
            var row = quoteRows.findByIdAndDeletedAtIsNull(quoteId)
                    .orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
            if (!java.util.Objects.equals(row.getActorId(), userId) || !java.util.Objects.equals(row.getVersion(), q.version())
                    || row.getStripeTaxRateRef() == null || row.getStripeTaxRateRef().isBlank()) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            stripeTaxRate = row.getStripeTaxRateRef();
        }
        var zone = UserZoneLocalDateTimeParser.SERVER_ZONE;
        LocalDate day = LocalDate.ofInstant(now, zone);
        Instant start = day.withDayOfMonth(1).atStartOfDay(zone).toInstant();
        Instant end = day.withDayOfMonth(1).plusMonths(1).atStartOfDay(zone).toInstant();
        if (q.consumedAt() != null || q.expiresAt() == null || !q.expiresAt().isAfter(now)
                || !start.equals(q.periodStart()) || !end.equals(q.periodEnd()) || q.prorationAt() == null
                || q.prorationAt().isAfter(now) || !LocalDate.ofInstant(q.prorationAt(), zone).equals(day)) {
            throw new BusinessException(EntitlementErrorCode.QUOTE_EXPIRED);
        }
        if (q.initialTotal() == null || q.nextMonthlyTotal() == null
                || !"JPY".equals(q.initialTotal().currency()) || !"JPY".equals(q.nextMonthlyTotal().currency())
                || q.initialTotal().amountIncludingTax() < 0 || q.nextMonthlyTotal().amountIncludingTax() <= 0) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var customer = customers.findScopeOwnedActive(q.scopeKind(), q.scopeId(), q.billingCustomerId())
                .filter(c -> "ACTIVE".equals(c.status()) && c.stripeCustomerRef() != null && !c.stripeCustomerRef().isBlank())
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.MIGRATION_REQUIRED));
        if (!prices.isExistingSellablePrice(q.priceBandVersionId(), q.stripePriceRef())) {
            throw new BusinessException(EntitlementErrorCode.PRICE_NOT_SELLABLE);
        }
        var band = bands.findByIdAndDeletedAtIsNull(q.priceBandVersionId())
                .filter(b -> b.getStatus() == BillingPriceVersionStatus.ACTIVE)
                .filter(b -> b.getScopeKind() == q.scopeKind() && b.getProductKind() == q.productKind())
                .filter(b -> q.productKey().equals(b.getProductKey()) && "JPY".equals(b.getCurrency()))
                .filter(b -> q.nextMonthlyTotal().amountIncludingTax() == b.getAmountIncludingTax())
                .filter(b -> q.nextMonthlyTotal().amountExcludingTax() == b.getAmountExcludingTax())
                .filter(b -> q.nextMonthlyTotal().taxAmount() == b.getTaxAmount())
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.PRICE_NOT_SELLABLE));
        if ((q.scopeKind() != EntitlementScopeKind.USER && (q.memberCount() == null || q.memberCount() != currentMembers))
                || currentMembers < band.getMinMembers()
                || (band.getMaxMembers() != null && currentMembers > band.getMaxMembers())) {
            throw new BusinessException(EntitlementErrorCode.QUOTE_EXPIRED);
        }
        int days = day.lengthOfMonth();
        int remaining = days - day.getDayOfMonth() + 1;
        BillingMoney monthly = q.nextMonthlyTotal();
        BillingMoney initial = q.initialTotal();
        long expectedGross = prorate(monthly.amountIncludingTax(), remaining, days);
        long expectedNet = prorate(monthly.amountExcludingTax(), remaining, days);
        if (initial.amountIncludingTax() != expectedGross || initial.amountExcludingTax() != expectedNet
                || initial.taxAmount() != expectedGross - expectedNet
                || !java.util.Objects.equals(initial.taxName(), monthly.taxName())
                || !java.util.Objects.equals(initial.taxRateBasisPoints(), monthly.taxRateBasisPoints())
                || !java.util.Objects.equals(monthly.taxName(), band.getTaxNameSnapshot())
                || !java.util.Objects.equals(monthly.taxRateBasisPoints(), band.getTaxRateBasisPoints())
                || !java.util.Objects.equals(q.taxSnapshot(), band.getTaxMasterSnapshot())) {
            throw new BusinessException(EntitlementErrorCode.QUOTE_EXPIRED);
        }
        try {
            String content = mapper.writeValueAsString(new Content(q.quoteId(), q.scopeKind().name(), q.scopeId(),
                    q.productKind().name(), q.productKey(), customer.id(), customer.stripeCustomerRef(),
                    q.priceBandVersionId(), band.getStripePriceRef(), q.memberCount(), q.initialTotal(),
                    q.nextMonthlyTotal(), q.taxSnapshot(), stripeTaxRate, q.periodStart(), q.periodEnd(), q.prorationAt(),
                    q.contractVersion(), q.requestHash(), q.expiresAt(), q.version()));
            String scope = q.scopeKind().name() + ":" + q.scopeId();
            PaymentApprovalStore.ApprovalBinding binding = q.initialTotal().amountIncludingTax() == 0
                    ? new PaymentApprovalStore.ZeroAmountBinding(Long.toString(userId), session, "BILLING_CHECKOUT",
                            scope, quoteId.toString(), "JPY", content, "STRIPE_CHECKOUT")
                    : new PaymentApprovalStore.Binding(Long.toString(userId), session, "BILLING_CHECKOUT", scope,
                            quoteId.toString(), q.initialTotal().amountIncludingTax(), "JPY", content, "STRIPE_CHECKOUT");
            return new Resolved(q, customer, binding);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("課金承認内容を作成できません", e);
        }
    }

    private long prorate(long amount, int remaining, int days) {
        return java.math.BigDecimal.valueOf(amount).multiply(java.math.BigDecimal.valueOf(remaining))
                .divide(java.math.BigDecimal.valueOf(days), 0, java.math.RoundingMode.HALF_UP).longValueExact();
    }

    private BillingQuoteResponse.Money money(BillingMoney m) {
        return new BillingQuoteResponse.Money(m.currency(), m.amountIncludingTax(), m.amountExcludingTax(),
                m.taxAmount(), m.taxName(), m.taxRateBasisPoints());
    }
}
