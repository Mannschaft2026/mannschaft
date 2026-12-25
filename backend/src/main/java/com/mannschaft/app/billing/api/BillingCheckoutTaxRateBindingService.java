package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Stripe 照会後に見積の所有・版・期限をロック下で再確認して税率 ID を固定する。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutTaxRateBindingService {
    private final BillingQuoteJpaRepository rows;
    @Qualifier("wallClock") private final Clock clock;

    @Transactional
    void bind(UUID quoteId, long actorId, long observedVersion, String taxRateId) {
        if (quoteId == null || taxRateId == null || taxRateId.isBlank()) throw required();
        var q = rows.findByIdForUpdate(quoteId).orElseThrow(this::required);
        if (!Objects.equals(q.getActorId(), actorId) || !Objects.equals(q.getVersion(), observedVersion)
                || q.getConsumedAt() != null || q.getExpiresAt() == null || !q.getExpiresAt().isAfter(clock.instant())) throw required();
        if (q.getStripeTaxRateRef() == null) {
            q.setStripeTaxRateRef(taxRateId);
            q.setVersion(Math.addExact(observedVersion, 1L));
        }
        else if (!q.getStripeTaxRateRef().equals(taxRateId)) throw required();
    }
    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
