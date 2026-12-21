package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingPayerHandoverActorOperations;
import com.mannschaft.app.billing.BillingPayerHandoverTxService;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.service.PaymentMethodService;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
class BillingHandoverAcceptanceApprovalService {
    private final BillingPayerHandoverActorOperations handovers;
    private final PaymentMethodService paymentMethods;
    private final PaymentApprovalService approvals;
    private final ObjectMapper mapper;

    record Prepared(UUID transactionId, EntitlementScopeKind scopeKind, Long scopeId, UUID handoverRequestId,
                    String productName, long amountNow, long monthlyAmount, String currency,
                    Instant firstChargeAt, boolean paymentMethodRegistered) { }

    private record Terms(BillingPayerHandoverTxService.AcceptanceTerms contract,
                         PaymentMethodService.SavedPaymentIdentity payer) {
        String paymentMethod() {
            return payer == null || payer.paymentMethodId() == null ? "" : payer.paymentMethodId();
        }
    }

    Prepared prepare(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        Terms terms = resolve(kind, scopeId, handoverId, actor);
        UUID transactionId = approvals.prepare(binding(kind, scopeId, handoverId, actor, terms));
        return new Prepared(transactionId, kind, scopeId, handoverId, terms.contract().productName(), 0L,
                terms.contract().monthlyJpy(), "JPY", terms.contract().firstChargeAt(), !terms.paymentMethod().isBlank());
    }

    PaymentApprovalStore.Binding binding(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                         PaymentApprovalActor actor) {
        return binding(kind, scopeId, handoverId, actor, resolve(kind, scopeId, handoverId, actor));
    }

    BillingPayerHandoverTxService.ApprovedAcceptance authorize(EntitlementScopeKind kind, Long scopeId,
            UUID handoverId, PaymentApprovalActor actor, UUID id) {
        if (id == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        Terms terms = resolve(kind, scopeId, handoverId, actor);
        return new BillingPayerHandoverTxService.ApprovedAcceptance(id,
                binding(kind, scopeId, handoverId, actor, terms), terms.contract(), terms.payer());
    }

    private Terms resolve(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        var contract = handovers.validateAcceptable(kind, scopeId, handoverId, actor.userId())
                .requireQuotedTerms();
        return new Terms(contract, paymentMethods.findSavedPaymentIdentity(actor.userId()).orElse(null));
    }

    private PaymentApprovalStore.Binding binding(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                                 PaymentApprovalActor actor, Terms terms) {
        try {
            return new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(),
                    "BILLING_PAYER_HANDOVER_ACCEPT", kind.name() + ":" + scopeId, handoverId.toString(),
                    terms.contract().monthlyJpy(), "JPY", mapper.writeValueAsString(terms),
                    terms.paymentMethod().isBlank() ? "STRIPE_CHECKOUT_NO_DEFAULT" : terms.paymentMethod());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("引継ぎの確認情報を作成できません", e);
        }
    }
}
