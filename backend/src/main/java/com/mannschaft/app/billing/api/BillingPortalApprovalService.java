package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.BusinessException;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Portal の操作者・権限・対象 Customer を毎回サーバーで確定する。 */
@Service
@RequiredArgsConstructor
class BillingPortalApprovalService {
    private final BillingCustomerPortalAccessGuard scopeGuard;
    private final BillingCustomerPortalCustomerRepository customers;
    private final PaymentApprovalService approvals;

    record Resolved(BillingCustomerPortalCustomer customer, PaymentApprovalStore.ActionBinding binding) { }
    record Prepared(UUID transactionId, EntitlementScopeKind scopeKind, Long scopeId, UUID customerId) { }

    Resolved resolve(PaymentApprovalActor actor, EntitlementScopeKind kind, Long scopeId) {
        if (kind == null || scopeId == null) throw new BusinessException(EntitlementErrorCode.INVALID_SCOPE_KIND);
        scopeGuard.check(actor.userId(), kind, scopeId);
        BillingCustomerPortalCustomer customer = customers.findActiveByScope(kind, scopeId)
                .filter(c -> c.stripeCustomerRef() != null && !c.stripeCustomerRef().isBlank())
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.MIGRATION_REQUIRED));
        var binding = new PaymentApprovalStore.ActionBinding(actor.userId().toString(), actor.sessionHash(),
                "BILLING_PORTAL_OPEN", kind.name() + ":" + scopeId, customer.id().toString(),
                customer.stripeCustomerRef());
        return new Resolved(customer, binding);
    }

    Prepared prepare(PaymentApprovalActor actor, EntitlementScopeKind kind, Long scopeId) {
        Resolved resolved = resolve(actor, kind, scopeId);
        return new Prepared(approvals.prepare(resolved.binding()), kind, scopeId, resolved.customer().id());
    }
}
