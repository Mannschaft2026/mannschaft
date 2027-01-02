package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.ApprovedCharge;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.Quote;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.QuoteRequest;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.Status;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.TaxBehavior;
import com.stripe.model.Customer;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceItem;
import com.stripe.model.InvoiceItemCollection;
import com.stripe.model.PaymentMethod;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionCollection;
import com.stripe.net.RequestOptions;
import com.stripe.param.CustomerRetrieveParams;
import com.stripe.param.InvoiceItemListParams;
import com.stripe.param.SubscriptionCreateParams;
import com.stripe.param.SubscriptionListParams;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

class StripeHandoverFirstInvoiceGatewayTest {
    private static final Instant OLD_END = Instant.parse("2026-12-23T00:00:00Z");
    private static final Instant NEXT_START = Instant.parse("2027-01-23T00:00:00Z");
    private static final UUID REGISTRATION = new UUID(1L, 1L);
    private static final UUID APPROVAL = new UUID(2L, 2L);
    private static final UUID HANDOVER = new UUID(3L, 3L);
    private static final UUID CONTRACT = new UUID(4L, 4L);
    private static final QuoteRequest REQUEST = new QuoteRequest(REGISTRATION, "sub_old", "cus_dedicated",
            "pm_approved", "price_monthly", 3300L, 3300L, OLD_END, NEXT_START);
    private static final ApprovedCharge CHARGE = new ApprovedCharge(APPROVAL, HANDOVER, CONTRACT,
            new Quote(REQUEST, "prod_plan", Map.of("txr_vat", 300L)));
    private final StripeHandoverFirstInvoiceGateway gateway = new StripeHandoverFirstInvoiceGateway();

    @Test
    void Stripe送信は税込固定額と保存カードを指定して同じ請求内で確定する() {
        var params = StripeHandoverFirstInvoiceGateway.subscriptionParams(CHARGE);
        assertThat(params.getCustomer()).isEqualTo("cus_dedicated");
        assertThat(params.getDefaultPaymentMethod()).isEqualTo("pm_approved");
        assertThat(params.getOffSession()).isTrue();
        assertThat(params.getPaymentBehavior()).isEqualTo(SubscriptionCreateParams.PaymentBehavior.ERROR_IF_INCOMPLETE);
        assertThat(params.getCollectionMethod()).isEqualTo(SubscriptionCreateParams.CollectionMethod.CHARGE_AUTOMATICALLY);
        assertThat(params.getBackdateStartDate()).isEqualTo(OLD_END.getEpochSecond());
        assertThat(params.getBillingCycleAnchor()).isEqualTo(NEXT_START.getEpochSecond());
        assertThat(params.getProrationBehavior()).isEqualTo(SubscriptionCreateParams.ProrationBehavior.CREATE_PRORATIONS);
        assertThat(params.getTrialEnd()).isNull();
        assertThat(params.getAddInvoiceItems()).isNull();
        assertThat(params.getItems()).singleElement().satisfies(item -> {
            assertThat(item.getPrice()).isEqualTo("price_monthly");
            assertThat(item.getQuantity()).isEqualTo(1L);
        });
        assertThat(params.getDefaultTaxRates()).isEqualTo(List.of("txr_vat"));
        assertThat(params.getMetadata()).isEqualTo(Map.of("billingHandoverCardAttemptId", APPROVAL.toString(),
                "billingHandoverFirstInvoiceMode", "backdated-month",
                "handoverRequestId", HANDOVER.toString(), "billingContractId", CONTRACT.toString()));
    }

    @Test
    void 外税の初回請求には税抜額を持つStripe月額Priceと確認済み税率を渡す() {
        var request = new QuoteRequest(REGISTRATION, "sub_old", "cus_dedicated", "pm_approved",
                "price_monthly", 1100L, 1100L, OLD_END, NEXT_START);
        var quote = new Quote(request, "prod_plan", Map.of("txr_vat", 100L), TaxBehavior.EXCLUSIVE);
        var params = StripeHandoverFirstInvoiceGateway.subscriptionParams(
                new ApprovedCharge(APPROVAL, HANDOVER, CONTRACT, quote));

        assertThat(params.getAddInvoiceItems()).isNull();
        assertThat(params.getItems()).singleElement().satisfies(item ->
                assertThat(item.getPrice()).isEqualTo("price_monthly"));
        assertThat(params.getDefaultTaxRates()).isEqualTo(List.of("txr_vat"));
        assertThatThrownBy(() -> new Quote(request, "prod_plan", Map.of(), TaxBehavior.EXCLUSIVE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 既存の残高を持つ専用顧客は見積時点で拒否する() throws Exception {
        var customer = ownedCustomer(REGISTRATION);
        customer.setBalance(250L);
        var subscriptions = emptySubscriptions();
        try (var customers = mockStatic(Customer.class); var stripeSubscriptions = mockStatic(Subscription.class);
             var invoices = mockStatic(Invoice.class)) {
            customers.when(() -> Customer.retrieve(eq("cus_dedicated"), any(CustomerRetrieveParams.class), isNull()))
                    .thenReturn(customer);
            stripeSubscriptions.when(() -> Subscription.list(any(SubscriptionListParams.class)))
                    .thenReturn(subscriptions);
            stripeSubscriptions.when(() -> Subscription.retrieve("sub_old")).thenReturn(new Subscription());

            assertThatThrownBy(() -> gateway.prepareQuote(REQUEST)).isInstanceOf(BusinessException.class);
            invoices.verifyNoInteractions();
        }
    }

    @Test
    void Stripeが決済を繰り越すJPYの最低額未満はStripeへ送信しない() {
        var smallCharge = new QuoteRequest(REGISTRATION, "sub_old", "cus_dedicated", "pm_approved",
                "price_monthly", 49L, 49L, OLD_END, NEXT_START);
        try (var customers = mockStatic(Customer.class); var stripeSubscriptions = mockStatic(Subscription.class)) {
            assertThatThrownBy(() -> gateway.prepareQuote(smallCharge)).isInstanceOf(BusinessException.class);
            customers.verifyNoInteractions();
            stripeSubscriptions.verifyNoInteractions();
        }
    }

    @Test
    void 未確定明細がある専用顧客へ請求見積を出さない() throws Exception {
        var customer = ownedCustomer(REGISTRATION);
        customer.setBalance(0L);
        customer.setTaxExempt("none");
        var method = new PaymentMethod();
        method.setId("pm_approved");
        method.setCustomer("cus_dedicated");
        method.setType("card");
        method.setCard(new PaymentMethod.Card());
        var pending = new InvoiceItemCollection();
        pending.setHasMore(false);
        pending.setData(List.of(new InvoiceItem()));
        var subscriptions = emptySubscriptions();

        try (var customers = mockStatic(Customer.class); var stripeSubscriptions = mockStatic(Subscription.class);
             var methods = mockStatic(PaymentMethod.class); var items = mockStatic(InvoiceItem.class);
             var invoices = mockStatic(Invoice.class)) {
            customers.when(() -> Customer.retrieve(eq("cus_dedicated"), any(CustomerRetrieveParams.class), isNull()))
                    .thenReturn(customer);
            stripeSubscriptions.when(() -> Subscription.list(any(SubscriptionListParams.class)))
                    .thenReturn(subscriptions);
            stripeSubscriptions.when(() -> Subscription.retrieve("sub_old")).thenReturn(new Subscription());
            methods.when(() -> PaymentMethod.retrieve("pm_approved")).thenReturn(method);
            items.when(() -> InvoiceItem.list(any(InvoiceItemListParams.class))).thenReturn(pending);

            assertThatThrownBy(() -> gateway.prepareQuote(REQUEST)).isInstanceOf(BusinessException.class);
            invoices.verifyNoInteractions();
        }
    }

    @Test
    void 別の登録が所有するStripe顧客では決済の探索や送信を開始しない() throws Exception {
        var otherCustomer = ownedCustomer(new UUID(23L, 23L));
        var reservations = new AtomicInteger();
        try (var customers = mockStatic(Customer.class); var stripeSubscriptions = mockStatic(Subscription.class)) {
            customers.when(() -> Customer.retrieve(eq("cus_dedicated"), any(CustomerRetrieveParams.class), isNull()))
                    .thenReturn(otherCustomer);

            assertThat(gateway.collect(CHARGE, null, Clock.fixed(OLD_END.plusSeconds(1), ZoneOffset.UTC), () -> {
                reservations.incrementAndGet();
                return OLD_END.plusSeconds(1);
            }).status()).isEqualTo(Status.RECONCILIATION_REQUIRED);
            assertThat(reservations.get()).isZero();
            stripeSubscriptions.verifyNoInteractions();
        }
    }

    @Test
    void 読み取り専用照合と冪等保証期間後の決済では新規Stripe送信しない() throws Exception {
        var customer = ownedCustomer(REGISTRATION);
        var subscriptions = emptySubscriptions();
        try (var customers = mockStatic(Customer.class); var stripeSubscriptions = mockStatic(Subscription.class)) {
            customers.when(() -> Customer.retrieve(eq("cus_dedicated"), any(CustomerRetrieveParams.class), isNull()))
                    .thenReturn(customer);
            stripeSubscriptions.when(() -> Subscription.list(any(SubscriptionListParams.class)))
                    .thenReturn(subscriptions);
            stripeSubscriptions.when(() -> Subscription.retrieve("sub_old")).thenReturn(new Subscription());

            assertThat(gateway.reconcile(CHARGE, OLD_END, OLD_END.plusSeconds(1)).status())
                    .isEqualTo(Status.RECONCILIATION_REQUIRED);
            assertThat(gateway.collect(CHARGE, OLD_END, Clock.fixed(OLD_END.plusSeconds(23 * 3600), ZoneOffset.UTC), () -> {
                throw new AssertionError("期限切れでは送信を予約しない");
            }).status())
                    .isEqualTo(Status.RECONCILIATION_REQUIRED);
            assertThat(gateway.collect(CHARGE, null, Clock.fixed(OLD_END.plusSeconds(7 * 86400), ZoneOffset.UTC), () -> {
                throw new AssertionError("期限切れでは送信を予約しない");
            }).status())
                    .isEqualTo(Status.EXPIRED);
            stripeSubscriptions.verify(() -> Subscription.create(any(SubscriptionCreateParams.class),
                    any(RequestOptions.class)), never());
        }
    }

    @Test
    void 旧契約が解約済みでも実際に終わった秒が承認境界と違えば送信の根拠にしない() throws Exception {
        var old = new Subscription();
        old.setId("sub_old");
        old.setStatus("canceled");
        old.setCurrentPeriodEnd(OLD_END.getEpochSecond());
        old.setEndedAt(OLD_END.getEpochSecond() - 1);
        try (var stripe = mockStatic(Subscription.class)) {
            stripe.when(() -> Subscription.retrieve("sub_old")).thenReturn(old);
            assertThat(gateway.oldEndedAsApproved(REQUEST)).isFalse();

            old.setEndedAt(OLD_END.getEpochSecond());
            assertThat(gateway.oldEndedAsApproved(REQUEST)).isTrue();
        }
    }

    private static Customer ownedCustomer(UUID registrationId) {
        var customer = new Customer();
        customer.setId("cus_dedicated");
        customer.setMetadata(Map.of("billingHandoverCardAttemptId", registrationId.toString()));
        return customer;
    }

    private static SubscriptionCollection emptySubscriptions() {
        var subscriptions = mock(SubscriptionCollection.class);
        when(subscriptions.autoPagingIterable()).thenReturn(List.of());
        return subscriptions;
    }
}
