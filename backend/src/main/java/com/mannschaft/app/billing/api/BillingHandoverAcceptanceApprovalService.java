package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingHandoverFirstPayment;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.PayerHandoverAcceptResponse;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
class BillingHandoverAcceptanceApprovalService {
    private final BillingHandoverFirstPayment firstPayment;
    private final PaymentApprovalService approvals;

    record Prepared(UUID transactionId, EntitlementScopeKind scopeKind, Long scopeId, UUID handoverRequestId,
                    String productName, long amountNow, long monthlyAmount, String currency,
                    Instant firstChargeAt, boolean paymentMethodRegistered, String cardBrand, String cardLast4,
                    long initialTaxAmount, Instant nextPeriodStart) { }

    record State(String paymentPhase, Instant graceExpiresAt) { }

    Prepared prepare(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        var terms = firstPayment.prepare(kind, scopeId, handoverId, actor);
        UUID transactionId = approvals.prepare(terms.binding());
        return new Prepared(transactionId, kind, scopeId, handoverId, terms.productName(), terms.firstAmount(),
                terms.monthlyAmount(), "JPY", terms.firstChargeAt(), true, terms.cardBrand(), terms.cardLast4(),
                terms.initialTaxAmount(), terms.nextPeriodStart());
    }

    PaymentApprovalStore.Binding binding(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                         PaymentApprovalActor actor) {
        return firstPayment.prepare(kind, scopeId, handoverId, actor).binding();
    }

    PayerHandoverAcceptResponse accept(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                       PaymentApprovalActor actor, UUID approvalId) {
        var state = firstPayment.accept(kind, scopeId, handoverId, actor, approvalId);
        return PayerHandoverAcceptResponse.builder()
                .handoverRequestId(state.handoverRequestId().toString())
                .status(state.status().name())
                .newContractId(state.newContractId() == null ? null : state.newContractId().toString())
                .paymentPhase(state.paymentPhase()).build();
    }

    State state(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        var state = firstPayment.state(kind, scopeId, handoverId, actor);
        return new State(state.paymentPhase(), state.graceExpiresAt());
    }
}
