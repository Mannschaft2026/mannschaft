package com.mannschaft.app.billing.api;

import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.stripe.model.PaymentMethod;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.TaxRate;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingCheckoutScheduleFlowTest {
    @Test void 同じ試行のSchedule正本だけを保存し不一致なら保留する() throws Exception {
        var tx = mock(BillingCheckoutAttemptTransactionService.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var flow = new BillingCheckoutScheduleFlow(tx, gateway, mock(BillingCheckoutSubscriptionWebhookDispatcher.class),
                mock(BillingCheckoutReleasedScheduleEvidence.class), mock(BillingCheckoutActorOperations.class));
        UUID attempt = UUID.randomUUID(), contract = UUID.randomUUID(), quote = UUID.randomUUID(), approval = UUID.randomUUID();
        var terms = new BillingApprovedCheckoutStripeGateway.Terms(attempt, contract, quote, approval, "TEAM", 42,
                "cus_fixed", "price_fixed", "txr_fixed", "消費税", 1000, 852, 3300, "JPY",
                Instant.parse("2027-01-31T15:00:00Z"), Instant.parse("2027-01-30T15:00:00Z"), "プラン", null, null);
        var d = new BillingCheckoutAttemptTransactionService.ScheduleDispatch(terms, "pm_fixed", false, null, terms.nextStart());
        when(tx.beginSchedule(attempt)).thenReturn(d);
        var pm = mock(PaymentMethod.class); when(gateway.retrievePaymentMethod("pm_fixed")).thenReturn(pm);
        when(pm.getId()).thenReturn("pm_fixed"); when(pm.getCustomer()).thenReturn("cus_fixed"); when(pm.getLivemode()).thenReturn(false);
        var created = mock(SubscriptionSchedule.class); var actual = mock(SubscriptionSchedule.class);
        when(gateway.createSchedule(terms, "pm_fixed", false, terms.nextStart())).thenReturn(created); when(created.getId()).thenReturn("sched_fixed");
        when(gateway.retrieveSchedule("sched_fixed")).thenReturn(actual);
        when(actual.getId()).thenReturn("sched_fixed"); when(actual.getStatus()).thenReturn("not_started");
        var defaults = new SubscriptionSchedule.DefaultSettings();
        defaults.setCollectionMethod("charge_automatically");
        when(actual.getDefaultSettings()).thenReturn(defaults);
        when(actual.getCustomer()).thenReturn("cus_fixed"); when(actual.getLivemode()).thenReturn(false);
        when(actual.getMetadata()).thenReturn(BillingApprovedCheckoutStripeGateway.metadataOf(terms));
        var phase = new SubscriptionSchedule.Phase();
        phase.setStartDate(terms.nextStart().getEpochSecond());
        phase.setDefaultPaymentMethod("pm_fixed");
        phase.setMetadata(BillingApprovedCheckoutStripeGateway.metadataOf(terms));
        var item = new SubscriptionSchedule.Phase.Item();
        item.setPrice("price_fixed");
        item.setQuantity(1L);
        var tax = new TaxRate();
        tax.setId("txr_fixed");
        item.setTaxRates(List.of(tax));
        phase.setItems(List.of(item));
        when(actual.getPhases()).thenReturn(List.of(phase));
        flow.schedule(attempt);
        var evidence = ArgumentCaptor.forClass(BillingCheckoutAttemptTransactionService.VerifiedScheduleEvidence.class);
        verify(tx).acceptVerifiedSchedule(eq(attempt), evidence.capture());
        assertThat(evidence.getValue().subscriptionId()).isNull();
        item.setPrice("price_other");
        assertThatThrownBy(() -> flow.schedule(attempt)).isInstanceOf(RuntimeException.class);
        verify(tx, times(1)).acceptVerifiedSchedule(any(), any());
    }
    @Test
    void 作成の応答が不明な試行で候補がなければStripe作成を再実行しない() throws Exception {
        var tx = mock(BillingCheckoutAttemptTransactionService.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var flow = new BillingCheckoutScheduleFlow(tx, gateway, mock(BillingCheckoutSubscriptionWebhookDispatcher.class),
                mock(BillingCheckoutReleasedScheduleEvidence.class), mock(BillingCheckoutActorOperations.class));
        var terms = recoveryTerms();
        when(tx.beginSchedule(terms.attemptId())).thenReturn(
                new BillingCheckoutAttemptTransactionService.ScheduleDispatch(terms, "pm_fixed", false, null, null));
        when(gateway.listSchedules("cus_fixed")).thenReturn(List.of());

        assertThatThrownBy(() -> flow.schedule(terms.attemptId())).isInstanceOf(StripeWebhookRetryableException.class);

        verify(gateway, never()).createSchedule(any(), any(), anyBoolean(), any());
        verify(tx, never()).acceptRecoveredSchedule(any(), any(), any());
    }

    @Test
    void 同じ試行の候補が複数なら別属性や別状態でも回収しない() throws Exception {
        var tx = mock(BillingCheckoutAttemptTransactionService.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var flow = new BillingCheckoutScheduleFlow(tx, gateway, mock(BillingCheckoutSubscriptionWebhookDispatcher.class),
                mock(BillingCheckoutReleasedScheduleEvidence.class), mock(BillingCheckoutActorOperations.class));
        var terms = recoveryTerms();
        when(tx.beginSchedule(terms.attemptId())).thenReturn(
                new BillingCheckoutAttemptTransactionService.ScheduleDispatch(terms, "pm_fixed", false, null, null));
        var first = mock(SubscriptionSchedule.class);
        var second = mock(SubscriptionSchedule.class);
        when(first.getMetadata()).thenReturn(BillingApprovedCheckoutStripeGateway.metadataOf(terms));
        when(second.getMetadata()).thenReturn(Map.of("billingCheckoutAttemptId", terms.attemptId().toString()));
        when(gateway.listSchedules("cus_fixed")).thenReturn(List.of(first, second));

        assertThatThrownBy(() -> flow.schedule(terms.attemptId())).isInstanceOf(StripeWebhookRetryableException.class);

        verify(gateway, never()).retrieveSchedule(any());
        verify(gateway, never()).createSchedule(any(), any(), anyBoolean(), any());
        verify(tx, never()).acceptRecoveredSchedule(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not_started", "active", "released", "completed", "wrong_customer", "send_invoice",
            "inherited_send_invoice", "extra_invoice_item", "discount", "item_discount", "trial", "automatic_tax", "missing_defaults"})
    void 同一候補の状態と照合済み証拠に従って再作成せず回収する(String status) throws Exception {
        var tx = mock(BillingCheckoutAttemptTransactionService.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var verifier = mock(BillingCheckoutSubscriptionWebhookDispatcher.class);
        var releasedVerifier = mock(BillingCheckoutReleasedScheduleEvidence.class);
        var actorOperations = mock(BillingCheckoutActorOperations.class);
        var flow = new BillingCheckoutScheduleFlow(tx, gateway, verifier, releasedVerifier, actorOperations);
        var terms = recoveryTerms();
        var metadata = BillingApprovedCheckoutStripeGateway.metadataOf(terms);
        var start = terms.nextStart();
        var end = Instant.parse("2027-02-28T15:00:00Z");
        boolean active = "active".equals(status);
        boolean released = "released".equals(status);
        boolean verified = active || released || "not_started".equals(status);
        var schedule = new SubscriptionSchedule();
        schedule.setId("sched_existing");
        schedule.setStatus(active || released || "completed".equals(status) ? status : "not_started");
        schedule.setCustomer("wrong_customer".equals(status) ? "cus_other" : "cus_fixed");
        schedule.setLivemode(false);
        schedule.setEndBehavior("release");
        schedule.setMetadata(metadata);
        if (!"missing_defaults".equals(status)) {
            var defaults = new SubscriptionSchedule.DefaultSettings();
            if ("inherited_send_invoice".equals(status)) defaults.setCollectionMethod("send_invoice");
            schedule.setDefaultSettings(defaults);
        }
        if (active) schedule.setSubscription("sub_fixed");
        if (released) {
            schedule.setReleasedSubscription("sub_fixed");
            schedule.setReleasedAt(end.getEpochSecond());
        }
        var phase = new SubscriptionSchedule.Phase();
        phase.setStartDate(start.getEpochSecond());
        phase.setEndDate(end.getEpochSecond());
        phase.setDefaultPaymentMethod("pm_fixed");
        phase.setMetadata(metadata);
        phase.setAddInvoiceItems(List.of());
        if ("send_invoice".equals(status)) phase.setCollectionMethod("send_invoice");
        if ("extra_invoice_item".equals(status)) phase.setAddInvoiceItems(List.of(new SubscriptionSchedule.Phase.AddInvoiceItem()));
        if ("discount".equals(status)) phase.setDiscounts(List.of(new SubscriptionSchedule.Phase.Discount()));
        if ("trial".equals(status)) phase.setTrialEnd(end.getEpochSecond());
        if ("automatic_tax".equals(status)) {
            var automaticTax = new SubscriptionSchedule.Phase.AutomaticTax();
            automaticTax.setEnabled(true);
            phase.setAutomaticTax(automaticTax);
        }
        var item = new SubscriptionSchedule.Phase.Item();
        item.setPrice("price_fixed");
        item.setQuantity(1L);
        if ("item_discount".equals(status)) item.setDiscounts(List.of(new SubscriptionSchedule.Phase.Item.Discount()));
        var tax = new TaxRate();
        tax.setId("txr_fixed");
        item.setTaxRates(List.of(tax));
        phase.setItems(List.of(item));
        schedule.setPhases(List.of(phase));
        var method = new PaymentMethod();
        method.setId("pm_fixed");
        method.setCustomer("cus_fixed");
        method.setLivemode(false);
        var dispatch = new BillingCheckoutAttemptTransactionService.ScheduleDispatch(terms, "pm_fixed", false, null, null);
        when(tx.beginSchedule(terms.attemptId())).thenReturn(dispatch);
        when(gateway.listSchedules("cus_fixed")).thenReturn(List.of(schedule));
        when(gateway.retrieveSchedule("sched_existing")).thenReturn(schedule);

        when(gateway.retrievePaymentMethod("pm_fixed")).thenReturn(method);
        if (verified) {
            var binding = new BillingCheckoutSubscriptionBindingService.Evidence("sub_fixed", "sched_existing",
                    "cus_fixed", "pm_fixed", "cus_fixed", "price_fixed", "jpy", 3300, "month", 1L,
                    "txr_fixed", start, end, false, metadata);
            if (active) when(verifier.verifyStartedSubscription("sub_fixed", false, metadata, true)).thenReturn(binding);

            var proof = new BillingCheckoutReleasedScheduleEvidence.Released(binding,
                    new BillingCheckoutReleasedScheduleEvidence.PaidWindow(end, end.plusSeconds(31L * 86400L)));
            if (released) when(releasedVerifier.verify(dispatch, "sched_existing", "sub_fixed", end.getEpochSecond(), null)).thenReturn(proof);

            flow.schedule(terms.attemptId());

            if (released) {
                verify(actorOperations).acceptReleasedSchedule(eq(terms.attemptId()), any(), eq(proof));
                verify(tx, never()).acceptRecoveredSchedule(any(), any(), any());
            } else {
                verify(tx).acceptRecoveredSchedule(eq(terms.attemptId()), any(), eq(active ? binding : null));
            }
        } else {
            assertThatThrownBy(() -> flow.schedule(terms.attemptId())).isInstanceOf(StripeWebhookRetryableException.class);
            verify(tx, never()).acceptRecoveredSchedule(any(), any(), any());
        }
        verify(gateway, never()).createSchedule(any(), any(), anyBoolean(), any());
    }

    private BillingApprovedCheckoutStripeGateway.Terms recoveryTerms() {
        return new BillingApprovedCheckoutStripeGateway.Terms(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "TEAM", 42, "cus_fixed", "price_fixed", "txr_fixed", "消費税", 1000,
                852, 3300, "JPY", Instant.parse("2027-01-31T15:00:00Z"), Instant.parse("2027-01-30T15:00:00Z"),
                "プラン", null, null);
    }

    @Test void 現行入金から予約作成を送らない() {
        var tx = mock(BillingCheckoutAttemptTransactionService.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var terms = recoveryTerms();
        when(tx.beginSchedule(terms.attemptId())).thenReturn(
                new BillingCheckoutAttemptTransactionService.ScheduleDispatch(
                        terms, "pm_fixed", false, null, terms.expiresAt()));
        var flow = new BillingCheckoutScheduleFlow(tx, gateway, mock(BillingCheckoutSubscriptionWebhookDispatcher.class),
                mock(BillingCheckoutReleasedScheduleEvidence.class), mock(BillingCheckoutActorOperations.class));

        assertThatThrownBy(() -> flow.recoverFromPaidRenewal(terms.attemptId(), "sub_fixed", "in_paid"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(gateway);
    }

    @Test void 確定済みの重複イベントは再起票しない() {
        var tx = mock(BillingCheckoutAttemptTransactionService.class); var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        UUID attempt = UUID.randomUUID();
        new BillingCheckoutScheduleFlow(tx, gateway, mock(BillingCheckoutSubscriptionWebhookDispatcher.class),
                mock(BillingCheckoutReleasedScheduleEvidence.class), mock(BillingCheckoutActorOperations.class)).schedule(attempt);
        verifyNoInteractions(gateway);
    }
}
