package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PaidPlanSwitchTerms;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Objects;
import java.util.UUID;

/** 署名済み入金に対応するプラン切替と、切替不能時の全額返金を確定する。 */
@Service
public class BillingManualPlanInvoiceSettlementService {
    private final BillingContractOperationSagaService operations;
    private final BillingContractChangeRepository changes;
    private final BillingContractRepository contracts;
    private final BillingPriceBandVersionRepository prices;
    private final BillingPlanChangeConfirmationService confirmation;
    private final BillingPlanCompensationStore attempts;
    private final StripePaymentProvider stripe;
    private final TransactionTemplate transaction;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @Autowired
    public BillingManualPlanInvoiceSettlementService(BillingContractOperationSagaService operations,
            BillingContractChangeRepository changes, BillingContractRepository contracts,
            BillingPriceBandVersionRepository prices, BillingPlanChangeConfirmationService confirmation,
            JdbcTemplate jdbc, StripePaymentProvider stripe, PlatformTransactionManager manager,
            ApplicationEventPublisher events, Clock clock) {
        this(operations, changes, contracts, prices, confirmation, new BillingPlanCompensationStore(jdbc), stripe,
                manager, events, clock);
    }

    BillingManualPlanInvoiceSettlementService(BillingContractOperationSagaService operations,
            BillingContractChangeRepository changes, BillingContractRepository contracts,
            BillingPriceBandVersionRepository prices, BillingPlanChangeConfirmationService confirmation,
            BillingPlanCompensationStore attempts, StripePaymentProvider stripe, PlatformTransactionManager manager,
            ApplicationEventPublisher events, Clock clock) {
        this.operations = operations;
        this.changes = changes;
        this.contracts = contracts;
        this.prices = prices;
        this.confirmation = confirmation;
        this.attempts = attempts;
        this.stripe = stripe;
        this.transaction = new TransactionTemplate(manager);
        this.events = events;
        this.clock = clock;
    }

    public enum Result { APPLIED, REFUNDED, AWAITING_RESULT }

    public record PaidInvoice(UUID operationId, String invoiceRef, String intentRef, String approvedSnapshotHash) {}

    public Result reconcile(PaidInvoice invoice, PaidPlanSwitchTerms terms) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var reservation = requirePaidOperation(invoice, terms);
        var state = attempts.read(terms.operationId());
        if ("SWITCH_APPLIED".equals(state.state())) return Result.APPLIED;
        if ("REFUNDED".equals(state.state())) return Result.REFUNDED;
        if ("REFUND_CALLING".equals(state.state())) {
            if (!refundKey(invoice).equals(state.refundKey())) throw conflict();
            return stripe.findManualPlanInvoiceRefund(refundTerms(invoice, reservation))
                    .map(refund -> confirmRefund(invoice, reservation, refund)).orElse(Result.AWAITING_RESULT);
        }
        if ("SWITCH_IMPOSSIBLE".equals(state.state())) return refund(invoice, reservation);

        String switchKey = "billing-plan-switch:" + terms.operationId();
        if (!switchKey.equals(terms.idempotencyKey())) throw conflict();
        boolean firstAttempt = attempts.startSwitch(terms.operationId(), switchKey);
        if (!firstAttempt && (!switchKey.equals(state.switchKey())
                || !("SWITCH_CALLING".equals(state.state()) || "SWITCH_UNKNOWN".equals(state.state())))) {
            return Result.AWAITING_RESULT;
        }
        var result = stripe.switchPaidPlanWithoutProration(terms, firstAttempt);
        return switch (result) {
            case SWITCHED -> {
                boolean applied = confirmation.confirmManualPaid(
                        invoice.operationId(), invoice.invoiceRef(), invoice.intentRef(), switchKey, attempts);
                yield applied || "SWITCH_APPLIED".equals(attempts.read(terms.operationId()).state())
                        ? Result.APPLIED : Result.AWAITING_RESULT;
            }
            case IMPOSSIBLE -> {
                if (firstAttempt && attempts.switchUnknown(terms.operationId(), switchKey)
                        && attempts.switchImpossible(terms.operationId(), switchKey)) {
                    yield refund(invoice, reservation);
                }
                yield Result.AWAITING_RESULT;
            }
            case UNKNOWN -> {
                if (firstAttempt) attempts.switchUnknown(terms.operationId(), switchKey);
                yield Result.AWAITING_RESULT;
            }
        };
    }

    private BillingPlanCompensationStore.Reservation requirePaidOperation(PaidInvoice invoice, PaidPlanSwitchTerms terms) {
        UUID operationId = invoice.operationId();
        String id = operationId.toString();
        if (!id.equals(terms.operationId()) || !operations.isManualPlanInvoice(operationId)) throw conflict();
        var reservation = attempts.readReservation(id);
        if (!Objects.equals(reservation.priceSnapshotHash(), invoice.approvedSnapshotHash())
                || !Objects.equals(reservation.customer(), terms.customerRef())
                || !Objects.equals(reservation.subscription(), terms.subscriptionRef())
                || attempts.findOwnedInvoice(invoice.invoiceRef(), reservation.customer(), invoice.intentRef())
                        .filter(owned -> operationId.equals(owned.operationId())).isEmpty()
                || attempts.read(id).paidEvent() == null) throw conflict();

        var change = changes.findByOperationIdAndDeletedAtIsNull(operationId).orElseThrow(this::conflict);
        if (!change.getContractId().toString().equals(reservation.contract())
                || !Objects.equals(change.getStripeSubscriptionRef(), reservation.subscription())) throw conflict();
        contracts.findByIdAndDeletedAtIsNull(change.getContractId())
                .filter(contract -> Objects.equals(contract.getPspCustomerRef(), reservation.customer())
                        && Objects.equals(contract.getPspSubscriptionRef(), reservation.subscription()))
                .orElseThrow(this::conflict);
        prices.findByIdAndDeletedAtIsNull(change.getFromPriceBandVersionId())
                .filter(price -> Objects.equals(price.getStripePriceRef(), terms.oldPriceRef())).orElseThrow(this::conflict);
        prices.findByIdAndDeletedAtIsNull(change.getToPriceBandVersionId())
                .filter(price -> Objects.equals(price.getStripePriceRef(), terms.newPriceRef())).orElseThrow(this::conflict);
        return reservation;
    }

    private Result refund(PaidInvoice invoice, BillingPlanCompensationStore.Reservation reservation) {
        String id = invoice.operationId().toString();
        if (!attempts.startRefund(id, refundKey(invoice))) return Result.AWAITING_RESULT;
        var refund = stripe.refundManualPlanInvoice(refundTerms(invoice, reservation), refundKey(invoice));
        return confirmRefund(invoice, reservation, refund);
    }

    private String refundKey(PaidInvoice invoice) {
        return "plan-invoice:" + invoice.operationId() + ":refund";
    }

    private StripePaymentProvider.ManualPlanRefundTerms refundTerms(PaidInvoice invoice,
            BillingPlanCompensationStore.Reservation reservation) {
        return new StripePaymentProvider.ManualPlanRefundTerms(invoice.operationId().toString(), invoice.invoiceRef(),
                invoice.intentRef(), reservation.customer(), reservation.paymentMethod(), reservation.amount(), reservation.currency());
    }

    private Result confirmRefund(PaidInvoice invoice, BillingPlanCompensationStore.Reservation reservation,
            StripePaymentProvider.ManualPlanInvoiceRefund refund) {
        if (refund == null || !"succeeded".equals(refund.status()) || !Objects.equals(refund.intentRef(), invoice.intentRef())
                || refund.amount() != reservation.amount() || !reservation.currency().equalsIgnoreCase(refund.currency())) {
            return Result.AWAITING_RESULT;
        }
        return transaction.execute(status -> {
            if (!attempts.refundConfirmed(invoice.operationId().toString(), refundKey(invoice), refund.refundRef(),
                    refund.intentRef(), refund.amount(), reservation.currency())) return Result.AWAITING_RESULT;
            var change = changes.findByOperationIdAndDeletedAtIsNull(invoice.operationId()).orElseThrow(this::conflict);
            confirmation.confirmFailed(change, "MANUAL_PLAN_CHANGE_FULLY_REFUNDED");
            events.publishEvent(new BillingManualPlanRefundedEvent(
                    invoice.operationId(), change.getOrganizationId(), clock.instant()));
            return Result.REFUNDED;
        });
    }

    private BusinessException conflict() {
        return new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
    }
}
