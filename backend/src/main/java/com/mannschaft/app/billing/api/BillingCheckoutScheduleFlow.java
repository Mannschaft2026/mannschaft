package com.mannschaft.app.billing.api;

import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentMethod;
import com.stripe.model.SubscriptionSchedule;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 検証済み初回証拠から Schedule を作成し、冪等再送期限の経過後は Stripe の既存結果を照合する。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutScheduleFlow {
    private final BillingCheckoutAttemptTransactionService transactions;
    private final BillingApprovedCheckoutStripeGateway stripe;
    private final BillingCheckoutSubscriptionWebhookDispatcher subscriptionVerifier;
    private final BillingCheckoutReleasedScheduleEvidence releasedVerifier;
    private final BillingCheckoutActorOperations actorOperations;

    private record PaidRenewal(String subscriptionId, String invoiceId) { }

    void schedule(UUID attemptId) {
        schedule(attemptId, null);
    }

    void recoverFromPaidRenewal(UUID attemptId, String subscriptionId, String invoiceId) {
        schedule(attemptId, new PaidRenewal(subscriptionId, invoiceId));
    }

    private void schedule(UUID attemptId, PaidRenewal renewal) {
        try {
            var d = transactions.beginSchedule(attemptId);
            if (d == null) return; // 既に schedule を保存済みの重複通知。
            var t = d.terms();
            String id;
            if (d.recoverOnly()) {
                id = findExistingSchedule(d);
            } else {
                if (renewal != null) throw retry(); // 請求イベントからは Stripe への作成を行わない。
                verifyMethod(stripe.retrievePaymentMethod(d.paymentMethod()), d);
                SubscriptionSchedule created = stripe.createSchedule(t, d.paymentMethod(), d.livemode(), d.postBefore());
                if (created == null || blank(created.getId())) throw retry();
                id = created.getId();
            }
            SubscriptionSchedule schedule = stripe.retrieveSchedule(id);
            boolean released = d.recoverOnly() && schedule != null && "released".equals(schedule.getStatus());
            boolean started = d.recoverOnly() && schedule != null && "active".equals(schedule.getStatus());
            if (schedule == null || !Objects.equals(id, schedule.getId())
                    || (!started && !released && (!"not_started".equals(schedule.getStatus()) || schedule.getSubscription() != null))
                    || (started && blank(schedule.getSubscription()))
                    || (released && (schedule.getSubscription() != null || blank(schedule.getReleasedSubscription())))
                    || (d.recoverOnly() && !"release".equals(schedule.getEndBehavior()))
                    || !Objects.equals(d.livemode(), schedule.getLivemode())
                    || !Objects.equals(t.customer(), schedule.getCustomer())
                    || !Objects.equals(BillingApprovedCheckoutStripeGateway.metadataOf(t), schedule.getMetadata())
                    || schedule.getPhases() == null || schedule.getPhases().size() != 1) throw retry();
            if (renewal != null && (!released || !renewal.subscriptionId().equals(schedule.getReleasedSubscription()))) {
                throw retry();
            }
            var phase = schedule.getPhases().get(0);
            long phaseEnd = t.nextStart().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).plusMonths(1).toEpochSecond();
            if (phase == null || !Objects.equals(t.nextStart().getEpochSecond(), phase.getStartDate())
                    || (d.recoverOnly() && !Objects.equals(phaseEnd, phase.getEndDate()))
                    || !Objects.equals(d.paymentMethod(), phase.getDefaultPaymentMethod())
                    || !Objects.equals(BillingApprovedCheckoutStripeGateway.metadataOf(t), phase.getMetadata())
                    || phase.getItems() == null || phase.getItems().size() != 1) throw retry();
            var item = phase.getItems().get(0);
            if (item == null || !Objects.equals(t.price(), item.getPrice()) || !Objects.equals(1L, item.getQuantity())
                    || item.getTaxRates() == null || item.getTaxRates().size() != 1
                    || item.getTaxRates().get(0) == null || !Objects.equals(t.taxRate(), item.getTaxRates().get(0).getId())) throw retry();
            BillingApprovedCheckoutStripeGateway.requireApprovedScheduleCollection(schedule, phase, item);
            if (d.recoverOnly()) {
                stripe.verifyRecoveryCustomer(t.customer(), d.livemode());
            }
            stripe.verifyScheduleTerms(t, d.livemode());
            verifyMethod(stripe.retrievePaymentMethod(d.paymentMethod()), d);
            var evidence = new BillingCheckoutAttemptTransactionService.VerifiedScheduleEvidence(
                    id, schedule.getStatus(), schedule.getCustomer(), phase.getDefaultPaymentMethod(), item.getPrice(), true,
                    t.currency(), t.monthlyAmount(), "month", Instant.ofEpochSecond(phase.getStartDate()), t.taxRate(),
                    d.livemode(), released ? schedule.getReleasedSubscription() : schedule.getSubscription(), schedule.getMetadata());
            if (released) {
                var proof = releasedVerifier.verify(d, id, schedule.getReleasedSubscription(), schedule.getReleasedAt(),
                        renewal == null ? null : renewal.invoiceId());
                actorOperations.acceptReleasedSchedule(attemptId, evidence, proof);
            } else if (d.recoverOnly()) {
                var subscription = started
                        ? subscriptionVerifier.verifyStartedSubscription(schedule.getSubscription(), d.livemode(), schedule.getMetadata(), true)
                        : null;
                transactions.acceptRecoveredSchedule(attemptId, evidence, subscription);
            } else {
                transactions.acceptVerifiedSchedule(attemptId, evidence);
            }
        } catch (StripeWebhookRetryableException e) {
            throw e;
        } catch (StripeException | RuntimeException e) {
            throw new StripeWebhookRetryableException("継続 Schedule の正本を確定できません", e);
        }
    }
    private String findExistingSchedule(BillingCheckoutAttemptTransactionService.ScheduleDispatch dispatch) throws StripeException {
        String attemptId = dispatch.terms().attemptId().toString();
        var candidates = stripe.listSchedules(dispatch.terms().customer()).stream()
                .filter(schedule -> schedule.getMetadata() != null
                        && attemptId.equals(schedule.getMetadata().get("billingCheckoutAttemptId")))
                .toList();
        if (candidates.size() != 1) throw retry();
        String id = candidates.getFirst().getId();
        if (blank(id) || (dispatch.existingSchedule() != null && !dispatch.existingSchedule().equals(id))) throw retry();
        return id;
    }

    private void verifyMethod(PaymentMethod method, BillingCheckoutAttemptTransactionService.ScheduleDispatch d) {
        if (method == null || !Objects.equals(d.paymentMethod(), method.getId())
                || !Objects.equals(d.terms().customer(), method.getCustomer())
                || !Objects.equals(d.livemode(), method.getLivemode())) throw retry();
    }
    private boolean blank(String s) { return s == null || s.isBlank(); }
    private StripeWebhookRetryableException retry() { return new StripeWebhookRetryableException("継続 Schedule の照合に失敗しました"); }
}
