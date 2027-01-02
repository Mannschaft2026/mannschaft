package com.mannschaft.app.billing.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeInvoice;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeSchedule;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.stripe.exception.ApiConnectionException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.env.Environment;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** 実サービスと購入状態を使用し、Stripe/保存境界だけを制御する。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CampaignPurchaseConfirmationTest {
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");

    @Mock private CampaignPurchaseRepository purchases;
    @Mock private BillingQuoteRepository quotes;
    @Mock private BillingQuoteCalculator quoteCalculator;
    @Mock private BillingCheckoutAccessGuard scopesGuard;
    @Mock private WithdrawalStateQueryService withdrawalState;
    @Mock private CampaignStripeInvoice invoices;
    @Mock private CampaignStripeSchedule stripe;
    @Mock private SecretTokenVault tokens;
    @Mock private PaymentApprovalService approvals;
    @Mock private FeatureFlagService flags;
    @Mock private TransactionTemplate tx;
    @Mock private Environment environment;
    @Spy private ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    @Spy private Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    @InjectMocks private CampaignCheckoutService service;

    private CampaignPurchaseEntity purchase;
    private CampaignCheckoutService.Snapshot snapshot;
    private UUID approval;
    private PaymentApprovalActor actor;

    @BeforeEach
    void setup() throws Exception {
        when(tx.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
        when(tokens.hash(anyString())).thenAnswer(invocation -> "h:" + invocation.getArgument(0));
        when(withdrawalState.lockAndIsActive(42L)).thenReturn(true);
        when(flags.isEnabled(anyString())).thenReturn(true);
        when(environment.getProperty("mannschaft.billing.campaign.checkout-enabled", Boolean.class, false))
                .thenReturn(true);
        when(stripe.retrieveSetup("cs_1")).thenReturn(new CampaignStripeSchedule.SetupFacts(
                "cs_1", "cus_1", "complete", "seti_1", false, null));
        when(stripe.retrieveSetupIntent("seti_1", "cus_1"))
                .thenReturn(new CampaignStripeSchedule.SetupIntentFacts(
                        "seti_1", "cus_1", "succeeded", "pm_1", false));

        UUID id = UUID.randomUUID();
        approval = UUID.randomUUID();
        actor = new PaymentApprovalActor(42L, "session-one");
        var terms = new CampaignStripeInvoice.Terms("prod_1", "price_1", "txr_1", null, true);
        var amounts = new CampaignStripeInvoice.Amounts(777, 0, 70, 707, 777, "jpy");
        snapshot = new CampaignCheckoutService.Snapshot(terms, amounts, amounts, amounts, amounts,
                "cus_1", "税", 1000, false, NOW.plusSeconds(3600), NOW.plusSeconds(7200), null);
        purchase = CampaignPurchaseEntity.builder()
                .id(id).campaignId(UUID.randomUUID()).revisionId(UUID.randomUUID()).quoteId(UUID.randomUUID())
                .actorId(42L).scopeKind("USER").scopeId(42L).productKind("PLAN").productKey("FULL")
                .status("RESERVED").quoteSnapshot(mapper.writeValueAsString(snapshot))
                .currency("JPY").expectedAmount(777).payBefore(NOW.plusSeconds(1800))
                .operationKey("operation-1").stripeSessionId("cs_1").stripeInvoiceId("in_1")
                .createdAt(NOW).updatedAt(NOW).version(0L).build();
        when(purchases.findByIdForUpdate(id)).thenReturn(Optional.of(purchase));
        when(purchases.findById(id)).thenReturn(Optional.of(purchase));

        var money = new BillingMoney("JPY", 777, 707, 70, "税", 1000);
        var quote = new BillingQuoteSnapshot(purchase.getQuoteId(), 42L, EntitlementScopeKind.USER, 42L,
                UUID.randomUUID(), BillingProductKind.PLAN, "FULL", UUID.randomUUID(), "price_1", null,
                money, money, "{}", NOW, NOW.plusSeconds(3600), NOW, null, "hash", NOW.plusSeconds(1800), null, 0);
        when(quotes.findById(purchase.getQuoteId())).thenReturn(Optional.of(quote));
        when(quoteCalculator.calculate(eq(42L), any(), any())).thenReturn(quote);
    }

    @Test
    void 承認なしの確認画面はfinalizeしない() throws Exception {
        var facts = new CampaignStripeInvoice.Facts("in_1", "cus_1", "draft", "operation-1", "prod_1", "price_1", "txr_1", true,
                snapshot.first(), 777, 0, 0, 0L, null, null, null, null, false, null, null, null, 0, false);
        when(invoices.retrieve("in_1")).thenReturn(facts);
        CampaignCheckoutService.Result result = service.status(42L, purchase.getId());
        assertThat(result.state()).isEqualTo("CONSENT_REQUIRED");
        verify(invoices, never()).finalizeInvoice(anyString(), anyString(), anyString());
        verifyNoInteractions(approvals);
    }

    @Test
    void 同じ承認の再送は消費一回で別sessionとカードを拒否する() throws Exception {
        var draft = new CampaignStripeInvoice.Facts("in_1", "cus_1", "draft", "operation-1", "prod_1", "price_1", "txr_1", true,
                snapshot.first(), 777, 0, 0, 0L, null, null, null, null, false, null, null, null, 0, false);
        var open = new CampaignStripeInvoice.Facts("in_1", "cus_1", "open", "operation-1", "prod_1", "price_1", "txr_1", true,
                snapshot.first(), 777, 0, 0, 0L, null, "pm_1", "requires_action", "https://invoice.example", false, null, null, null, 0, false);
        var finalized = new AtomicBoolean(false);
        when(invoices.retrieve("in_1")).thenAnswer(i -> finalized.get() ? open : draft);
        when(invoices.finalizeInvoice("in_1", "pm_1", "operation-1")).thenAnswer(i -> {
            finalized.set(true);
            return open;
        });
        assertThat(service.confirmationBinding(actor, purchase.getId())).isInstanceOf(PaymentApprovalStore.Binding.class);
        assertThat(service.confirm(actor, purchase.getId(), approval).state()).isEqualTo("PAYMENT_REQUIRED");
        assertThat(purchase.getStatus()).isEqualTo("CONFIRMED");
        assertThat(service.confirm(actor, purchase.getId(), approval).state()).isEqualTo("PAYMENT_REQUIRED");
        verify(approvals, times(1)).consume(eq(approval), any());
        verify(invoices, times(1)).finalizeInvoice("in_1", "pm_1", "operation-1");
        assertThatThrownBy(() -> service.confirm(new PaymentApprovalActor(42L, "session-other"), purchase.getId(), approval))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                assertThat(ex.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        when(stripe.retrieveSetupIntent("seti_1", "cus_1"))
                .thenReturn(new CampaignStripeSchedule.SetupIntentFacts(
                        "seti_1", "cus_1", "succeeded", "pm_other", false));
        assertThatThrownBy(() -> service.confirm(actor, purchase.getId(), approval))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                assertThat(ex.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verify(approvals, times(1)).consume(eq(approval), any());
        verify(invoices, times(1)).finalizeInvoice(anyString(), anyString(), anyString());
    }

    @Test
    void finalize応答喪失後は同じ承認とinvoiceを照合して再送しない() throws Exception {
        var draft = new CampaignStripeInvoice.Facts("in_1", "cus_1", "draft", "operation-1", "prod_1", "price_1", "txr_1", true,
                snapshot.first(), 777, 0, 0, 0L, null, null, null, null, false, null, null, null, 0, false);
        var open = new CampaignStripeInvoice.Facts("in_1", "cus_1", "open", "operation-1", "prod_1", "price_1", "txr_1", true,
                snapshot.first(), 777, 0, 0, 0L, null, "pm_1", "requires_action", "https://invoice.example", false, null, null, null, 0, false);
        var finalized = new AtomicBoolean(false);
        when(invoices.retrieve("in_1")).thenAnswer(i -> finalized.get() ? open : draft);
        when(invoices.finalizeInvoice("in_1", "pm_1", "operation-1")).thenAnswer(i -> {
            finalized.set(true);
            throw new ApiConnectionException("simulated response loss");
        });
        assertThatThrownBy(() -> service.confirm(actor, purchase.getId(), approval))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(EntitlementErrorCode.STRIPE_UNAVAILABLE));
        assertThat(purchase.getStatus()).isEqualTo("CONFIRMED");
        assertThat(service.confirm(actor, purchase.getId(), approval).state()).isEqualTo("PAYMENT_REQUIRED");
        verify(approvals, times(1)).consume(eq(approval), any());
        verify(invoices, times(1)).finalizeInvoice("in_1", "pm_1", "operation-1");
    }

    @Test
    void 承認不一致は請求確定しない() throws Exception {
        var draft = new CampaignStripeInvoice.Facts("in_1", "cus_1", "draft", "operation-1", "prod_1", "price_1", "txr_1", true,
                snapshot.first(), 777, 0, 0, 0L, null, null, null, null, false, null, null, null, 0, false);
        when(invoices.retrieve("in_1")).thenReturn(draft);
        doThrow(new BusinessException(PaymentApprovalErrorCode.REQUIRED)).when(approvals).consume(eq(approval), any());
        assertThatThrownBy(() -> service.confirm(actor, purchase.getId(), approval))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                assertThat(ex.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verify(invoices, never()).finalizeInvoice(anyString(), anyString(), anyString());
        assertThat(purchase.getStatus()).isEqualTo("RESERVED");
    }

    @Test
    void 初回ゼロ円は金額なし操作でなく明示ゼロ円束縛() throws Exception {
        var zero = new CampaignStripeInvoice.Amounts(0, 0, 0, 0, 0, "jpy");
        var z = new CampaignCheckoutService.Snapshot(snapshot.terms(), zero, snapshot.next(), zero,
                snapshot.nextRegular(), snapshot.customer(), snapshot.taxName(), snapshot.taxBps(), false,
                snapshot.renewal(), snapshot.normalRenewal(), null);
        var zeroPurchase = purchase.toBuilder().quoteSnapshot(mapper.writeValueAsString(z)).expectedAmount(0).build();
        when(purchases.findById(purchase.getId())).thenReturn(Optional.of(zeroPurchase));
        var draft = new CampaignStripeInvoice.Facts("in_1", "cus_1", "draft", "operation-1", "prod_1", "price_1", "txr_1", true,
                zero, 0, 0, 0, 0L, null, null, null, null, false, null, null, null, 0, false);
        when(invoices.retrieve("in_1")).thenReturn(draft);
        assertThat(service.confirmationBinding(actor, purchase.getId())).isInstanceOf(PaymentApprovalStore.ZeroAmountBinding.class);
    }
}
