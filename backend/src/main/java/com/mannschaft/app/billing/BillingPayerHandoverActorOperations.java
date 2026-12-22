package com.mannschaft.app.billing;

import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.UserOperationAdmission.ConnectionBudget;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.AcceptTransition;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.AcceptValidation;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.ApprovedAcceptance;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.ResumeContext;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.RevertAdvance;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.payment.api.SavedPaymentIdentityLock;
import com.mannschaft.app.payment.service.PaymentMethodService.SavedPaymentIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

/** auth、必要な場合の payment、Billing の順に同期の独立TXを組み立てる。 */
@Service
@RequiredArgsConstructor
public class BillingPayerHandoverActorOperations {

    private final BillingPayerHandoverTxService handovers;
    private final UserOperationGuard userOperations;
    private final SavedPaymentIdentityLock paymentIdentities;

    /** auth がユーザー行を保持する同期コールバック内だけで生成する。 */
    static final class LockedActor {
        private final Long id;

        private LockedActor(Long id) {
            this.id = id;
        }

        Long id() {
            return id;
        }
    }

    public AcceptValidation validateAcceptable(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor) {
        handovers.requireHandoverScope(kind, scopeId, id);
        return withActor(actor, locked -> handovers.validateAcceptable(kind, scopeId, id, locked));
    }

    <T> T withCardRegistrationActor(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor,
                                    Function<LockedActor, T> operation) {
        handovers.requireHandoverScope(kind, scopeId, id);
        return withHandoverActor(actor, operation);
    }

    <T> T withHandoverActor(Long actor, Function<LockedActor, T> operation) {
        return withActor(actor, operation);
    }

    UUID validateCardRegistration(EntitlementScopeKind kind, Long scopeId, UUID id, LockedActor actor) {
        AcceptValidation validation = handovers.validateAcceptable(kind, scopeId, id, actor);
        if (validation.status() != PayerHandoverStatus.REQUESTED
                && validation.status() != PayerHandoverStatus.REQUIRES_PAYMENT_METHOD) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ACCEPTABLE);
        }
        return validation.requireQuotedTerms().oldContractId();
    }

    AcceptTransition transitionToAccepted(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor) {
        return transitionToAccepted(kind, scopeId, id, actor, null);
    }

    AcceptTransition transitionToAccepted(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor,
                                          ApprovedAcceptance approval) {
        handovers.requireHandoverScope(kind, scopeId, id);
        return withAcceptanceActor(actor, approval, (locked, payer) ->
                handovers.transitionToAccepted(kind, scopeId, id, locked, approval, payer));
    }

    void transitionToRequiresPaymentMethod(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor) {
        transitionToRequiresPaymentMethod(kind, scopeId, id, actor, null);
    }

    void transitionToRequiresPaymentMethod(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor,
                                           ApprovedAcceptance approval) {
        handovers.requireHandoverScope(kind, scopeId, id);
        withAcceptanceActor(actor, approval, (locked, payer) -> {
            handovers.transitionToRequiresPaymentMethod(kind, scopeId, id, locked, approval, payer);
            return null;
        });
    }

    public ResumeContext loadResumeContext(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor) {
        handovers.requireHandoverScope(kind, scopeId, id);
        return withActor(actor, locked -> handovers.loadResumeContext(kind, scopeId, id, locked));
    }

    void resumeToSwitching(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor) {
        withActor(actor, locked -> {
            handovers.resumeToSwitching(kind, scopeId, id, locked);
            return null;
        });
    }

    boolean reserveManualFailure(EntitlementScopeKind kind, Long scopeId, UUID id, Long actor) {
        return withActor(actor, locked -> handovers.reserveManualFailure(kind, scopeId, id, locked));
    }

    public ResumeContext reserveApprovedReversion(EntitlementScopeKind kind, Long scopeId, UUID id,
                                         BillingHandoverRevertApproval approval) {
        handovers.requireHandoverScope(kind, scopeId, id);
        return withActor(approval.actor().userId(),
                locked -> handovers.reserveApprovedReversion(kind, scopeId, id, locked, approval));
    }

    public boolean advanceUnsentReversion(UUID id, UUID approvalId, boolean requiresReapproval) {
        var pending = handovers.loadPendingReversion(id, approvalId).orElse(null);
        if (pending == null) return false;
        Long approver = pending.approver();
        if (requiresReapproval || approver == null) {
            var result = handovers.advanceUnsentReversion(id, approvalId, approver, null);
            return requiresReapproval && result == RevertAdvance.REAPPROVAL_REQUIRED;
        }
        try {
            return userOperations.withActiveUsers(List.of(approver), ConnectionBudget.TWO,
                    () -> handovers.advanceUnsentReversion(id, approvalId, approver, new LockedActor(approver)))
                    == RevertAdvance.DISPATCH_RESERVED;
        } catch (BusinessException failure) {
            if (failure.getErrorCode() != UserOperationErrorCode.NOT_ALLOWED) throw failure;
            handovers.advanceUnsentReversion(id, approvalId, approver, null);
            return false;
        }
    }

    private <T> T withActor(Long actor, Function<LockedActor, T> operation) {
        if (actor == null) throw new BusinessException(CommonErrorCode.COMMON_002);
        try {
            return userOperations.withActiveUsers(List.of(actor), ConnectionBudget.TWO,
                    () -> operation.apply(new LockedActor(actor)));
        } catch (BusinessException failure) {
            if (failure.getErrorCode() == UserOperationErrorCode.NOT_ALLOWED) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            throw failure;
        }
    }

    /** 現役の利用者と同じ所有者の Stripe Customer を決済処理が終わるまで固定する。 */
    <T> T withPaymentActor(Long actor, BiFunction<LockedActor, SavedPaymentIdentity, T> operation) {
        return userOperations.withActiveUsers(List.of(actor), ConnectionBudget.THREE,
                () -> paymentIdentities.withSavedPaymentIdentity(actor,
                        payer -> operation.apply(new LockedActor(actor), payer.orElse(null))));
    }

    private <T> T withAcceptanceActor(Long actor, ApprovedAcceptance approval,
                                      BiFunction<LockedActor, SavedPaymentIdentity, T> operation) {
        if (actor == null) throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR);
        try {
            if (approval == null) {
                return userOperations.withActiveUsers(List.of(actor), ConnectionBudget.TWO,
                        () -> operation.apply(new LockedActor(actor), null));
            }
            return withPaymentActor(actor, operation);
        } catch (BusinessException failure) {
            if (failure.getErrorCode() == UserOperationErrorCode.NOT_ALLOWED) {
                throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR);
            }
            throw failure;
        }
    }
}
