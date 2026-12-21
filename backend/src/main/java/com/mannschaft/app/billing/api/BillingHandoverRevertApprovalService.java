package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ApprovalBinding;
import com.mannschaft.app.billing.BillingHandoverRevertApproval;
import com.mannschaft.app.billing.BillingPaymentGateway;
import com.mannschaft.app.billing.BillingPayerHandoverActorOperations;
import com.mannschaft.app.billing.BillingPayerHandoverTxService;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
class BillingHandoverRevertApprovalService {
    private final BillingPayerHandoverTxService handovers;
    private final BillingPayerHandoverActorOperations actorOperations;
    private final BillingPaymentGateway gateway;
    private final PaymentApprovalService approvals;
    private final Clock clock;

    record Prepared(UUID transactionId,
                    @Schema(description = "今回の請求額。旧契約継続の確定時には請求しない") long amountNow,
                    long nextAmount, String currency, Instant nextChargeAt,
                    @Schema(description = "確認時点の既定カード。次回はStripeの請求時点の実効既定カードを使用する")
                    String cardBrand, String cardLast4) { }

    Prepared prepare(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        var resolved = resolve(kind, scopeId, handoverId, actor, null);
        var quote = resolved.quote();
        UUID id = approvals.prepare(resolved.binding(kind, scopeId, handoverId));
        return new Prepared(id, 0L, quote.amountDue(), quote.currency(), resolved.nextChargeAt(),
                quote.cardBrand(), quote.cardLast4());
    }

    ApprovalBinding binding(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        return resolve(kind, scopeId, handoverId, actor, null).binding(kind, scopeId, handoverId);
    }

    BillingHandoverRevertApproval requireApproval(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                                 PaymentApprovalActor actor, UUID id) {
        if (id == null) {
            actorOperations.loadResumeContext(kind, scopeId, handoverId, actor.userId());
            throw BillingHandoverRevertApproval.required();
        }
        return resolve(kind, scopeId, handoverId, actor, id);
    }

    private BillingHandoverRevertApproval resolve(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                                  PaymentApprovalActor actor, UUID id) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var context = handovers.loadRevertContext(kind, scopeId, handoverId, actor.userId());
        var subscription = gateway.retrieveSubscription(context.subscriptionRef());
        if (subscription == null || !context.subscriptionRef().equals(subscription.subscriptionRef())
                || !subscription.cancelAtPeriodEnd() || subscription.currentPeriodEnd() == null
                || !subscription.currentPeriodEnd().isAfter(clock.instant())) {
            throw BillingHandoverRevertApproval.required();
        }
        var quote = gateway.previewCancelResume(context.subscriptionRef(), context.customerRef());
        if (quote == null || quote.amountDue() == null || quote.amountDue() < 0 || quote.currency() == null
                || quote.currency().isBlank() || quote.paymentMethodId() == null || quote.paymentMethodId().isBlank()
                || !context.subscriptionRef().equals(quote.subscriptionId())
                || !context.customerRef().equals(quote.customerId())) {
            throw BillingHandoverRevertApproval.required();
        }
        return new BillingHandoverRevertApproval(id, actor, context, quote, subscription.currentPeriodEnd());
    }
}
