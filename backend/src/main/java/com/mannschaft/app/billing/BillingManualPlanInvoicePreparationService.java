package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.ManualPlanInvoiceTerms;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PreparedManualPlanInvoice;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** 操作の予約から差額請求の確定参照までを保存する。 */
@Service
public class BillingManualPlanInvoicePreparationService {
    private final BillingContractOperationRepository operations;
    private final BillingContractRepository contracts;
    private final ActiveBillingContractOperationPointerRepository pointers;
    private final BillingPlanCompensationStore attempts;
    private final StripePaymentProvider stripe;

    @Autowired
    public BillingManualPlanInvoicePreparationService(BillingContractOperationRepository operations,
            BillingContractRepository contracts, ActiveBillingContractOperationPointerRepository pointers,
            JdbcTemplate jdbc, StripePaymentProvider stripe) {
        this(operations, contracts, pointers, new BillingPlanCompensationStore(jdbc), stripe);
    }

    BillingManualPlanInvoicePreparationService(BillingContractOperationRepository operations,
            BillingContractRepository contracts, ActiveBillingContractOperationPointerRepository pointers,
            BillingPlanCompensationStore attempts, StripePaymentProvider stripe) {
        this.operations = operations;
        this.contracts = contracts;
        this.pointers = pointers;
        this.attempts = attempts;
        this.stripe = stripe;
    }

    /**
     * 呼出元で消費済みの承認を元の操作に記録し、事前にコミットされた予約だけを Stripe へ送る。
     * 結果不明の同じ予約を受けても起票し直さない。
     */
    public PreparedManualPlanInvoice prepare(long actorId, UUID approvalId, String approvedSnapshotHash,
            ManualPlanInvoiceTerms terms) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        UUID operationId = UUID.fromString(terms.operationId());
        requireActiveOperation(actorId, operationId, terms);
        var reservation = new BillingPlanCompensationStore.Reservation(terms.operationId(), approvalId.toString(),
                terms.contractId(), terms.customerRef(), terms.subscriptionRef(), terms.paymentMethodRef(),
                terms.amount(), terms.currency().toUpperCase(Locale.ROOT), approvedSnapshotHash);
        if (attempts.reserve(reservation) != BillingPlanCompensationStore.ReservationResult.CREATED) {
            throw conflict();
        }
        requireActiveOperation(actorId, operationId, terms);
        var invoice = stripe.prepareManualPlanInvoice(terms);
        if (attempts.bindFinalized(reservation, invoice.invoiceRef(), invoice.intentRef())
                != BillingPlanCompensationStore.ReservationResult.CREATED) {
            throw conflict();
        }
        return invoice;
    }

    private void requireActiveOperation(long actorId, UUID operationId, ManualPlanInvoiceTerms terms) {
        UUID contractId = UUID.fromString(terms.contractId());
        var operation = operations.findByIdAndDeletedAtIsNull(operationId)
                .filter(candidate -> candidate.getKind() == BillingOperationKind.PLAN_CHANGE
                        && candidate.isManualPlanInvoice()
                        && candidate.getStatus() == BillingOperationStatus.CALLING_STRIPE
                        && candidate.getActorKind() == BillingOperationActorKind.USER
                        && Objects.equals(candidate.getCreatedBy(), actorId)
                        && Objects.equals(candidate.getContractId(), contractId)
                        && Objects.equals(candidate.getStripeSubscriptionRef(), terms.subscriptionRef()))
                .orElseThrow(this::conflict);
        pointers.findById(contractId).filter(pointer -> operationId.equals(pointer.getOperationId()))
                .orElseThrow(this::conflict);
        contracts.findByIdAndDeletedAtIsNull(contractId)
                .filter(contract -> contract.getStatus() == ContractStatus.ACTIVE && contract.getCancelledAt() == null
                        && Objects.equals(contract.getBillingCustomerId(), operation.getBillingCustomerId())
                        && Objects.equals(contract.getPspCustomerRef(), terms.customerRef())
                        && Objects.equals(contract.getPspSubscriptionRef(), terms.subscriptionRef()))
                .orElseThrow(this::conflict);
    }

    private BusinessException conflict() {
        return new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
    }
}
