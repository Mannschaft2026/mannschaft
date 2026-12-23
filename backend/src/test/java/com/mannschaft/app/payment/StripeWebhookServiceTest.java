package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.api.BillingApprovedCheckoutWebhookDispatcher;
import com.mannschaft.app.billing.api.BillingApprovedCheckoutWebhookRouter;
import com.mannschaft.app.billing.api.BillingCheckoutFirstRenewalInvoiceDispatcher;
import com.mannschaft.app.billing.api.BillingCheckoutInitialInvoiceDispatcher;
import com.mannschaft.app.billing.api.BillingCheckoutSubscriptionWebhookDispatcher;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.service.PaymentItemService;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.service.StripeWebhookService;
import com.mannschaft.app.payment.service.MemberPaymentWebhookService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;

/**
 * {@link StripeWebhookService} の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("StripeWebhookService 単体テスト")
class StripeWebhookServiceTest {

    @Mock private MemberPaymentRepository memberPaymentRepository;
    @Mock private PaymentItemService paymentItemService;
    @Mock private com.mannschaft.app.tournament.fee.TournamentTeamFeeWebhookVerifier teamCheckoutVerifier;
    @Mock private StripePaymentProvider stripePaymentProvider;
    @Mock private com.mannschaft.app.notification.credit.service.NotificationCreditCheckoutService notificationCreditCheckoutService;
    @Mock private com.mannschaft.app.payment.escrow.EscrowWebhookService escrowWebhookService;
    @Mock private com.mannschaft.app.payment.service.MembershipSubscriptionWebhookService membershipSubscriptionWebhookService;
    @Mock private com.mannschaft.app.billing.BillingSubscriptionWebhookService billingSubscriptionWebhookService;
    // F20.1 PR5 で StripeWebhookService に増えた依存。モックしないと dispatcher 内で NPE になる
    // （既存の検証内容は一切変えず、依存だけ満たす）。
    @Mock private com.mannschaft.app.billing.invoice.BillingInvoiceAdjustmentWebhookService
            billingInvoiceAdjustmentWebhookService;
    @Mock private com.mannschaft.app.billing.invoice.BillingWebhookEventGate billingWebhookEventGate;
    @Mock private com.mannschaft.app.billing.invoice.StripeBillingPayloadParser billingPayloadParser;

    @Mock private BillingApprovedCheckoutWebhookRouter approvedCheckoutWebhooks;

    private StripeWebhookService service;

    @BeforeEach
    void setUp() {
        service = serviceWith(approvedCheckoutWebhooks);
    }

    private StripeWebhookService serviceWith(BillingApprovedCheckoutWebhookRouter router) {
        var memberPayments = new MemberPaymentWebhookService(memberPaymentRepository, paymentItemService, Clock.systemUTC(), teamCheckoutVerifier);
        return new StripeWebhookService(memberPayments, stripePaymentProvider, notificationCreditCheckoutService,
                escrowWebhookService, membershipSubscriptionWebhookService, billingSubscriptionWebhookService,
                billingInvoiceAdjustmentWebhookService, billingWebhookEventGate, billingPayloadParser, router);
    }

    @Test
    void 署名確認後のStripe再取得失敗は署名不正に置き換えず再送にする() {
        var failedLookup = new StripeWebhookRetryableException("承認済み Checkout の照会失敗");
        given(stripePaymentProvider.constructEvent("signed_payload", "sig")).willThrow(failedLookup);

        assertThatThrownBy(() -> service.handleWebhook("signed_payload", "sig")).isSameAs(failedLookup);
        verifyNoInteractions(approvedCheckoutWebhooks, billingSubscriptionWebhookService);
    }

    @Test
    void 既存のBasil請求は追加のStripe照会なしで既存Billingへ渡す() {
        var initial = mock(BillingCheckoutInitialInvoiceDispatcher.class);
        var renewal = mock(BillingCheckoutFirstRenewalInvoiceDispatcher.class);
        var router = new BillingApprovedCheckoutWebhookRouter(mock(BillingApprovedCheckoutWebhookDispatcher.class),
                initial, mock(BillingCheckoutSubscriptionWebhookDispatcher.class), renewal, new ObjectMapper());
        String payload = """
                {"type":"invoice.paid","id":"evt_current","livemode":false,"api_version":"2025-07-30.basil",
                 "data":{"object":{"object":"invoice","billing_reason":"subscription_cycle",
                   "parent":{"type":"subscription_details","subscription_details":{"metadata":{}}}}}}
                """;
        var event = mock(StripePaymentProvider.WebhookEventInfo.class);
        given(event.type()).willReturn("invoice.paid");
        given(stripePaymentProvider.constructEvent(payload, "sig")).willReturn(event);
        given(billingSubscriptionWebhookService.handleSubscriptionEventIfBilling(payload, "sig")).willReturn(true);

        serviceWith(router).handleWebhook(payload, "sig");

        verify(stripePaymentProvider).constructEvent(payload, "sig");
        verifyNoInteractions(initial, renewal, membershipSubscriptionWebhookService);
        verify(billingSubscriptionWebhookService).handleSubscriptionEventIfBilling(payload, "sig");
    }

    @Test
    void 承認試行を持つ請求の一時的な照会失敗は既存処理に渡さず再送にする() {
        var initial = mock(BillingCheckoutInitialInvoiceDispatcher.class);
        var renewal = mock(BillingCheckoutFirstRenewalInvoiceDispatcher.class);
        var router = new BillingApprovedCheckoutWebhookRouter(mock(BillingApprovedCheckoutWebhookDispatcher.class),
                initial, mock(BillingCheckoutSubscriptionWebhookDispatcher.class), renewal, new ObjectMapper());
        String payload = """
                {"type":"invoice.paid","id":"evt_owned","livemode":false,
                 "data":{"object":{"object":"invoice","metadata":{"billingCheckoutAttemptId":"attempt"}}}}
                """;
        var event = mock(StripePaymentProvider.WebhookEventInfo.class);
        given(event.type()).willReturn("invoice.paid");
        given(stripePaymentProvider.constructEvent(payload, "sig")).willReturn(event);
        var failedLookup = new IllegalStateException("Stripe API lookup failed");
        given(initial.handle(payload, "sig")).willThrow(failedLookup);

        assertThatThrownBy(() -> serviceWith(router).handleWebhook(payload, "sig"))
                .isInstanceOf(StripeWebhookRetryableException.class).hasCause(failedLookup);
        verifyNoInteractions(renewal, billingSubscriptionWebhookService, membershipSubscriptionWebhookService);
    }

    @Nested
    @DisplayName("handleWebhook")
    class HandleWebhook {

        @Test
        @DisplayName("異常系: 署名検証失敗時はエラー")
        void 署名検証失敗() {
            given(stripePaymentProvider.constructEvent(any(), any()))
                    .willThrow(new RuntimeException("Invalid signature"));

            assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);
        }

        @Test
        @DisplayName("正常系: checkout.session.completed で冪等処理（既にPAID済みスキップ）")
        void 冪等処理_PAID済みスキップ() {
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "checkout.session.completed", null, "pi_xxx", "1", null,
                    new BigDecimal("5000"), "https://receipt.url", null, null, null, null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);

            MemberPaymentEntity payment = MemberPaymentEntity.builder()
                    .userId(1L).paymentItemId(1L).status(PaymentStatus.PAID).build();
            given(memberPaymentRepository.findByIdForUpdate(1L)).willReturn(Optional.of(payment));

            service.handleWebhook("payload", "sig");

            verify(memberPaymentRepository, never()).save(any());
            // 非 PI event は escrow へ流れないこと（既存 checkout 処理に行く・委譲分岐の非破壊担保）。
            verify(escrowWebhookService, never()).handleWebhook(any(), any());
        }

        @Test
        void チーム大会費の未入金completedはPAIDにしない() {
            String approval = "01900000-0000-7000-8000-000000000001";
            var details = new StripePaymentProvider.WebhookPaymentDetails("cus_team", "JPY", 1000L,
                    "unpaid", "payment", "team-fee-" + approval);
            var event = new StripePaymentProvider.WebhookEventInfo("checkout.session.completed", "cs_team", "pi_team",
                    "1", null, null, null, null, null, null, null, details);
            given(stripePaymentProvider.constructEvent("payload", "sig")).willReturn(event);
            var payment = MemberPaymentEntity.builder().userId(1L).paymentItemId(2L).amountPaid(BigDecimal.valueOf(1000))
                    .currency("JPY").status(PaymentStatus.PENDING).build();
            org.springframework.test.util.ReflectionTestUtils.setField(payment, "id", 1L);
            given(memberPaymentRepository.findByIdForUpdate(1L)).willReturn(Optional.of(payment));
            given(teamCheckoutVerifier.matches(1L, BigDecimal.valueOf(1000), "cs_team", "cus_team", "JPY", 1000L,
                    "team-fee-" + approval)).willReturn(true);
            service.handleWebhook("payload", "sig");
            verify(memberPaymentRepository, never()).save(any());
        }

        @Test
        void チーム大会費の非同期入金成功だけを照合してPAIDにする() {
            String approval = "01900000-0000-7000-8000-000000000001";
            var details = new StripePaymentProvider.WebhookPaymentDetails("cus_team", "JPY", 1000L,
                    "paid", "payment", "team-fee-" + approval);
            var event = new StripePaymentProvider.WebhookEventInfo("checkout.session.async_payment_succeeded", "cs_team", "pi_team",
                    "1", null, null, null, null, null, null, null, details);
            given(stripePaymentProvider.constructEvent("payload", "sig")).willReturn(event);
            var payment = MemberPaymentEntity.builder().userId(1L).paymentItemId(2L).amountPaid(BigDecimal.valueOf(1000))
                    .currency("JPY").status(PaymentStatus.PENDING).build();
            org.springframework.test.util.ReflectionTestUtils.setField(payment, "id", 1L);
            given(memberPaymentRepository.findByIdForUpdate(1L)).willReturn(Optional.of(payment));
            given(teamCheckoutVerifier.matches(1L, BigDecimal.valueOf(1000), "cs_team", "cus_team", "JPY", 1000L,
                    "team-fee-" + approval)).willReturn(true);
            var item = com.mannschaft.app.payment.entity.PaymentItemEntity.builder().name("大会費")
                    .type(PaymentItemType.ITEM).amount(BigDecimal.valueOf(1000)).currency("JPY").build();
            given(paymentItemService.findByIdOrThrow(2L)).willReturn(item);
            service.handleWebhook("payload", "sig");
            org.assertj.core.api.Assertions.assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
            verify(memberPaymentRepository).save(payment);
        }

        @Test
        void チーム大会費のWebhookが保存試行に一致しなければ入金反映しない() {
            String approval = "01900000-0000-7000-8000-000000000001";
            var details = new StripePaymentProvider.WebhookPaymentDetails("cus_wrong", "JPY", 1000L,
                    "paid", "payment", "team-fee-" + approval);
            var event = new StripePaymentProvider.WebhookEventInfo("checkout.session.completed", "cs_team", "pi_team",
                    "1", null, null, null, null, null, null, null, details);
            given(stripePaymentProvider.constructEvent("payload", "sig")).willReturn(event);
            var payment = MemberPaymentEntity.builder().userId(1L).paymentItemId(2L).amountPaid(BigDecimal.valueOf(1000))
                    .currency("JPY").status(PaymentStatus.PENDING).build();
            org.springframework.test.util.ReflectionTestUtils.setField(payment, "id", 1L);
            given(memberPaymentRepository.findByIdForUpdate(1L)).willReturn(Optional.of(payment));
            given(teamCheckoutVerifier.matches(1L, BigDecimal.valueOf(1000), "cs_team", "cus_wrong", "JPY", 1000L,
                    "team-fee-" + approval)).willReturn(false);
            assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
                    .isInstanceOf(StripeWebhookRetryableException.class);
            verify(memberPaymentRepository, never()).save(any());
        }

        @Test
        @DisplayName("F22.1 委譲: payment_intent.* event は EscrowWebhookService へ委譲し既存 checkout/refund 処理に行かない")
        void 与信系PIイベントはescrowへ委譲() {
            // payment_intent.amount_capturable_updated（manual-capture の与信確定通知）を受ける。
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "payment_intent.amount_capturable_updated", null, "pi_escrow", null, null,
                    null, null, null, null, null, null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);

            service.handleWebhook("payload", "sig");

            // 与信系 PI は escrow に委譲される。
            verify(escrowWebhookService).handleWebhook("payload", "sig");
            // 既存の checkout/refund 処理（memberPayment）には一切流れない。
            verify(memberPaymentRepository, never()).findById(any());
            verify(memberPaymentRepository, never()).findByIdForUpdate(any());
            verify(memberPaymentRepository, never()).findByStripePaymentIntentId(any());
            verify(memberPaymentRepository, never()).save(any());
        }

        @Test
        @DisplayName("F08.9 P5 委譲: invoice.* event は MembershipSubscriptionWebhookService へ委譲し既存 checkout/refund 処理に行かない")
        void 継続課金invoiceイベントはサブスクwebhookへ委譲() {
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "invoice.created", null, null, null, "sub_x",
                    null, null, null, null, null, null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);
            // F20.1: billing 逆引きミス（無関係 subscription）→ false → membership へフォールバック（AC-38）。
            given(billingSubscriptionWebhookService.handleSubscriptionEventIfBilling("payload", "sig"))
                    .willReturn(false);

            service.handleWebhook("payload", "sig");

            verify(membershipSubscriptionWebhookService).handleWebhook("payload", "sig");
            verify(escrowWebhookService, never()).handleWebhook(any(), any());
            verify(memberPaymentRepository, never()).findById(any());
            verify(memberPaymentRepository, never()).findByIdForUpdate(any());
            verify(memberPaymentRepository, never()).save(any());
        }

        @Test
        @DisplayName("AC-38: invoice.* の subscriptionId が billing（psp_subscription_ref）にヒットすれば billing が処理し membership へ流さない")
        void billing所有invoiceイベントはbillingが処理しmembershipに流さない() {
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "invoice.paid", null, null, null, "sub_billing",
                    null, null, null, null, null, null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);
            given(billingSubscriptionWebhookService.handleSubscriptionEventIfBilling("payload", "sig"))
                    .willReturn(true);

            service.handleWebhook("payload", "sig");

            // billing が処理 → membership は関与しない（相互 no-op・AC-38）。
            verify(membershipSubscriptionWebhookService, never()).handleWebhook(any(), any());
            verify(memberPaymentRepository, never()).findById(any());
            verify(memberPaymentRepository, never()).findByIdForUpdate(any());
        }

        @Test
        @DisplayName("AC-33/38: checkout.session.completed に billingContractId があれば billing が処理し既存会員費処理に行かない")
        void billing契約のcheckout完了はbillingが処理() {
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "checkout.session.completed", "cs_1", null, null, "sub_billing",
                    null, null, null, null, null, null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);
            given(billingSubscriptionWebhookService.handleCheckoutCompletedIfBilling("payload", "sig"))
                    .willReturn(true);

            service.handleWebhook("payload", "sig");

            // billing が処理 → 既存の会員費/通知クレジット処理には一切流れない。
            verify(memberPaymentRepository, never()).findById(any());
            verify(memberPaymentRepository, never()).findByIdForUpdate(any());
            verify(notificationCreditCheckoutService, never()).handlePurchaseCompleted(any());
        }

        @Test
        void 通知購入確定の一時失敗はWebhookの再送へ委ねる() {
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "payment_intent.succeeded", null, "pi_notice", null, null,
                    null, null, null, null, null, 42L);
            given(stripePaymentProvider.constructEvent("payload", "sig")).willReturn(event);
            willThrow(new IllegalStateException("DB commit failed"))
                    .given(notificationCreditCheckoutService).handlePurchaseCompleted(event);

            assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
                    .isInstanceOf(StripeWebhookRetryableException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);
            verify(escrowWebhookService, never()).handleWebhook(any(), any());
        }

        @Test
        @DisplayName("AC-39: 署名検証失敗は billing 委譲にも到達しない（既存の WEBHOOK_SIGNATURE_INVALID 400 が billing イベントでも有効）")
        void 署名検証失敗はbilling委譲に到達しない() {
            given(stripePaymentProvider.constructEvent(any(), any()))
                    .willThrow(new RuntimeException("Invalid signature"));

            assertThatThrownBy(() -> service.handleWebhook("payload", "bad-sig"))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);

            // 未処理: billing/membership いずれの委譲も呼ばれない（AC-39）。
            verify(billingSubscriptionWebhookService, never()).handleCheckoutCompletedIfBilling(any(), any());
            verify(billingSubscriptionWebhookService, never()).handleSubscriptionEventIfBilling(any(), any());
            verify(membershipSubscriptionWebhookService, never()).handleWebhook(any(), any());
        }

        @Test
        @DisplayName("F08.9 P5 委譲: customer.subscription.deleted も MembershipSubscriptionWebhookService へ委譲")
        void 解約イベントはサブスクwebhookへ委譲() {
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "customer.subscription.deleted", null, null, null, "sub_x",
                    null, null, null, null, null, null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);

            service.handleWebhook("payload", "sig");

            verify(membershipSubscriptionWebhookService).handleWebhook("payload", "sig");
            verify(escrowWebhookService, never()).handleWebhook(any(), any());
        }

        @Test
        @DisplayName("F22.1 charge.refunded: escrow 対象外（会費）なら escrow が false を返し既存の会員費返金処理にフォールバック")
        void charge_refunded_会費はescrowフォールバック() {
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "charge.refunded", null, "pi_refund", null, null,
                    null, null, "re_x", new BigDecimal("5000"), new BigDecimal("5000"), null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);
            // escrow 側は対象 escrow なしで false を返す（会費側へフォールバック）。
            given(escrowWebhookService.handleChargeRefunded("payload", "sig")).willReturn(false);

            MemberPaymentEntity payment = MemberPaymentEntity.builder()
                    .userId(1L).paymentItemId(1L).status(PaymentStatus.PAID).build();
            given(memberPaymentRepository.findByStripePaymentIntentId("pi_refund"))
                    .willReturn(Optional.of(payment));

            service.handleWebhook("payload", "sig");

            // escrow を先に試したが対象外 → 既存の会員費返金処理に到達。
            verify(escrowWebhookService).handleChargeRefunded("payload", "sig");
            verify(escrowWebhookService, never()).handleWebhook(any(), any());
            verify(memberPaymentRepository).findByStripePaymentIntentId("pi_refund");
        }

        @Test
        @DisplayName("会費返金イベントの金額が不明なら完了とせず再送を要求")
        void 返金額不明は再送要求() {
            var event = new StripePaymentProvider.WebhookEventInfo(
                    "charge.refunded", null, "pi_refund", null, null,
                    null, null, null, null, new BigDecimal("5000"), null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);
            given(escrowWebhookService.handleChargeRefunded("payload", "sig")).willReturn(false);
            var payment = MemberPaymentEntity.builder().userId(1L).paymentItemId(1L)
                    .status(PaymentStatus.PAID).build();
            given(memberPaymentRepository.findByStripePaymentIntentId("pi_refund")).willReturn(Optional.of(payment));
            assertThatThrownBy(() -> service.handleWebhook("payload", "sig"))
                    .isInstanceOf(StripeWebhookRetryableException.class);
            verify(memberPaymentRepository, never()).save(any());
        }

        @Test
        @DisplayName("F22.1 charge.refunded: escrow 対象（謝礼）なら escrow が処理し会員費返金処理には行かない")
        void charge_refunded_謝礼はescrowが処理() {
            StripePaymentProvider.WebhookEventInfo event = new StripePaymentProvider.WebhookEventInfo(
                    "charge.refunded", null, "pi_escrow_refund", null, null,
                    null, null, "re_e", new BigDecimal("10000"), new BigDecimal("10250"), null);
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(event);
            given(escrowWebhookService.handleChargeRefunded("payload", "sig")).willReturn(true);

            service.handleWebhook("payload", "sig");

            verify(escrowWebhookService).handleChargeRefunded("payload", "sig");
            // escrow が処理したため会員費の返金処理には一切流れない。
            verify(memberPaymentRepository, never()).findByStripePaymentIntentId(any());
            verify(memberPaymentRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("customer.subscription.updated の振り分け（CMP-261203-2043）")
    class SubscriptionUpdatedRouting {

        private void givenEvent(String type) {
            given(stripePaymentProvider.constructEvent(any(), any())).willReturn(new StripePaymentProvider.WebhookEventInfo(
                    type, null, null, null, "sub_x", null, null, null, null, null, null));
        }

        @Test
        @DisplayName("AC11: billing が所有する updated は billing が処理し、会費側にも保留記録にも回さない")
        void billing所有はbillingが処理() {
            givenEvent("customer.subscription.updated");
            given(billingSubscriptionWebhookService.handleSubscriptionEventIfBilling("payload", "sig")).willReturn(true);

            service.handleWebhook("payload", "sig");

            verify(membershipSubscriptionWebhookService, never()).handleSubscriptionUpdatedIfMembership(any(), any());
            verify(membershipSubscriptionWebhookService, never()).handleWebhook(any(), any());
            verify(billingPayloadParser, never()).parseEnvelope(any());
        }

        @Test
        @DisplayName("billing が所有せず会費側が所有する updated は会費側の handler が処理し、保留記録しない")
        void 会費所有は会費側が処理() {
            givenEvent("customer.subscription.updated");
            given(billingSubscriptionWebhookService.handleSubscriptionEventIfBilling("payload", "sig")).willReturn(false);
            given(membershipSubscriptionWebhookService.handleSubscriptionUpdatedIfMembership("payload", "sig"))
                    .willReturn(true);

            service.handleWebhook("payload", "sig");

            verify(membershipSubscriptionWebhookService).handleSubscriptionUpdatedIfMembership("payload", "sig");
            verify(membershipSubscriptionWebhookService, never()).handleWebhook(any(), any());
            verify(billingPayloadParser, never()).parseEnvelope(any());
        }

        @Test
        @DisplayName("AC9: 誰も所有しない updated は従来どおり RECEIVED のまま保留記録する（会費側の汎用 handler へ渡さない）")
        void 誰も所有しなければ保留() {
            givenEvent("customer.subscription.updated");
            given(billingSubscriptionWebhookService.handleSubscriptionEventIfBilling("payload", "sig")).willReturn(false);
            given(membershipSubscriptionWebhookService.handleSubscriptionUpdatedIfMembership("payload", "sig"))
                    .willReturn(false);
            given(billingPayloadParser.parseEnvelope("payload")).willReturn(Optional.empty());

            service.handleWebhook("payload", "sig");

            verify(billingPayloadParser).parseEnvelope("payload");
            verify(membershipSubscriptionWebhookService, never()).handleWebhook(any(), any());
        }

        @Test
        @DisplayName("pending_update_expired は会費側の所有判定に回さず、billing が所有しなければ保留する（従来どおり）")
        void pendingUpdateExpiredは会費側へ回さない() {
            givenEvent("customer.subscription.pending_update_expired");
            given(billingSubscriptionWebhookService.handleSubscriptionEventIfBilling("payload", "sig")).willReturn(false);
            given(billingPayloadParser.parseEnvelope("payload")).willReturn(Optional.empty());

            service.handleWebhook("payload", "sig");

            verify(membershipSubscriptionWebhookService, never()).handleSubscriptionUpdatedIfMembership(any(), any());
            verify(billingPayloadParser).parseEnvelope("payload");
        }
    }
}
