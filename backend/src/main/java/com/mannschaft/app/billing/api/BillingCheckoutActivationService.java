package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingContractService;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import java.time.Clock;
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
                || a.getNextStartAt() == null || (!paid && !a.getNextStartAt().isAfter(clock.instant()))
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
    private boolean blank(String s) { return s == null || s.isBlank(); }
    private StripeWebhookRetryableException retry() { return new StripeWebhookRetryableException("初回入金と契約の照合に失敗しました"); }
}
