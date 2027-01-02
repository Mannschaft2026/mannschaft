package com.mannschaft.app.billing;

import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.AvailableCard;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.Prepared;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.Preview;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.SetupChallenge;
import com.mannschaft.app.billing.BillingPayerHandoverActorOperations.LockedActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.payment.service.PaymentMethodService.SavedPaymentIdentity;
import java.util.UUID;
import java.util.function.BiFunction;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 契約カード変更の公開入口。利用者・保存カード・請求契約の順に固定する。 */
@Service
@RequiredArgsConstructor
public class BillingContractPaymentMethodService {
    private final BillingPayerHandoverActorOperations actorOperations;
    private final BillingContractPaymentMethodTransaction transaction;

    public Preview preview(PaymentApprovalActor actor, UUID contractId) {
        return withActor(actor, (locked, payer) -> transaction.preview(actor, locked, payer, contractId));
    }

    public SetupChallenge startSetup(PaymentApprovalActor actor, UUID contractId, UUID registrationId) {
        return withActor(actor, (locked, payer) -> transaction.startSetup(actor, locked, payer, contractId, registrationId));
    }

    public AvailableCard confirmSetup(PaymentApprovalActor actor, UUID contractId, UUID registrationId,
                                      String setupIntentId) {
        return withActor(actor, (locked, payer) ->
                transaction.confirmSetup(actor, locked, payer, contractId, registrationId, setupIntentId));
    }

    public Prepared prepare(PaymentApprovalActor actor, UUID contractId, String cardId) {
        return withActor(actor, (locked, payer) -> transaction.prepare(actor, locked, payer, contractId, cardId));
    }

    public ActionBinding challenge(PaymentApprovalActor actor, UUID contractId, String cardId, String context) {
        return withActor(actor, (locked, payer) -> transaction.challenge(actor, locked, payer, contractId, cardId, context));
    }

    public Preview apply(PaymentApprovalActor actor, UUID contractId, String cardId, UUID approvalId, String context) {
        return withActor(actor, (locked, payer) ->
                transaction.apply(actor, locked, payer, contractId, cardId, approvalId, context));
    }

    private <T> T withActor(PaymentApprovalActor actor, BiFunction<LockedActor, SavedPaymentIdentity, T> action) {
        try {
            return actorOperations.withPaymentActor(actor.userId(), action);
        } catch (BusinessException failure) {
            if (failure.getErrorCode() == UserOperationErrorCode.NOT_ALLOWED) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            throw failure;
        }
    }
}
