package com.mannschaft.app.billing;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner.ContractSource;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService.ProjectionResult;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.billing.invoice.BillingWebhookEventGate;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.payment.WebhookIdempotencyService;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingSubscriptionWebhookEventInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * F20.1 実決済: {@link BillingSubscriptionWebhookService} 単体テスト（試練）。
 *
 * <p>対象 AC:</p>
 * <ul>
 *   <li>AC-33: {@code checkout.session.completed}（billingContractId あり）到達で activatePaidContract</li>
 *   <li>AC-34: 同一 event_id 再送は {@link WebhookIdempotencyService} でスキップ（handler 不実行）・失敗は FAILED＋再送出</li>
 *   <li>AC-37: {@code invoice.payment_failed} → markContractPastDue／{@code invoice.paid} → extendContractPeriod</li>
 *   <li>AC-38: billing に無い subscriptionId は {@code false}（membership へフォールバック）・
 *       billingContractId なしの checkout.session.* も {@code false}（F09.13/F08.2 既存処理へ）</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BillingSubscriptionWebhookService 単体テスト（billing所有判定＋冪等ゲート＋状態遷移委譲）")
class BillingSubscriptionWebhookServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-07-10T00:00:00Z"), ZoneOffset.UTC);
    private static final long PERIOD_END_EPOCH = Instant.parse("2026-08-10T00:00:00Z").getEpochSecond();
    private static final LocalDateTime PERIOD_END_LDT =
            LocalDateTime.ofInstant(Instant.ofEpochSecond(PERIOD_END_EPOCH), ZoneOffset.UTC);

    @Mock private StripePaymentProvider stripePaymentProvider;
    @Mock private WebhookIdempotencyService idempotencyService;
    @Mock private BillingContractService billingContractService;
    @Mock private BillingContractRepository billingContractRepository;
    /**
     * F20.1 PR5: invoice 投影。本テストの payload はダミー文字列（"p"）なので
     * {@code readInvoice} は空を返し、投影は行われない。ここで測るのは所有判定と契約遷移の委譲である。
     */
    @Mock private BillingInvoiceProjectionService invoiceProjectionService;
    @Mock private BillingPayerHandoverService payerHandoverService;
    /** PR6a AC-83: customer.subscription.updated の受け口（本テストは deleted/invoice 系のみを測る）。 */
    @Mock private BillingContractOperationRecoveryService operationRecoveryService;
    /**
     * PR6b-1 第7隊: upgrade 確定（E8）。本テストの invoice は upgrade の change を持たないため、
     * 未スタブ（{@code resolveByInvoice} は空 Optional）のまま従来の契約遷移経路を測る。
     */
    @Mock private BillingPlanChangeConfirmationService planChangeConfirmationService;
    @Mock private BillingContractPriceReconcileRequestRecorder priceReconcileRequests;

    private BillingSubscriptionWebhookService service;

    @BeforeEach
    void setUp() {
        // ゲートは本物を使う（冪等ゲートの呼ばれ方まで含めて契約を測るため）。
        StripeBillingPayloadParser parser = new StripeBillingPayloadParser(new ObjectMapper());
        BillingWebhookEventGate gate = new BillingWebhookEventGate(idempotencyService, parser);
        service = new BillingSubscriptionWebhookService(
                stripePaymentProvider, idempotencyService, billingContractService,
                billingContractRepository, invoiceProjectionService, gate, parser,
                payerHandoverService, operationRecoveryService, planChangeConfirmationService, FIXED_CLOCK,
                org.mockito.Mockito.mock(org.springframework.context.ApplicationEventPublisher.class),
                org.mockito.Mockito.mock(com.mannschaft.app.billing.api.BillingCustomerJpaRepository.class),
                priceReconcileRequests, org.mockito.Mockito.mock(com.mannschaft.app.billing.api.BillingCheckoutRecoveryRenewal.class),
                org.mockito.Mockito.mock(com.mannschaft.app.billing.api.CampaignCheckoutService.class), testTransactionTemplate());
    }

    private BillingSubscriptionWebhookEventInfo event(
            String type, String billingContractId, String subscriptionId, Long periodEnd) {
        return new BillingSubscriptionWebhookEventInfo(
                "evt_1", type, false, "cs_1", billingContractId, subscriptionId, "cus_1", periodEnd, null);
    }

    private BillingContractEntity billingContract() {
        BillingContractEntity c = BillingContractEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(9L)
                .contractKind(ContractKind.PLAN).planKey("FULL")
                .status(ContractStatus.ACTIVE).priceJpySnapshot(2000)
                .pspSubscriptionRef("sub_bill").build();
        c.setId(UUID.randomUUID());
        return c;
    }

    // ============================================================
    // AC-33: checkout.session.completed
    // ============================================================

    @Test
    @DisplayName("AC-33: completed（billingContractId あり）は冪等ゲート→activatePaidContract→PROCESSED 確定")
    void ac33_checkoutCompleted_activates() {
        UUID contractId = UUID.randomUUID();
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("checkout.session.completed", contractId.toString(), "sub_bill", PERIOD_END_EPOCH));
        given(idempotencyService.tryBegin("evt_1", "checkout.session.completed", false)).willReturn(true);

        boolean handled = service.handleCheckoutCompletedIfBilling("p", "s");

        assertThat(handled).isTrue();
        verify(billingContractService).activatePaidContract(
                eq(contractId), eq("cus_1"), eq("sub_bill"), eq(PERIOD_END_LDT));
        verify(idempotencyService).markProcessed("evt_1", WebhookProcessStatus.PROCESSED);
    }

    @Test
    @DisplayName("柱③-B AC-6/AC-31: 引継の新契約（handover_request_id あり）は activatePaidContract を通さず"
            + "onHandoverCheckoutCompleted へ振り分ける")
    void handover_checkoutCompleted_routesToHandoverService() {
        UUID contractId = UUID.randomUUID();
        UUID handoverRequestId = UUID.randomUUID();
        BillingContractEntity newContract = billingContract();
        newContract.setId(contractId);
        newContract.setStatus(ContractStatus.PENDING_HANDOVER);
        newContract.setHandoverRequestId(handoverRequestId);

        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("checkout.session.completed", contractId.toString(), "sub_new", PERIOD_END_EPOCH));
        given(idempotencyService.tryBegin("evt_1", "checkout.session.completed", false)).willReturn(true);
        given(billingContractRepository.findById(contractId)).willReturn(java.util.Optional.of(newContract));

        boolean handled = service.handleCheckoutCompletedIfBilling("p", "s");

        assertThat(handled).isTrue();
        verify(payerHandoverService).onHandoverCheckoutCompleted(handoverRequestId, "sub_new");
        // activatePaidContract は契約を ACTIVE 化し pointer を張るため、旧契約が旧期末までスロットを
        // 保持している引継では uk_acp_slot と衝突して webhook ごと落ちる（設計書 §3.1 P0-4）。
        // 「引継のときは絶対に通らない」ことを never() で機械担保する。
        verify(billingContractService, never()).activatePaidContract(any(), any(), any(), any());
        verify(idempotencyService).markProcessed("evt_1", WebhookProcessStatus.PROCESSED);
    }

    @Test
    @DisplayName("AC-38: completed（billingContractId なし）は false（F09.13/F08.2 既存処理へ・billing は関与しない）")
    void ac38_checkoutCompleted_notBilling_returnsFalse() {
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("checkout.session.completed", null, null, null));

        boolean handled = service.handleCheckoutCompletedIfBilling("p", "s");

        assertThat(handled).isFalse();
        verifyNoInteractions(idempotencyService, billingContractService);
    }

    @Test
    @DisplayName("AC-47: checkout.session.expired（billingContractId あり）は abandonPendingContract（PENDING→CANCELLED・スロット解放で再挑戦可）")
    void ac47_checkoutExpired_abandons() {
        UUID contractId = UUID.randomUUID();
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("checkout.session.expired", contractId.toString(), null, null));
        given(idempotencyService.tryBegin("evt_1", "checkout.session.expired", false)).willReturn(true);

        boolean handled = service.handleCheckoutExpiredIfBilling("p", "s");

        assertThat(handled).isTrue();
        verify(billingContractService).abandonPendingContract(contractId);
        verify(idempotencyService).markProcessed("evt_1", WebhookProcessStatus.PROCESSED);
    }

    @Test
    @DisplayName("P1-3: 引継の expired は abandonPendingContract を通さず引継専用の巻き戻しへルーティングする")
    void checkoutExpired_handoverContract_routesToHandoverRollback() {
        UUID contractId = UUID.randomUUID();
        UUID handoverRequestId = UUID.randomUUID();
        BillingContractEntity newContract = billingContract();
        newContract.setId(contractId);
        newContract.setStatus(ContractStatus.PENDING_HANDOVER);
        newContract.setHandoverRequestId(handoverRequestId);

        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("checkout.session.expired", contractId.toString(), null, null));
        given(idempotencyService.tryBegin("evt_1", "checkout.session.expired", false)).willReturn(true);
        given(billingContractRepository.findById(contractId)).willReturn(java.util.Optional.of(newContract));

        boolean handled = service.handleCheckoutExpiredIfBilling("p", "s");

        assertThat(handled).isTrue();
        // イベント元の契約 ID を渡すこと（過去の承諾試行の遅着で進行中の承諾を壊さないための照合キー）。
        verify(payerHandoverService).onHandoverCheckoutExpired(handoverRequestId, contractId);
        // abandonPendingContract はスロット単位で pointer を物理 DELETE するため、引継に適用すると
        // 同スロットの pointer を持つ旧契約の entitlement を巻き添えで剥がす。通らないことを機械担保する。
        verify(billingContractService, never()).abandonPendingContract(any());
        verify(idempotencyService).markProcessed("evt_1", WebhookProcessStatus.PROCESSED);
    }

    // ============================================================
    // AC-34: 冪等（event_id 再送）＋失敗の FAILED 記録
    // ============================================================

    @Test
    @DisplayName("AC-34: 同一 event_id の再送（確定済み）は handler を実行しない（二重発行ゼロの第一層）")
    void ac34_duplicateEvent_skipsHandler() {
        UUID contractId = UUID.randomUUID();
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("checkout.session.completed", contractId.toString(), "sub_bill", PERIOD_END_EPOCH));
        given(idempotencyService.tryBegin("evt_1", "checkout.session.completed", false)).willReturn(false);

        boolean handled = service.handleCheckoutCompletedIfBilling("p", "s");

        // billing 所有イベントなので true（membership へフォールバックさせない）が、handler は実行されない。
        assertThat(handled).isTrue();
        verify(billingContractService, never()).activatePaidContract(any(), any(), any(), any());
        verify(idempotencyService, never()).markProcessed(any(), any());
    }

    @Test
    @DisplayName("AC-34: handler 失敗は FAILED 記録＋再送出（握り潰さない・Stripe 再送でリカバリ）")
    void ac34_handlerFailure_marksFailedAndRethrows() {
        UUID contractId = UUID.randomUUID();
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("checkout.session.completed", contractId.toString(), "sub_bill", PERIOD_END_EPOCH));
        given(idempotencyService.tryBegin("evt_1", "checkout.session.completed", false)).willReturn(true);
        given(billingContractService.activatePaidContract(any(), any(), any(), any()))
                .willThrow(new IllegalStateException("boom"));

        assertThatThrownBy(() -> service.handleCheckoutCompletedIfBilling("p", "s"))
                .isInstanceOf(IllegalStateException.class);

        verify(idempotencyService).markFailed("evt_1");
        verify(idempotencyService, never()).markProcessed(any(), any());
    }

    // ============================================================
    // AC-37 / AC-38: invoice.* / customer.subscription.deleted
    // ============================================================

    @Test
    @DisplayName("AC-38: billing に無い subscriptionId は false（membership へフォールバック・冪等ゲートも消費しない）")
    void ac38_unknownSubscription_returnsFalse() {
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("invoice.paid", null, "sub_membership", PERIOD_END_EPOCH));
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_membership"))
                .willReturn(Optional.empty());

        boolean handled = service.handleSubscriptionEventIfBilling("p", "s");

        assertThat(handled).isFalse();
        // ★冪等ゲートを消費しない（membership 側が自分の event_id ゲートを通せるように）。
        verifyNoInteractions(idempotencyService, billingContractService);
    }

    @Test
    @DisplayName("専用契約に対する別Customerのsubscription.updatedは価格および契約の更新へ渡さない")
    void dedicatedSubscriptionUpdateWithWrongCustomerDoesNotReachRecovery() {
        var contract = billingContract();
        contract.setInitialCardRegistrationId(UUID.randomUUID());
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("customer.subscription.updated", null, "sub_dedicated", PERIOD_END_EPOCH));
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_dedicated"))
                .willReturn(Optional.of(contract));
        given(idempotencyService.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);

        assertThatThrownBy(() -> service.handleSubscriptionEventIfBilling("p", "s"))
                .isInstanceOf(com.mannschaft.app.payment.service.StripeWebhookRetryableException.class);
        verify(invoiceProjectionService).resolveKnownDedicatedOwner("sub_dedicated", "cus_1");
        verifyNoInteractions(operationRecoveryService, billingContractService, priceReconcileRequests);
    }

    @Test
    @DisplayName("専用契約は旧Checkout完了通知から引継ぎを進めない")
    void dedicatedHandoverDoesNotAdvanceFromCheckoutCompletion() {
        var contract = billingContract();
        contract.setInitialCardRegistrationId(UUID.randomUUID());
        contract.setStatus(ContractStatus.PENDING_HANDOVER);
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("checkout.session.completed", contract.getId().toString(), "sub_dedicated",
                        PERIOD_END_EPOCH));
        given(billingContractRepository.findById(contract.getId())).willReturn(Optional.of(contract));
        given(idempotencyService.tryBegin("evt_1", "checkout.session.completed", false)).willReturn(true);

        assertThat(service.handleCheckoutCompletedIfBilling("p", "s")).isTrue();
        verify(idempotencyService).markProcessed("evt_1", WebhookProcessStatus.IGNORED);
        verifyNoInteractions(payerHandoverService, billingContractService);
    }

    @Test
    @DisplayName("専用顧客の先着請求は投影のみ行い、引継ぎを確定しない")
    void dedicatedInvoiceBeforeHandoverIsProjectionOnly() {
        var invoice = dedicatedInvoice("paid");
        var owner = dedicatedOwner(ContractSource.DEDICATED_PROJECTION_ONLY);
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("invoice.paid", null, null, null));
        given(invoiceProjectionService.readInvoice("p")).willReturn(Optional.of(invoice));
        given(invoiceProjectionService.resolveOwner(invoice)).willReturn(Optional.of(owner));
        given(idempotencyService.tryBegin(eq("evt_1"), eq("invoice.paid"), eq(false),
                any(), any(), any(), any())).willReturn(true);

        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        verify(invoiceProjectionService).project(eq(invoice), eq(owner), eq("invoice.paid"), anyLong());
        verifyNoInteractions(billingContractService, planChangeConfirmationService, payerHandoverService);
    }

    @Test
    @DisplayName("専用顧客の継続支払では検証済み請求明細のサービス期間を延長する")
    void dedicatedRenewalUsesVerifiedLineServicePeriod() {
        var invoice = dedicatedInvoice("paid");
        var owner = dedicatedOwner(ContractSource.DEDICATED_LINKED);
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("invoice.paid", null, null, PERIOD_END_EPOCH - 3600));
        given(invoiceProjectionService.readInvoice("p")).willReturn(Optional.of(invoice));
        given(invoiceProjectionService.resolveOwner(invoice)).willReturn(Optional.of(owner));
        given(invoiceProjectionService.project(eq(invoice), eq(owner), eq("invoice.paid"), anyLong()))
                .willReturn(new ProjectionResult(true, PERIOD_END_EPOCH));
        given(idempotencyService.tryBegin(eq("evt_1"), eq("invoice.paid"), eq(false),
                any(), any(), any(), any())).willReturn(true);

        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        verify(billingContractService).extendContractPeriod("sub_dedicated", PERIOD_END_LDT);
    }

    @Test
    void dedicatedRenewalFailureUsesTheVerifiedPeriodAtTheContractLock() {
        var invoice = dedicatedInvoice("open");
        var owner = dedicatedOwner(ContractSource.DEDICATED_LINKED);
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("invoice.payment_failed", null, "sub_dedicated", PERIOD_END_EPOCH - 3600));
        given(invoiceProjectionService.readInvoice("p")).willReturn(Optional.of(invoice));
        given(invoiceProjectionService.resolveOwner(invoice)).willReturn(Optional.of(owner));
        given(invoiceProjectionService.project(eq(invoice), eq(owner), eq("invoice.payment_failed"), anyLong()))
                .willReturn(new ProjectionResult(true, PERIOD_END_EPOCH));
        given(idempotencyService.tryBegin(eq("evt_1"), eq("invoice.payment_failed"), eq(false),
                any(), any(), any(), any())).willReturn(true);

        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        verify(billingContractService).markDedicatedContractPastDue("sub_dedicated", PERIOD_END_LDT);
        verify(billingContractService, never()).markContractPastDue(any());
    }

    @Test
    @DisplayName("投影より古い専用顧客の支払失敗では契約状態を戻さない")
    void dedicatedStaleFailureDoesNotBecomePastDue() {
        var invoice = dedicatedInvoice("open");
        var owner = dedicatedOwner(ContractSource.DEDICATED_LINKED);
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("invoice.payment_failed", null, "sub_dedicated", PERIOD_END_EPOCH));
        given(invoiceProjectionService.readInvoice("p")).willReturn(Optional.of(invoice));
        given(invoiceProjectionService.resolveOwner(invoice)).willReturn(Optional.of(owner));
        given(invoiceProjectionService.project(eq(invoice), eq(owner), eq("invoice.payment_failed"), anyLong()))
                .willReturn(new ProjectionResult(false, PERIOD_END_EPOCH));
        given(idempotencyService.tryBegin(eq("evt_1"), eq("invoice.payment_failed"), eq(false),
                any(), any(), any(), any())).willReturn(true);

        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        verifyNoInteractions(billingContractService);
    }

    private InvoiceView dedicatedInvoice(String status) {
        return new InvoiceView("in_dedicated", "cus_dedicated", "sub_dedicated", status,
                "subscription_cycle", "jpy", 1000L, 0L, 0L, 1000L, null, PERIOD_END_EPOCH,
                null, null, null, java.util.List.of(), true);
    }

    private BillingInvoiceOwner dedicatedOwner(ContractSource source) {
        return new BillingInvoiceOwner(UUID.randomUUID(), UUID.randomUUID(), EntitlementScopeKind.TEAM, 84L, null, source);
    }

    @Test
    @DisplayName("AC-37: invoice.paid（billing 所有）は extendContractPeriod（期末延長・PAST_DUE 回復）")
    void ac37_invoicePaid_extends() {
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("invoice.paid", null, "sub_bill", PERIOD_END_EPOCH));
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_bill"))
                .willReturn(Optional.of(billingContract()));
        given(idempotencyService.tryBegin(eq("evt_1"), eq("invoice.paid"), eq(false),
                any(), any(), any(), any())).willReturn(true);

        boolean handled = service.handleSubscriptionEventIfBilling("p", "s");

        assertThat(handled).isTrue();
        verify(billingContractService).extendContractPeriod("sub_bill", PERIOD_END_LDT);
        verify(idempotencyService).markProcessed("evt_1", WebhookProcessStatus.PROCESSED);
    }

    @Test
    @DisplayName("AC-37: invoice.payment_failed（billing 所有）は markContractPastDue（権利は触らない）")
    void ac37_paymentFailed_marksPastDue() {
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("invoice.payment_failed", null, "sub_bill", null));
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_bill"))
                .willReturn(Optional.of(billingContract()));
        given(idempotencyService.tryBegin(eq("evt_1"), eq("invoice.payment_failed"), eq(false),
                any(), any(), any(), any())).willReturn(true);

        boolean handled = service.handleSubscriptionEventIfBilling("p", "s");

        assertThat(handled).isTrue();
        verify(billingContractService).markContractPastDue("sub_bill");
    }

    @Test
    @DisplayName("AC-35: customer.subscription.deleted（billing 所有）は expireSubscriptionContract")
    void ac35_subscriptionDeleted_expires() {
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("customer.subscription.deleted", null, "sub_bill", PERIOD_END_EPOCH));
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_bill"))
                .willReturn(Optional.of(billingContract()));
        given(idempotencyService.tryBegin("evt_1", "customer.subscription.deleted", false)).willReturn(true);

        boolean handled = service.handleSubscriptionEventIfBilling("p", "s");

        assertThat(handled).isTrue();
        verify(billingContractService).expireSubscriptionContract("sub_bill", PERIOD_END_LDT);
    }

    @Test
    @DisplayName("AC-38 補: invoice.created 等の未対応 billing イベントは IGNORED で確定（true・membership に流さない）")
    void ac38_unsupportedBillingEvent_ignored() {
        given(stripePaymentProvider.constructBillingSubscriptionEvent("p", "s"))
                .willReturn(event("invoice.created", null, "sub_bill", null));
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_bill"))
                .willReturn(Optional.of(billingContract()));
        given(idempotencyService.tryBegin(eq("evt_1"), eq("invoice.created"), eq(false),
                any(), any(), any(), any())).willReturn(true);

        boolean handled = service.handleSubscriptionEventIfBilling("p", "s");

        assertThat(handled).isTrue();
        verify(idempotencyService).markProcessed("evt_1", WebhookProcessStatus.IGNORED);
        verifyNoInteractions(billingContractService);
    }
    private static TransactionTemplate testTransactionTemplate() {
        var manager = org.mockito.Mockito.mock(PlatformTransactionManager.class);
        org.mockito.Mockito.lenient().when(manager.getTransaction(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> new org.springframework.transaction.support.SimpleTransactionStatus());
        return new TransactionTemplate(manager);
    }
}
