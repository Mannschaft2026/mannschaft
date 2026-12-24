package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingContractService;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 保存済みの初回入金と照合済み Schedule が揃ったときだけ既存の権利発行を使う。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutActivationService {
    private final BillingInvoiceJpaRepository invoices;
    private final BillingContractRepository contracts;
    private final BillingContractService billing;
    @Qualifier("wallClock") private final Clock clock;

    /** 呼出元は attempt 行をロック済みで、invoice/Schedule 更新と同一 DB 取引内。 */
    @Transactional(propagation = Propagation.MANDATORY)
    void activateIfReady(BillingCheckoutAttemptEntity a) {
        activate(a, null, false);
    }

    /** 開始時のStripe正本を照合済みのSchedule回収から、同じ取引でだけ呼ぶ。 */
    @Transactional(propagation = Propagation.MANDATORY)
    void activateRecoveredFirstPhase(BillingCheckoutAttemptEntity a, BillingCheckoutSubscriptionBindingService.Evidence started) {
        if (started == null) throw retry();
        activate(a, started, false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void activateRecoveredReleasedPhase(BillingCheckoutAttemptEntity a,
                                        BillingCheckoutSubscriptionBindingService.Evidence started) {
        if (started == null) throw retry();
        activate(a, started, true);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void restorePaidWindow(BillingCheckoutAttemptEntity a, BillingCheckoutReleasedScheduleEvidence.PaidWindow window) {
        billing.restoreApprovedCheckoutPaidWindow(a.getContractId(), a.getStripeSubscriptionRef(), window.start(), window.end());
    }

    private void activate(BillingCheckoutAttemptEntity a, BillingCheckoutSubscriptionBindingService.Evidence started,
                          boolean released) {
        if (a.getStatus() == BillingCheckoutAttemptStatus.ACTIVE || a.getInitialAmount() == null
                || a.getStatus() != BillingCheckoutAttemptStatus.SCHEDULED || blank(a.getStripeScheduleRef())) return;
        if (a.getInitialAmount() < 0) throw retry();
        boolean paid = a.getInitialAmount() > 0;
        if (paid && blank(a.getStripeInitialInvoiceRef())) return;
        if (!paid && a.getStripeInitialInvoiceRef() != null) throw retry();
        var invoice = paid ? invoices.findByPspInvoiceRef(a.getStripeInitialInvoiceRef()).orElse(null) : null;
        if (paid && invoice == null) return; // invoice と Schedule はいずれが先着してもよい。
        var contract = contracts.findByIdForUpdate(a.getContractId()).orElseThrow(this::retry);
        if (a.getStripeLivemode() == null || blank(a.getStripeSessionRef()) || blank(a.getStripeInitialIntentRef())
                || blank(a.getStripePaymentMethodRef()) || blank(a.getStripeCustomerRef()) || blank(a.getVerifiedCheckoutEventRef())
                || a.getNextStartAt() == null
                || (!paid && !a.getNextStartAt().isAfter(clock.instant()) && !isVerifiedSetupRecovery(a, started, released))
                || !Objects.equals(a.getStripeSessionRef(), contract.getStripeCheckoutSessionRef())
                || (paid && (!Objects.equals(a.getContractId(), invoice.getContractId())
                    || !Objects.equals(invoice.getBillingCustomerId(), contract.getBillingCustomerId())
                    || !Objects.equals(invoice.getScopeKind(), contract.getScopeKind()) || !Objects.equals(invoice.getScopeId(), contract.getScopeId())
                    || !"PAID".equals(invoice.getStatus()) || invoice.getPaidAt() == null || invoice.getPspSubscriptionRef() != null
                    || !"JPY".equalsIgnoreCase(invoice.getCurrency()) || !Objects.equals(invoice.getTotalAmount(), a.getInitialAmount())))
                || contract.getStatus() != ContractStatus.PENDING) throw retry();
        var periodEnd = LocalDateTime.ofInstant(a.getNextStartAt(), UserZoneLocalDateTimeParser.SERVER_ZONE);
        var result = billing.activateApprovedCheckout(a.getContractId(), a.getStripeCustomerRef(), periodEnd);
        if (result == null || result.status() != ContractStatus.ACTIVE || !Objects.equals(result.contractId(), a.getContractId())) throw retry();
        a.markActive(clock.instant());
    }
    private boolean isVerifiedSetupRecovery(BillingCheckoutAttemptEntity a, BillingCheckoutSubscriptionBindingService.Evidence started, boolean released) {
        Instant now = clock.instant();
        Instant firstPhaseEnd = a.getNextStartAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).plusMonths(1).toInstant();
        return started != null && a.getStripeInitialIntentRef().startsWith("seti_")
                && !blank(started.subscriptionId()) && started.metadata() != null
                && Objects.equals(a.getId().toString(), started.metadata().get("billingCheckoutAttemptId"))
                && Objects.equals(a.getContractId().toString(), started.metadata().get("billingContractId"))
                && Objects.equals(a.getStripeScheduleRef(), started.scheduleId())
                && Objects.equals(a.getStripeCustomerRef(), started.customer())
                && Objects.equals(a.getStripeCustomerRef(), started.paymentMethodCustomer())
                && Objects.equals(a.getStripePaymentMethodRef(), started.paymentMethod())
                && Objects.equals(a.getStripePriceRef(), started.price())
                && Objects.equals(a.getStripeLivemode(), started.livemode())
                && Objects.equals(a.getNextStartAt(), started.periodStart())
                && Objects.equals(firstPhaseEnd, started.periodEnd())
                && !now.isBefore(a.getNextStartAt()) && (released != now.isBefore(firstPhaseEnd));
    }

    private boolean blank(String s) { return s == null || s.isBlank(); }
    private StripeWebhookRetryableException retry() { return new StripeWebhookRetryableException("初回入金と契約の照合に失敗しました"); }
}
