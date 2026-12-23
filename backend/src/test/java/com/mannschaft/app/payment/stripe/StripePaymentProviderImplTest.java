package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.stripe.Stripe;
import com.stripe.exception.ApiException;
import com.stripe.exception.StripeException;
import com.stripe.model.Account;
import com.stripe.model.BalanceTransaction;
import com.stripe.model.Charge;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Invoice;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.model.StripeObject;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link StripePaymentProviderImpl} の Webhook {@code data.object} 解決ロジック単体テスト。
 *
 * <p><b>背景（本番ブロッカー Bug B）:</b> stripe-java 28.2.0（API {@code 2025-02-24.acacia} 固定）に対し、
 * Stripe 口座の既定 API バージョンが basil 系（{@code 2025-03-31} 以降）だと
 * {@link EventDataObjectDeserializer#getObject()} がバージョン不一致で {@code Optional.empty()} を返し、
 * {@code payment_intent.*}/{@code charge.refunded}/{@code invoice.*}/{@code account.updated} が黙殺される
 * （実機で escrow が PENDING_CONFIRMATION→AUTHORIZED→CAPTURED へ昇格しないことを確認）。</p>
 *
 * <p>既存の {@code EscrowWebhookServiceTest} 等は provider 自体をモックしており {@code getObject()} を踏まないため、
 * provider 単体の raw-JSON フォールバックを直接検証する本テストが必要。Stripe の {@code retrieve} は
 * {@code mockStatic} で差し替える。</p>
 */
@DisplayName("StripePaymentProviderImpl data.object 解決（basil 黙殺フォールバック）")
class StripePaymentProviderImplTest {

    private StripePaymentProviderImpl provider;

    @BeforeEach
    void setUp() {
        provider = new StripePaymentProviderImpl();
    }

    /**
     * getObject() が空のときに raw JSON から retrieve すべきオブジェクトを示す最小ペイロード。
     */
    private static String objectJson(String objectType, String id) {
        return "{\"id\":\"" + id + "\",\"object\":\"" + objectType + "\"}";
    }

    @Nested
    @DisplayName("承認済み Checkout 通知の Stripe 正本取得")
    class ApprovedCheckoutSignedEvents {
        private static final String SECRET = "whsec_checkout_unit_test";
        private static final String ID = "in_checkout_unit_test";

        @BeforeEach
        void secret() {
            ReflectionTestUtils.setField(provider, "webhookSecret", SECRET);
        }

        private String invoiceEvent(boolean basil, boolean marked) {
            String metadata = marked ? "\"billingCheckoutAttemptId\":\"attempt-test\"" : "";
            String object = """
                    {"id":"%s","object":"invoice","customer":"cus_test","status":"paid",
                     "subscription":"sub_test","billing_reason":"subscription_create",
                     "parent":{"type":"subscription_details","subscription_details":{"metadata":{%s}}}}
                    """.formatted(ID, metadata);
            String payload = StripeWebhookPayloadFixture.event("evt_checkout_unit_test", "invoice.paid", object);
            return basil ? payload.replace(Stripe.API_VERSION, "2025-07-30.basil") : payload;
        }

        @Test
        void Acaciaの署名済み通知は正本の再取得なしで従来どおり変換する() {
            String payload = invoiceEvent(false, true);
            String signature = StripeWebhookPayloadFixture.signature(payload, SECRET);
            try (MockedStatic<Invoice> invoices = mockStatic(Invoice.class)) {
                assertThat(provider.constructEvent(payload, signature).type()).isEqualTo("invoice.paid");
                assertThat(provider.constructBillingSubscriptionEvent(payload, signature).subscriptionId()).isEqualTo("sub_test");
                invoices.verify(() -> Invoice.retrieve(ID), never());
            }
        }

        @Test
        void Basilの署名済み専用通知は正本を取得できなければ両方の変換で再送を求める() {
            String payload = invoiceEvent(true, true);
            String signature = StripeWebhookPayloadFixture.signature(payload, SECRET);
            try (MockedStatic<Invoice> invoices = mockStatic(Invoice.class)) {
                invoices.when(() -> Invoice.retrieve(ID)).thenThrow(new ApiException("unavailable", "req", "api", 500, null));
                assertThatThrownBy(() -> provider.constructEvent(payload, signature))
                        .isInstanceOf(StripeWebhookRetryableException.class);
                assertThatThrownBy(() -> provider.constructBillingSubscriptionEvent(payload, signature))
                        .isInstanceOf(StripeWebhookRetryableException.class);
            }
        }

        @Test
        void Basilの署名済み専用通知は正本が取得できれば両方の変換で同じ請求を返す() {
            String payload = invoiceEvent(true, true);
            String signature = StripeWebhookPayloadFixture.signature(payload, SECRET);
            Invoice official = new Invoice();
            official.setId(ID);
            official.setSubscription("sub_test");
            try (MockedStatic<Invoice> invoices = mockStatic(Invoice.class)) {
                invoices.when(() -> Invoice.retrieve(ID)).thenReturn(official);
                assertThat(provider.constructEvent(payload, signature).type()).isEqualTo("invoice.paid");
                assertThat(provider.constructBillingSubscriptionEvent(payload, signature).subscriptionId()).isEqualTo("sub_test");
            }
        }

        @Test
        void BasilのCheckoutと継続開始通知も正本取得失敗時に再送を求める() {
            String checkoutObject = """
                    {"id":"cs_approved_test","object":"checkout.session",
                     "metadata":{"billingCheckoutAttemptId":"attempt-test"}}
                    """;
            String subscriptionObject = """
                    {"id":"sub_approved_test","object":"subscription",
                     "metadata":{"billingCheckoutAttemptId":"attempt-test"}}
                    """;
            String checkout = StripeWebhookPayloadFixture.event("evt_approved_checkout", "checkout.session.completed", checkoutObject)
                    .replace(Stripe.API_VERSION, "2025-07-30.basil");
            String subscription = StripeWebhookPayloadFixture.event("evt_approved_subscription", "customer.subscription.created", subscriptionObject)
                    .replace(Stripe.API_VERSION, "2025-07-30.basil");
            String checkoutSignature = StripeWebhookPayloadFixture.signature(checkout, SECRET);
            String subscriptionSignature = StripeWebhookPayloadFixture.signature(subscription, SECRET);
            try (MockedStatic<Session> sessions = mockStatic(Session.class);
                 MockedStatic<Subscription> subscriptions = mockStatic(Subscription.class)) {
                sessions.when(() -> Session.retrieve("cs_approved_test"))
                        .thenThrow(new ApiException("unavailable", "req", "api", 500, null));
                subscriptions.when(() -> Subscription.retrieve("sub_approved_test"))
                        .thenThrow(new ApiException("unavailable", "req", "api", 500, null));
                assertThatThrownBy(() -> provider.constructEvent(checkout, checkoutSignature))
                        .isInstanceOf(StripeWebhookRetryableException.class);
                assertThatThrownBy(() -> provider.constructBillingSubscriptionEvent(checkout, checkoutSignature))
                        .isInstanceOf(StripeWebhookRetryableException.class);
                assertThatThrownBy(() -> provider.constructEvent(subscription, subscriptionSignature))
                        .isInstanceOf(StripeWebhookRetryableException.class);
                assertThatThrownBy(() -> provider.constructBillingSubscriptionEvent(subscription, subscriptionSignature))
                        .isInstanceOf(StripeWebhookRetryableException.class);
            }
        }

        @Test
        void 通常請求と署名不正は従来の例外を維持する() {
            String legacy = invoiceEvent(true, false);
            String signature = StripeWebhookPayloadFixture.signature(legacy, SECRET);
            try (MockedStatic<Invoice> invoices = mockStatic(Invoice.class)) {
                invoices.when(() -> Invoice.retrieve(ID)).thenThrow(new ApiException("unavailable", "req", "api", 500, null));
                assertThatThrownBy(() -> provider.constructEvent(legacy, signature)).isInstanceOf(BusinessException.class);
                String approved = invoiceEvent(true, true);
                assertThatThrownBy(() -> provider.constructEvent(approved, signature)).isInstanceOf(BusinessException.class);
                invoices.verify(() -> Invoice.retrieve(ID), org.mockito.Mockito.times(1));
            }
        }
    }

    @Nested
    @DisplayName("resolveStripeObject — getObject() 非空（acacia）の後方互換")
    class GetObjectPresent {

        @Test
        @DisplayName("getObject() が非空なら従来どおりそのオブジェクトを返し retrieve しない")
        void returnsExistingObjectWithoutRetrieve() {
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_existing");
            EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
            given(deserializer.getObject()).willReturn(Optional.of(pi));

            try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
                StripeObject resolved = provider.resolveStripeObject(deserializer);

                assertThat(resolved).isSameAs(pi);
                piStatic.verify(() -> PaymentIntent.retrieve("pi_existing"), never());
            }
        }
    }

    @Nested
    @DisplayName("resolveStripeObject — getObject() 空（basil）の raw JSON フォールバック")
    class GetObjectEmpty {

        @Test
        @DisplayName("payment_intent: rawJson の id で PaymentIntent.retrieve し実体を返す（escrow 本ブロッカー）")
        void retrievesPaymentIntent() throws StripeException {
            EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
            given(deserializer.getObject()).willReturn(Optional.empty());
            given(deserializer.getRawJson()).willReturn(objectJson("payment_intent", "pi_basil_001"));

            PaymentIntent retrieved = new PaymentIntent();
            retrieved.setId("pi_basil_001");
            retrieved.setStatus("requires_capture");

            try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
                piStatic.when(() -> PaymentIntent.retrieve("pi_basil_001")).thenReturn(retrieved);

                StripeObject resolved = provider.resolveStripeObject(deserializer);

                assertThat(resolved).isInstanceOf(PaymentIntent.class);
                assertThat(((PaymentIntent) resolved).getId()).isEqualTo("pi_basil_001");
                assertThat(((PaymentIntent) resolved).getStatus()).isEqualTo("requires_capture");
                piStatic.verify(() -> PaymentIntent.retrieve("pi_basil_001"));
            }
        }

        @Test
        @DisplayName("charge: rawJson の id で Charge.retrieve し実体を返す（charge.refunded）")
        void retrievesCharge() throws StripeException {
            EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
            given(deserializer.getObject()).willReturn(Optional.empty());
            given(deserializer.getRawJson()).willReturn(objectJson("charge", "ch_basil_001"));

            Charge retrieved = new Charge();
            retrieved.setId("ch_basil_001");
            retrieved.setPaymentIntent("pi_for_charge");

            try (MockedStatic<Charge> chargeStatic = mockStatic(Charge.class)) {
                chargeStatic.when(() -> Charge.retrieve("ch_basil_001")).thenReturn(retrieved);

                StripeObject resolved = provider.resolveStripeObject(deserializer);

                assertThat(resolved).isInstanceOf(Charge.class);
                assertThat(((Charge) resolved).getId()).isEqualTo("ch_basil_001");
                assertThat(((Charge) resolved).getPaymentIntent()).isEqualTo("pi_for_charge");
            }
        }

        @Test
        @DisplayName("refund: rawJson の id で Refund.retrieve し実体を返す")
        void retrievesRefund() throws StripeException {
            EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
            given(deserializer.getObject()).willReturn(Optional.empty());
            given(deserializer.getRawJson()).willReturn(objectJson("refund", "re_basil_001"));

            Refund retrieved = new Refund();
            retrieved.setId("re_basil_001");

            try (MockedStatic<Refund> refundStatic = mockStatic(Refund.class)) {
                refundStatic.when(() -> Refund.retrieve("re_basil_001")).thenReturn(retrieved);

                StripeObject resolved = provider.resolveStripeObject(deserializer);

                assertThat(resolved).isInstanceOf(Refund.class);
                assertThat(((Refund) resolved).getId()).isEqualTo("re_basil_001");
            }
        }

        @Test
        @DisplayName("checkout.session: rawJson の id で Session.retrieve し実体を返す")
        void retrievesSession() throws StripeException {
            EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
            given(deserializer.getObject()).willReturn(Optional.empty());
            given(deserializer.getRawJson()).willReturn(objectJson("checkout.session", "cs_basil_001"));

            Session retrieved = new Session();
            retrieved.setId("cs_basil_001");

            try (MockedStatic<Session> sessionStatic = mockStatic(Session.class)) {
                sessionStatic.when(() -> Session.retrieve("cs_basil_001")).thenReturn(retrieved);

                StripeObject resolved = provider.resolveStripeObject(deserializer);

                assertThat(resolved).isInstanceOf(Session.class);
                assertThat(((Session) resolved).getId()).isEqualTo("cs_basil_001");
            }
        }

        @Test
        @DisplayName("invoice: rawJson の id で Invoice.retrieve し実体を返す（継続課金）")
        void retrievesInvoice() throws StripeException {
            EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
            given(deserializer.getObject()).willReturn(Optional.empty());
            given(deserializer.getRawJson()).willReturn(objectJson("invoice", "in_basil_001"));

            Invoice retrieved = new Invoice();
            retrieved.setId("in_basil_001");
            retrieved.setSubscription("sub_for_invoice");

            try (MockedStatic<Invoice> invoiceStatic = mockStatic(Invoice.class)) {
                invoiceStatic.when(() -> Invoice.retrieve("in_basil_001")).thenReturn(retrieved);

                StripeObject resolved = provider.resolveStripeObject(deserializer);

                assertThat(resolved).isInstanceOf(Invoice.class);
                assertThat(((Invoice) resolved).getId()).isEqualTo("in_basil_001");
                assertThat(((Invoice) resolved).getSubscription()).isEqualTo("sub_for_invoice");
            }
        }

        @Test
        @DisplayName("subscription: rawJson の id で Subscription.retrieve し実体を返す（subscription.deleted）")
        void retrievesSubscription() throws StripeException {
            EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
            given(deserializer.getObject()).willReturn(Optional.empty());
            given(deserializer.getRawJson()).willReturn(objectJson("subscription", "sub_basil_001"));

            Subscription retrieved = new Subscription();
            retrieved.setId("sub_basil_001");

            try (MockedStatic<Subscription> subStatic = mockStatic(Subscription.class)) {
                subStatic.when(() -> Subscription.retrieve("sub_basil_001")).thenReturn(retrieved);

                StripeObject resolved = provider.resolveStripeObject(deserializer);

                assertThat(resolved).isInstanceOf(Subscription.class);
                assertThat(((Subscription) resolved).getId()).isEqualTo("sub_basil_001");
            }
        }

        @Test
        @DisplayName("account: rawJson の id で Account.retrieve し実体を返す（account.updated）")
        void retrievesAccount() throws StripeException {
            EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
            given(deserializer.getObject()).willReturn(Optional.empty());
            given(deserializer.getRawJson()).willReturn(objectJson("account", "acct_basil_001"));

            Account retrieved = new Account();
            retrieved.setId("acct_basil_001");

            try (MockedStatic<Account> accountStatic = mockStatic(Account.class)) {
                accountStatic.when(() -> Account.retrieve("acct_basil_001")).thenReturn(retrieved);

                StripeObject resolved = provider.resolveStripeObject(deserializer);

                assertThat(resolved).isInstanceOf(Account.class);
                assertThat(((Account) resolved).getId()).isEqualTo("acct_basil_001");
            }
        }
    }

    @Nested
    @DisplayName("resolveFromRawJson — 異常系（症状を隠さない）")
    class ResolveFromRawJsonEdge {

        @Test
        @DisplayName("未対応 object 型は null を返す（既存 if 連鎖が黙ってスキップ・例: application.deauthorized）")
        void unknownObjectTypeReturnsNull() {
            StripeObject resolved = provider.resolveFromRawJson(objectJson("application", "ca_001"));
            assertThat(resolved).isNull();
        }

        @Test
        @DisplayName("object 欠落は null を返す")
        void missingObjectReturnsNull() {
            StripeObject resolved = provider.resolveFromRawJson("{\"id\":\"pi_001\"}");
            assertThat(resolved).isNull();
        }

        @Test
        @DisplayName("id 欠落は null を返す")
        void missingIdReturnsNull() {
            StripeObject resolved = provider.resolveFromRawJson("{\"object\":\"payment_intent\"}");
            assertThat(resolved).isNull();
        }

        @Test
        @DisplayName("rawJson が null は null を返す")
        void nullRawJsonReturnsNull() {
            assertThat(provider.resolveFromRawJson(null)).isNull();
        }

        @Test
        @DisplayName("不正な JSON は症状を隠さず BusinessException(STRIPE_API_ERROR) を投げる")
        void malformedJsonThrows() {
            assertThatThrownBy(() -> provider.resolveFromRawJson("{not json"))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(ConnectPaymentErrorCode.STRIPE_API_ERROR);
        }

        @Test
        @DisplayName("retrieve が StripeException で失敗したら症状を隠さず BusinessException(STRIPE_API_ERROR) で上申")
        void retrieveFailureThrows() {
            StripeException stripeError = new ApiException("retrieve 失敗", "req_1", "code", 500, null);

            try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
                piStatic.when(() -> PaymentIntent.retrieve("pi_fail")).thenThrow(stripeError);

                assertThatThrownBy(() -> provider.resolveFromRawJson(objectJson("payment_intent", "pi_fail")))
                        .isInstanceOf(BusinessException.class)
                        .extracting("errorCode")
                        .isEqualTo(ConnectPaymentErrorCode.STRIPE_API_ERROR);
            }
        }
    }

    /**
     * §6.3 第二陣 C1: {@link StripePaymentProviderImpl#retrieveChargeProcessingFee} 単体テスト。
     *
     * <p>{@code PaymentIntent.retrieve(id, params, options)}（expand 付き）を {@code mockStatic} で差し替え、
     * latest_charge.balance_transaction を展開した結果から実手数料（{@code fee}・正値）を取り出すこと、
     * balance_transaction 未確定（pending）/未解決時に {@code PROCESSING_FEE_PENDING}（-1・0 と区別）を返すこと、
     * Stripe 通信失敗時に {@link ConnectPaymentErrorCode#STRIPE_API_ERROR} で上申することを検証する。</p>
     */
    @Nested
    @DisplayName("retrieveChargeProcessingFee — 実 Stripe 手数料取得（§6.3 C1）")
    class RetrieveChargeProcessingFee {

        private PaymentIntent piWithCharge(BalanceTransaction bt) {
            Charge charge = new Charge();
            charge.setId("ch_fee_001");
            if (bt != null) {
                charge.setBalanceTransactionObject(bt);
            }
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_fee_001");
            pi.setLatestChargeObject(charge);
            return pi;
        }

        private BalanceTransaction bt(String status, Long fee) {
            BalanceTransaction t = new BalanceTransaction();
            t.setId("txn_001");
            t.setStatus(status);
            t.setFee(fee);
            return t;
        }

        @Test
        @DisplayName("available な balance_transaction.fee（369）を正値で返す")
        void returnsFeeWhenAvailable() throws StripeException {
            PaymentIntent pi = piWithCharge(bt("available", 369L));
            try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
                piStatic.when(() -> PaymentIntent.retrieve(
                                ArgumentMatchers.eq("pi_fee_001"),
                                ArgumentMatchers.any(com.stripe.param.PaymentIntentRetrieveParams.class),
                                ArgumentMatchers.isNull()))
                        .thenReturn(pi);

                long fee = provider.retrieveChargeProcessingFee("pi_fee_001");

                assertThat(fee).isEqualTo(369L);
            }
        }

        @Test
        @DisplayName("balance_transaction.status=pending は PROCESSING_FEE_PENDING(-1) を返す（0 と区別・握り潰さない）")
        void returnsPendingWhenStatusPending() throws StripeException {
            PaymentIntent pi = piWithCharge(bt("pending", 369L));
            try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
                piStatic.when(() -> PaymentIntent.retrieve(
                                ArgumentMatchers.eq("pi_fee_001"),
                                ArgumentMatchers.any(com.stripe.param.PaymentIntentRetrieveParams.class),
                                ArgumentMatchers.isNull()))
                        .thenReturn(pi);

                long fee = provider.retrieveChargeProcessingFee("pi_fee_001");

                assertThat(fee).isEqualTo(StripePaymentProvider.PROCESSING_FEE_PENDING);
            }
        }

        @Test
        @DisplayName("balance_transaction 未展開（null）は PROCESSING_FEE_PENDING(-1) を返す")
        void returnsPendingWhenBalanceTxnNull() throws StripeException {
            PaymentIntent pi = piWithCharge(null);
            try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
                piStatic.when(() -> PaymentIntent.retrieve(
                                ArgumentMatchers.eq("pi_fee_001"),
                                ArgumentMatchers.any(com.stripe.param.PaymentIntentRetrieveParams.class),
                                ArgumentMatchers.isNull()))
                        .thenReturn(pi);

                long fee = provider.retrieveChargeProcessingFee("pi_fee_001");

                assertThat(fee).isEqualTo(StripePaymentProvider.PROCESSING_FEE_PENDING);
            }
        }

        @Test
        @DisplayName("latest_charge 未解決（null）は PROCESSING_FEE_PENDING(-1) を返す")
        void returnsPendingWhenChargeNull() throws StripeException {
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_fee_001");
            try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
                piStatic.when(() -> PaymentIntent.retrieve(
                                ArgumentMatchers.eq("pi_fee_001"),
                                ArgumentMatchers.any(com.stripe.param.PaymentIntentRetrieveParams.class),
                                ArgumentMatchers.isNull()))
                        .thenReturn(pi);

                long fee = provider.retrieveChargeProcessingFee("pi_fee_001");

                assertThat(fee).isEqualTo(StripePaymentProvider.PROCESSING_FEE_PENDING);
            }
        }

        @Test
        @DisplayName("retrieve が StripeException で失敗→症状を隠さず BusinessException(STRIPE_API_ERROR) で上申")
        void retrieveFailureThrows() {
            StripeException stripeError = new ApiException("retrieve 失敗", "req_2", "code", 500, null);
            try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
                piStatic.when(() -> PaymentIntent.retrieve(
                                ArgumentMatchers.eq("pi_fee_001"),
                                ArgumentMatchers.any(com.stripe.param.PaymentIntentRetrieveParams.class),
                                ArgumentMatchers.isNull()))
                        .thenThrow(stripeError);

                assertThatThrownBy(() -> provider.retrieveChargeProcessingFee("pi_fee_001"))
                        .isInstanceOf(BusinessException.class)
                        .extracting("errorCode")
                        .isEqualTo(ConnectPaymentErrorCode.STRIPE_API_ERROR);
            }
        }
    }

    /**
     * F20.1 残債1: {@code cancelBillingSubscriptionImmediately} の冪等スキップ検証。
     *
     * <p>GDPR purge の管理者手動 retry（{@code GdprPurgeRetryService} → {@code BillingPurgeEventListener
     * #retryPurge}）は「DB は解約済みだが Stripe 解約が未確認」な契約を毎回再スキャンして
     * {@code cancelImmediately} を呼び直す設計のため、Stripe 側で既に解約済みの subscription に対しても
     * 呼ばれ得る。Stripe の {@code subscription.cancel} は「既に canceled」に対して呼ぶと例外になるため、
     * 事前に状態を見て安全にスキップすることを検証する。</p>
     */
    @Nested
    @DisplayName("cancelBillingSubscriptionImmediately — 冪等スキップ（残債1: GDPR purge retry 対応）")
    class CancelBillingSubscriptionImmediately {

        @Test
        @DisplayName("既に canceled 済みなら Stripe へ cancel API を呼ばずスキップする（retry の二重解約防止）")
        void skipsWhenAlreadyCanceled() throws StripeException {
            Subscription retrieved = mock(Subscription.class);
            given(retrieved.getStatus()).willReturn("canceled");

            try (MockedStatic<Subscription> subStatic = mockStatic(Subscription.class)) {
                subStatic.when(() -> Subscription.retrieve("sub_already_canceled")).thenReturn(retrieved);

                provider.cancelBillingSubscriptionImmediately("sub_already_canceled", "idem-key-1");

                verify(retrieved, never()).cancel(
                        ArgumentMatchers.any(com.stripe.param.SubscriptionCancelParams.class),
                        ArgumentMatchers.any(com.stripe.net.RequestOptions.class));
            }
        }

        @Test
        @DisplayName("未解約（active 等）なら Stripe へ cancel API を呼ぶ")
        void cancelsWhenNotYetCanceled() throws StripeException {
            Subscription retrieved = mock(Subscription.class);
            given(retrieved.getStatus()).willReturn("active");
            Subscription canceled = mock(Subscription.class);
            given(retrieved.cancel(
                    ArgumentMatchers.any(com.stripe.param.SubscriptionCancelParams.class),
                    ArgumentMatchers.any(com.stripe.net.RequestOptions.class)))
                    .willReturn(canceled);

            try (MockedStatic<Subscription> subStatic = mockStatic(Subscription.class)) {
                subStatic.when(() -> Subscription.retrieve("sub_active_001")).thenReturn(retrieved);

                provider.cancelBillingSubscriptionImmediately("sub_active_001", "idem-key-2");

                verify(retrieved).cancel(
                        ArgumentMatchers.any(com.stripe.param.SubscriptionCancelParams.class),
                        ArgumentMatchers.any(com.stripe.net.RequestOptions.class));
            }
        }
    }
}
