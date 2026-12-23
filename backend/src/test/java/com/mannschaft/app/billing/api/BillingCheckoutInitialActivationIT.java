package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.EntitlementSourceKind;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceLineView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.*;

/** Stripe の外部証拠以外は実 MySQL・実 invoice 投影と権利発行を通す。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingCheckoutInitialActivationIT extends AbstractBillingPlanChangeApiIT {
    @Autowired BillingCheckoutAttemptRepository attempts;
    @Autowired BillingCheckoutAttemptTransactionService attemptTransactions;
    @Autowired BillingCheckoutActivationService activation;
    @Autowired BillingInvoiceProjectionService projection;
    @Autowired BillingInvoiceJpaRepository invoices;
    UUID attemptId, quoteId, approvalId;
    Instant next;
    String customerRef;

    @BeforeEach void setup() {
        userId = insertUser("approved-initial"); customerId = insertCustomer(userId);
        fromBandId = insertBand(FROM_PLAN_KEY, FROM_AMOUNT, BillingPriceVersionStatus.ACTIVE, FROM_STRIPE_PRICE_REF, 1, null);
        customerRef = "cus_pr6b1_" + userId;
        next = java.time.LocalDate.now(clock.withZone(ZoneId.of("Asia/Tokyo"))).withDayOfMonth(1).plusMonths(1)
                .atStartOfDay(ZoneId.of("Asia/Tokyo")).toInstant();
        quoteId = UUID.randomUUID(); approvalId = UUID.randomUUID();
        transactionTemplate.executeWithoutResult(tx -> {
            var contract = BillingContractEntity.builder().scopeKind(EntitlementScopeKind.USER).scopeId(userId)
                    .contractKind(ContractKind.ADDON).featureKey(FEATURE_KEY).status(ContractStatus.PENDING)
                    .priceJpySnapshot(3300).memberCountSnapshot(1).priceBandVersionId(fromBandId).billingCustomerId(customerId)
                    .stripeCheckoutSessionRef("cs_initial_it_" + userId).contractedAt(LocalDateTime.now(clock))
                    .createdBy(userId).payerUserId(userId).version(0L).build();
            entityManager.persist(contract); entityManager.flush(); contractId = contract.getId();
            String snapshot = "{\"scopeKind\":\"USER\",\"scopeId\":" + userId + ",\"stripeTaxRate\":\"txr_fixed\","
                    + "\"monthly\":{\"taxName\":\"消費税\",\"taxRateBasisPoints\":1000}}";
            var attempt = BillingCheckoutAttemptEntity.builder().quoteId(quoteId).approvalId(approvalId).contractId(contractId)
                    .actorId(userId).sessionHash("a".repeat(64)).quoteSnapshot(snapshot).stripeCustomerRef(customerRef)
                    .stripePriceRef(FROM_STRIPE_PRICE_REF).initialAmount(852L).monthlyAmount(3300L).currency("JPY").nextStartAt(next)
                    .stripeSessionRef("cs_initial_it_" + userId).stripeInitialIntentRef("pi_initial_it_" + userId)
                    .stripeInitialInvoiceRef("in_initial_it_" + userId).stripePaymentMethodRef("pm_initial_it_" + userId)
                    .verifiedCheckoutEventRef("evt_initial_it_" + userId).stripeLivemode(false)
                    .status(BillingCheckoutAttemptStatus.SCHEDULE_CREATING).createdAt(clock.instant()).updatedAt(clock.instant()).build();
            entityManager.persist(attempt); entityManager.flush(); attemptId = attempt.getId();
        });
    }
    @AfterEach void cleanup() {
        transactionTemplate.executeWithoutResult(tx -> {
            entityManager.createNativeQuery("DELETE FROM billing_invoice_lines WHERE invoice_id IN (SELECT id FROM billing_invoices WHERE scope_id = :id)").setParameter("id", userId).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM billing_invoices WHERE scope_id = :id").setParameter("id", userId).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM billing_checkout_approval_attempts WHERE actor_id = :id").setParameter("id", userId).executeUpdate();
        });
        cleanupScope();
    }
    @Test void invoice先着でもSchedule確定まで権利は発行されない() {
        projectInvoice(); assertPending(); attachSchedule(); assertActiveOnce();
    }
    @Test void Schedule先着でも正の初回invoiceまで権利は発行されない() {
        attachSchedule(); assertPending(); projectInvoice(); assertActiveOnce();
    }
    private void projectInvoice() {
        var line = new InvoiceLineView("il_initial_it_" + userId, "初回", BigDecimal.ONE, 852, 0, 77,
                true, false, 1000, "消費税", null, null, null);
        var invoice = new InvoiceView("in_initial_it_" + userId, customerRef, null, "paid", "manual", "jpy",
                852, 0, 77, 852, null, null, "請求先", null, null, List.of(line), true);
        transactionTemplate.executeWithoutResult(tx -> {
            var attempt = attempts.findByIdForUpdate(attemptId).orElseThrow();
            projection.project(invoice, new BillingInvoiceOwner(customerId, contractId, EntitlementScopeKind.USER, userId, null),
                    "invoice.paid", clock.instant().getEpochSecond());
            activation.activateIfReady(attempt);
        });
    }
    private void attachSchedule() {
        var metadata = Map.ofEntries(Map.entry("billingCheckoutAttemptId", attemptId.toString()), Map.entry("billingContractId", contractId.toString()),
                Map.entry("billingQuoteId", quoteId.toString()), Map.entry("billingApprovalId", approvalId.toString()),
                Map.entry("scopeKind", "USER"), Map.entry("scopeId", userId.toString()), Map.entry("initialAmount", "852"),
                Map.entry("monthlyAmount", "3300"), Map.entry("nextStart", Long.toString(next.getEpochSecond())),
                Map.entry("stripePrice", FROM_STRIPE_PRICE_REF), Map.entry("stripeTaxRate", "txr_fixed"),
                Map.entry("taxBasisPoints", "1000"), Map.entry("taxName", "消費税"));
        attemptTransactions.acceptVerifiedSchedule(attemptId, new BillingCheckoutAttemptTransactionService.VerifiedScheduleEvidence(
                "sched_initial_it_" + userId, "not_started", customerRef, "pm_initial_it_" + userId, FROM_STRIPE_PRICE_REF,
                true, "jpy", 3300L, "month", next, "txr_fixed", false, null, metadata));
    }
    private void assertPending() {
        assertThat(billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow().getStatus()).isEqualTo(ContractStatus.PENDING);
        assertThat(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.ADDON, contractId)).isEmpty();
    }
    private void assertActiveOnce() {
        assertThat(billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow().getStatus()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(invoices.findByPspInvoiceRef("in_initial_it_" + userId)).get().extracting(BillingInvoiceEntity::getTotalAmount).isEqualTo(852L);
        assertThat(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.ADDON, contractId)).hasSize(1);
        transactionTemplate.executeWithoutResult(tx -> activation.activateIfReady(attempts.findByIdForUpdate(attemptId).orElseThrow()));
        assertThat(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.ADDON, contractId)).hasSize(1);
    }
}
