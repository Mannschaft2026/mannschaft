package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.ActiveBillingContractOperationPointerRepository;
import com.mannschaft.app.billing.BillingContractOperationRepository;
import com.mannschaft.app.billing.BillingOperationKind;
import com.mannschaft.app.billing.BillingPaymentGateway;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.CancelResumeQuote;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 承認内容は認可済み契約と Stripe の実見積からサーバーで確定する。 */
@Service
@RequiredArgsConstructor
public class BillingCancelResumeApprovalService {
    private final BillingContractCancelApplicationService cancel;
    private final BillingContractRepository contracts;
    private final ActiveBillingContractOperationPointerRepository pointers;
    private final BillingContractOperationRepository operations;
    private final BillingPaymentGateway gateway;
    private final PaymentApprovalService approvals;

    record Resolved(ActionBinding binding, CancelResumeQuote quote) { }
    record Prepared(UUID transactionId, Long version, CancelResumeQuote quote, String approvalContext) { }

    Resolved resolve(PaymentApprovalActor actor, UUID contractId, long version, String key) {
        var scope = cancel.authorize(actor.userId(), contractId);
        var contract = contracts.findByIdAndDeletedAtIsNull(contractId).orElseThrow(this::required);
        if (key == null || key.isBlank() || key.length() > 36 || contract.getVersion() == null
                || contract.getVersion() != version || contract.getCancelledAt() == null
                || contract.getPspCustomerRef() == null || contract.getPspSubscriptionRef() == null) {
            throw required();
        }
        var quote = gateway.previewCancelResume(contract.getPspSubscriptionRef(), contract.getPspCustomerRef());
        if (quote == null) throw required();
        String scopeName = scope.scopeKind().name() + ":" + scope.scopeId();
        String details = contractId + "\n" + version + "\n" + contract.getCancelledAt() + "\n"
                + contract.getCurrentPeriodEnd() + "\n" + quote;
        return new Resolved(new ActionBinding(actor.userId().toString(), actor.sessionHash(),
                "BILLING_CANCEL_RESUME", scopeName, key, details), quote);
    }

    Prepared prepare(PaymentApprovalActor actor, UUID contractId, long version, String key) {
        var resolved = resolve(actor, contractId, version, key);
        return new Prepared(approvals.prepare(resolved.binding()), version, resolved.quote(), resolved.binding().contents());
    }

    ActionBinding bindingForRequest(PaymentApprovalActor actor, UUID contractId, String key, String context) {
        if (key == null || key.isBlank() || key.length() > 36 || context == null || context.isBlank()) throw required();
        var scope = cancel.authorize(actor.userId(), contractId);
        return new ActionBinding(actor.userId().toString(), actor.sessionHash(), "BILLING_CANCEL_RESUME",
                scope.scopeKind().name() + ":" + scope.scopeId(), key, context);
    }

    void consume(PaymentApprovalActor actor, UUID contractId, long version, String key, UUID id, String context) {
        if (id == null) throw required();
        approvals.consume(id, requireCurrentQuote(actor, contractId, version, key, context));
    }

    ActionBinding requireCurrentQuote(PaymentApprovalActor actor, UUID contractId, long version, String key,
            String context) {
        ActionBinding supplied = bindingForRequest(actor, contractId, key, context);
        if (!supplied.equals(resolve(actor, contractId, version, key).binding())) throw required();
        return supplied;
    }

    void requireConsumed(PaymentApprovalActor actor, UUID contractId, String key, UUID id, String context) {
        if (id == null) throw required();
        approvals.requireConsumed(id, bindingForRequest(actor, contractId, key, context));
    }

    void requireMatchingReservation(PaymentApprovalActor actor, UUID contractId, String requestHash) {
        var pointer = pointers.findById(contractId).orElse(null);
        if (pointer == null) return;
        var operation = operations.findByIdAndDeletedAtIsNull(pointer.getOperationId()).orElseThrow(this::required);
        if (operation.getKind() == BillingOperationKind.RESUME
                && (!java.util.Objects.equals(operation.getCreatedBy(), actor.userId())
                    || !java.util.Objects.equals(operation.getRequestHash(), requestHash))) throw required();
    }

    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
