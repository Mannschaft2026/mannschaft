package com.mannschaft.app.billing.api;

import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentMethod;
import com.stripe.model.SubscriptionSchedule;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 検証済み初回証拠から将来の Schedule だけを作り、契約や請求書を直接進めない。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutScheduleFlow {
    private final BillingCheckoutAttemptTransactionService transactions;
    private final BillingApprovedCheckoutStripeGateway stripe;

    void schedule(UUID attemptId) {
        try {
            var d = transactions.beginSchedule(attemptId);
            if (d == null) return; // 既に schedule を保存済みの重複通知。
            var t = d.terms();
            verifyMethod(stripe.retrievePaymentMethod(d.paymentMethod()), d);
            String id = d.existingSchedule();
            if (id == null) {
                SubscriptionSchedule created = stripe.createSchedule(t, d.paymentMethod(), d.livemode());
                if (created == null || blank(created.getId())) throw retry();
                id = created.getId();
            }
            SubscriptionSchedule schedule = stripe.retrieveSchedule(id);
            if (schedule == null || !Objects.equals(id, schedule.getId()) || !"not_started".equals(schedule.getStatus())
                    || schedule.getSubscription() != null || !Objects.equals(d.livemode(), schedule.getLivemode())
                    || !Objects.equals(t.customer(), schedule.getCustomer())
                    || !Objects.equals(BillingApprovedCheckoutStripeGateway.metadataOf(t), schedule.getMetadata())
                    || schedule.getPhases() == null || schedule.getPhases().size() != 1) throw retry();
            var phase = schedule.getPhases().get(0);
            if (phase == null || !Objects.equals(t.nextStart().getEpochSecond(), phase.getStartDate())
                    || !Objects.equals(d.paymentMethod(), phase.getDefaultPaymentMethod())
                    || !Objects.equals(BillingApprovedCheckoutStripeGateway.metadataOf(t), phase.getMetadata())
                    || phase.getItems() == null || phase.getItems().size() != 1) throw retry();
            var item = phase.getItems().get(0);
            if (item == null || !Objects.equals(t.price(), item.getPrice()) || !Objects.equals(1L, item.getQuantity())
                    || item.getTaxRates() == null || item.getTaxRates().size() != 1
                    || item.getTaxRates().get(0) == null || !Objects.equals(t.taxRate(), item.getTaxRates().get(0).getId())) throw retry();
            stripe.verifyScheduleTerms(t, d.livemode());
            verifyMethod(stripe.retrievePaymentMethod(d.paymentMethod()), d);
            transactions.acceptVerifiedSchedule(attemptId, new BillingCheckoutAttemptTransactionService.VerifiedScheduleEvidence(
                    id, schedule.getStatus(), schedule.getCustomer(), phase.getDefaultPaymentMethod(), item.getPrice(), true,
                    t.currency(), t.monthlyAmount(), "month", Instant.ofEpochSecond(phase.getStartDate()), t.taxRate(),
                    d.livemode(), schedule.getSubscription(), schedule.getMetadata()));
        } catch (StripeWebhookRetryableException e) {
            throw e;
        } catch (StripeException | RuntimeException e) {
            throw new StripeWebhookRetryableException("継続 Schedule の正本を確定できません", e);
        }
    }
    private void verifyMethod(PaymentMethod method, BillingCheckoutAttemptTransactionService.ScheduleDispatch d) {
        if (method == null || !Objects.equals(d.paymentMethod(), method.getId())
                || !Objects.equals(d.terms().customer(), method.getCustomer())
                || !Objects.equals(d.livemode(), method.getLivemode())) throw retry();
    }
    private boolean blank(String s) { return s == null || s.isBlank(); }
    private StripeWebhookRetryableException retry() { return new StripeWebhookRetryableException("継続 Schedule の照合に失敗しました"); }
}
