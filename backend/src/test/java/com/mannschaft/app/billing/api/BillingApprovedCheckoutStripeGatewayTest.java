package com.mannschaft.app.billing.api;

import com.stripe.model.Price;
import com.stripe.model.TaxRate;
import com.stripe.model.TaxRateCollection;
import com.stripe.model.Customer;
import com.stripe.model.Discount;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.SubscriptionScheduleCollection;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.SubscriptionScheduleListParams;
import com.stripe.param.TaxRateListParams;
import com.stripe.param.checkout.SessionCreateParams;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingApprovedCheckoutStripeGatewayTest {
    private final BillingApprovedCheckoutStripeGateway gateway = new BillingApprovedCheckoutStripeGateway(Clock.fixed(Instant.parse("2026-12-30T00:00:00Z"), ZoneOffset.UTC));
    private final UUID attempt = UUID.randomUUID(), contract = UUID.randomUUID();
    private BillingApprovedCheckoutStripeGateway.Terms terms(long initial) {
        return new BillingApprovedCheckoutStripeGateway.Terms(attempt, contract, UUID.fromString("00000000-0000-0000-0000-000000000001"),
                UUID.fromString("00000000-0000-0000-0000-000000000002"), "TEAM", 42, "cus_fixed", "price_fixed", "txr_fixed", "消費税", 1000,
                initial, 3300, "jpy", Instant.parse("2026-12-31T15:00:00Z"), Instant.parse("2026-12-30T15:00:00Z"), "プラン", "https://example.test/s", "https://example.test/c");
    }
    @Test
    void phaseに割引指定がなくてもCustomerが割引を継承させる場合は回収しない() throws Exception {
        var customer = new Customer();
        customer.setId("cus_fixed");
        customer.setLivemode(false);
        customer.setTaxExempt("none");
        try (var customers = mockStatic(Customer.class)) {
            customers.when(() -> Customer.retrieve("cus_fixed")).thenReturn(customer);
            gateway.verifyRecoveryCustomer("cus_fixed", false);

            customer.setDiscount(new Discount());
            assertThatThrownBy(() -> gateway.verifyRecoveryCustomer("cus_fixed", false))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"default","send_invoice","trial","discount","item_discount","pause","metered"})
    void 稼働中Subscriptionの実際の徴収条件をSDK実体で照合する(String condition) {
        var sub = new Subscription();
        sub.setCollectionMethod("charge_automatically");
        sub.setDiscounts(java.util.List.of());
        var item = new SubscriptionItem();
        item.setDiscounts(java.util.List.of());
        var price = new Price();
        price.setBillingScheme("per_unit");
        var recurring = new Price.Recurring();
        recurring.setUsageType("metered".equals(condition) ? "metered" : "licensed");
        price.setRecurring(recurring);
        item.setPrice(price);
        switch (condition) {
            case "send_invoice" -> sub.setCollectionMethod("send_invoice");
            case "trial" -> sub.setTrialEnd(1798761600L);
            case "discount" -> sub.setDiscount(new Discount());
            case "item_discount" -> item.setDiscounts(java.util.List.of("di_fixture"));
            case "pause" -> sub.setPauseCollection(new Subscription.PauseCollection());
            default -> { }
        }
        if ("default".equals(condition)) {
            BillingApprovedCheckoutStripeGateway.requireApprovedSubscriptionCollection(sub, item);
        } else {
            assertThatThrownBy(() -> BillingApprovedCheckoutStripeGateway.requireApprovedSubscriptionCollection(sub, item))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void Customerを固定してScheduleの最終ページまで読み取る() throws Exception {
        var first = new SubscriptionSchedule();
        first.setId("sched_first");
        var last = new SubscriptionSchedule();
        last.setId("sched_last");
        var firstPage = new SubscriptionScheduleCollection();
        firstPage.setData(java.util.List.of(first));
        firstPage.setHasMore(true);
        var lastPage = new SubscriptionScheduleCollection();
        lastPage.setData(java.util.List.of(last));
        lastPage.setHasMore(false);

        try (var schedules = mockStatic(SubscriptionSchedule.class)) {
            schedules.when(() -> SubscriptionSchedule.list(any(SubscriptionScheduleListParams.class)))
                    .thenAnswer(call -> {
                        SubscriptionScheduleListParams params = call.getArgument(0);
                        assertThat(params.getCustomer()).isEqualTo("cus_fixed");
                        assertThat(params.getLimit()).isEqualTo(100L);
                        if (params.getStartingAfter() == null) return firstPage;
                        assertThat(params.getStartingAfter()).isEqualTo("sched_first");
                        return lastPage;
                    });

            assertThat(gateway.listSchedules("cus_fixed")).containsExactly(first, last);
            schedules.verify(() -> SubscriptionSchedule.list(any(SubscriptionScheduleListParams.class)), times(2));
        }
    }

    @Test
    void 途中のページが空なのに後続がある場合は不完全なSchedule一覧を採用しない() {
        var page = new SubscriptionScheduleCollection();
        page.setHasMore(true);
        page.setData(java.util.List.of());
        try (var schedules = mockStatic(SubscriptionSchedule.class)) {
            schedules.when(() -> SubscriptionSchedule.list(any(SubscriptionScheduleListParams.class))).thenReturn(page);
            assertThatThrownBy(() -> gateway.listSchedules("cus_fixed")).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void 固定金額とmetadataを支払と継続予約へ送る() throws Exception {
        var price = mock(Price.class); var recurring = mock(Price.Recurring.class); var rate = mock(TaxRate.class);
        when(price.getActive()).thenReturn(true); when(price.getCurrency()).thenReturn("jpy");
        when(price.getUnitAmount()).thenReturn(3300L); when(price.getTaxBehavior()).thenReturn("unspecified");
        when(price.getRecurring()).thenReturn(recurring); when(recurring.getInterval()).thenReturn("month"); when(recurring.getIntervalCount()).thenReturn(1L);
        when(price.getLivemode()).thenReturn(false); when(rate.getLivemode()).thenReturn(false);
        when(rate.getActive()).thenReturn(true); when(rate.getInclusive()).thenReturn(true); when(rate.getPercentage()).thenReturn(BigDecimal.TEN); when(rate.getCountry()).thenReturn("JP"); when(rate.getDisplayName()).thenReturn("消費税");
        try (var prices = mockStatic(Price.class); var rates = mockStatic(TaxRate.class);
             var sessions = mockStatic(Session.class); var schedules = mockStatic(SubscriptionSchedule.class)) {
            prices.when(() -> Price.retrieve("price_fixed")).thenReturn(price); rates.when(() -> TaxRate.retrieve("txr_fixed")).thenReturn(rate);
            sessions.when(() -> Session.create(any(SessionCreateParams.class), any(RequestOptions.class))).thenReturn(mock(Session.class));
            schedules.when(() -> SubscriptionSchedule.create(any(SubscriptionScheduleCreateParams.class), any(RequestOptions.class))).thenReturn(mock(SubscriptionSchedule.class));
            gateway.createCheckout(terms(852));
            var p = ArgumentCaptor.forClass(SessionCreateParams.class); var opt = ArgumentCaptor.forClass(RequestOptions.class);
            sessions.verify(() -> Session.create(p.capture(), opt.capture()));
            assertThat(p.getValue().getMode()).isEqualTo(SessionCreateParams.Mode.PAYMENT);
            assertThat(p.getValue().getCustomer()).isEqualTo("cus_fixed");
            assertThat(p.getValue().getLineItems().get(0).getPriceData().getUnitAmount()).isEqualTo(852L);
            assertThat(p.getValue().getPaymentIntentData().getSetupFutureUsage()).isEqualTo(SessionCreateParams.PaymentIntentData.SetupFutureUsage.OFF_SESSION);
            assertThat(p.getValue().getInvoiceCreation().getInvoiceData().getMetadata()).containsEntry("billingCheckoutAttemptId", attempt.toString());
            assertThat(p.getValue().getMetadata()).containsEntry("scopeKind", "TEAM").containsEntry("scopeId", "42")
                    .containsEntry("billingApprovalId", "00000000-0000-0000-0000-000000000002");
            assertThat(opt.getValue().getIdempotencyKey()).contains(attempt.toString());
            gateway.createSchedule(terms(852), "pm_fixed", false, terms(852).nextStart());
            var schedule = ArgumentCaptor.forClass(SubscriptionScheduleCreateParams.class);
            schedules.verify(() -> SubscriptionSchedule.create(schedule.capture(), any(RequestOptions.class)));
            assertThat(schedule.getValue().getCustomer()).isEqualTo("cus_fixed");
            assertThat(schedule.getValue().getStartDate()).isEqualTo(terms(852).nextStart().getEpochSecond());
            assertThat(schedule.getValue().getPhases().get(0).getItems().get(0).getPrice()).isEqualTo("price_fixed");
            assertThat(schedule.getValue().getPhases().get(0).getItems().get(0).getTaxRates()).isEqualTo(java.util.List.of("txr_fixed"));

            var scheduleOptions = ArgumentCaptor.forClass(RequestOptions.class);
            gateway.createSchedule(terms(852), "pm_fixed", false, terms(852).nextStart());
            schedules.verify(() -> SubscriptionSchedule.create(any(SubscriptionScheduleCreateParams.class),
                    scheduleOptions.capture()), times(2));
            assertThat(scheduleOptions.getAllValues()).extracting(RequestOptions::getIdempotencyKey)
                    .containsExactly("billing-approved-schedule-" + attempt, "billing-approved-schedule-" + attempt);

            var clock = mock(Clock.class);
            Instant deadline = terms(852).nextStart();
            when(clock.instant()).thenReturn(deadline.minusSeconds(1), deadline);
            assertThatThrownBy(() -> new BillingApprovedCheckoutStripeGateway(clock)
                    .createSchedule(terms(852), "pm_fixed", false, deadline)).isInstanceOf(IllegalStateException.class);
            schedules.verify(() -> SubscriptionSchedule.create(any(SubscriptionScheduleCreateParams.class),
                    any(RequestOptions.class)), times(2));
        }
    }
    @Test void 初回ゼロは支払と請求書なしのsetup() throws Exception {
        var price = mock(Price.class); var recurring = mock(Price.Recurring.class); var rate = mock(TaxRate.class);
        when(price.getActive()).thenReturn(true); when(price.getCurrency()).thenReturn("jpy"); when(price.getUnitAmount()).thenReturn(3300L);
        when(price.getTaxBehavior()).thenReturn("inclusive"); when(price.getRecurring()).thenReturn(recurring);
        when(recurring.getInterval()).thenReturn("month"); when(recurring.getIntervalCount()).thenReturn(1L);
        when(rate.getActive()).thenReturn(true); when(rate.getInclusive()).thenReturn(true); when(rate.getPercentage()).thenReturn(BigDecimal.TEN); when(rate.getCountry()).thenReturn("JP"); when(rate.getDisplayName()).thenReturn("消費税");
        try (var prices = mockStatic(Price.class); var rates = mockStatic(TaxRate.class); var sessions = mockStatic(Session.class)) {
            prices.when(() -> Price.retrieve("price_fixed")).thenReturn(price); rates.when(() -> TaxRate.retrieve("txr_fixed")).thenReturn(rate);
            sessions.when(() -> Session.create(any(SessionCreateParams.class), any(RequestOptions.class))).thenReturn(mock(Session.class));
            gateway.createCheckout(terms(0));
            var p = ArgumentCaptor.forClass(SessionCreateParams.class);
            sessions.verify(() -> Session.create(p.capture(), any(RequestOptions.class)));
            assertThat(p.getValue().getMode()).isEqualTo(SessionCreateParams.Mode.SETUP);
            assertThat(p.getValue().getInvoiceCreation()).isNull(); assertThat(p.getValue().getLineItems()).isNull();
            assertThat(p.getValue().getSetupIntentData().getMetadata()).containsEntry("billingContractId", contract.toString());
        }
    }

    @Test void 継続金額が変わればStripe起票しない() throws Exception {
        var price = mock(Price.class); var rate = mock(TaxRate.class);
        when(price.getActive()).thenReturn(true); when(price.getCurrency()).thenReturn("jpy");
        when(price.getUnitAmount()).thenReturn(3301L);
        try (var prices = mockStatic(Price.class); var rates = mockStatic(TaxRate.class); var sessions = mockStatic(Session.class)) {
            prices.when(() -> Price.retrieve("price_fixed")).thenReturn(price); rates.when(() -> TaxRate.retrieve("txr_fixed")).thenReturn(rate);
            assertThatThrownBy(() -> gateway.createCheckout(terms(852))).isInstanceOf(IllegalStateException.class);
            sessions.verifyNoInteractions();
        }
    }

    @Test void 税率候補が一意のときだけ採用する() throws Exception {
        var first = mock(TaxRateCollection.class); var second = mock(TaxRateCollection.class);
        var tax = mock(TaxRate.class); var duplicate = mock(TaxRate.class);
        when(tax.getId()).thenReturn("txr_one"); when(tax.getActive()).thenReturn(true);
        when(tax.getInclusive()).thenReturn(true); when(tax.getCountry()).thenReturn("JP");
        when(tax.getDisplayName()).thenReturn("消費税"); when(tax.getPercentage()).thenReturn(BigDecimal.TEN);
        when(duplicate.getId()).thenReturn("txr_two"); when(duplicate.getActive()).thenReturn(true);
        when(duplicate.getInclusive()).thenReturn(true); when(duplicate.getCountry()).thenReturn("JP");
        when(duplicate.getDisplayName()).thenReturn("消費税"); when(duplicate.getPercentage()).thenReturn(BigDecimal.TEN);
        when(first.getData()).thenReturn(java.util.List.of(tax)); when(first.getHasMore()).thenReturn(true);
        when(second.getData()).thenReturn(java.util.List.of(duplicate)); when(second.getHasMore()).thenReturn(false);
        try (var rates = mockStatic(TaxRate.class)) {
            rates.when(() -> TaxRate.list(any(TaxRateListParams.class))).thenReturn(first, second);
            assertThatThrownBy(() -> gateway.resolveUniqueTaxRate("消費税", 1000)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void 税率が一つなら採用しゼロなら拒否する() throws Exception {
        var page = mock(TaxRateCollection.class); var tax = mock(TaxRate.class);
        when(tax.getId()).thenReturn("txr_one"); when(tax.getActive()).thenReturn(true);
        when(tax.getInclusive()).thenReturn(true); when(tax.getCountry()).thenReturn("JP");
        when(tax.getDisplayName()).thenReturn("消費税"); when(tax.getPercentage()).thenReturn(BigDecimal.TEN);
        when(page.getData()).thenReturn(java.util.List.of(tax)); when(page.getHasMore()).thenReturn(false);
        try (var rates = mockStatic(TaxRate.class)) {
            rates.when(() -> TaxRate.list(any(TaxRateListParams.class))).thenReturn(page);
            assertThat(gateway.resolveUniqueTaxRate("消費税", 1000)).isEqualTo("txr_one");
            assertThatThrownBy(() -> gateway.resolveUniqueTaxRate("別の税", 1000)).isInstanceOf(IllegalStateException.class);
        }
    }
}
