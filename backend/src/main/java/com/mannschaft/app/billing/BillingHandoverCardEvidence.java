package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.billing.BillingHandoverCardRegistration.RegisteredCard;
import com.mannschaft.app.common.paging.PageRequests;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/** Billing確定処理に渡す、対象・支払者・専用顧客・カードの照合結果。 */
@Component
class BillingHandoverCardEvidence {
    private final BillingHandoverCardSetupRepository setups;
    private final Clock clock;

    BillingHandoverCardEvidence(BillingHandoverCardSetupRepository setups, @Qualifier("wallClock") Clock clock) {
        this.setups = setups;
        this.clock = clock;
    }

    /** 呼び出し元が現在の利用者と引継要求を照合した後に使う。承諾の確定時は利用者行ロックが必須。 */
    Optional<RegisteredCard> findConfirmed(UUID handoverId, PaymentApprovalActor actor) {
        return setups.findConfirmed(handoverId, actor.userId(), actor.sessionHash(), clock.instant(), PageRequests.of(0, 1))
                .stream().findFirst().map(BillingHandoverCardEvidence::registered);
    }

    /** 確定済みの初回請求を再認証するために、契約側に保存した参照で当初カードを照合する。 */
    Optional<RegisteredCard> findAccepted(UUID handoverId, Long payerId, UUID registrationId,
                                          String customerId, String paymentMethodId) {
        if (registrationId == null || customerId == null || paymentMethodId == null) return Optional.empty();
        return setups.findByApprovalId(registrationId).filter(setup -> setup.getConfirmedAt() != null
                && handoverId.equals(setup.getHandoverId()) && payerId.equals(setup.getUserId())
                && customerId.equals(setup.getStripeCustomerId()) && paymentMethodId.equals(setup.getPaymentMethodId()))
                .map(BillingHandoverCardEvidence::registered);
    }

    static RegisteredCard registered(BillingHandoverCardSetupEntity setup) {
        return new RegisteredCard(setup.getApprovalId(), setup.getStripeCustomerId(), setup.getPaymentMethodId(),
                setup.getBrand(), setup.getLast4());
    }
}
