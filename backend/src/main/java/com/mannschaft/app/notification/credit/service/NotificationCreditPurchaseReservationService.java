package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.error.NotificationCreditErrorCode;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Stripe Session 発行前に購入情報を耐久化する。 */
@Service
@RequiredArgsConstructor
public class NotificationCreditPurchaseReservationService {
    private final NotificationCreditPurchaseRepository purchaseRepository;

    /** Entity を扱う予約は通知クレジット内部に閉じ、外部APIへ公開しない。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    NotificationCreditPurchaseEntity reserve(NotificationCreditPurchaseEntity purchase) {
        return purchaseRepository.saveAndFlush(purchase);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    NotificationCreditPurchaseEntity reserveHosted(NotificationCreditPurchaseEntity purchase) {
        purchaseRepository.reserveHostedIfAbsent(purchase);
        NotificationCreditPurchaseEntity reserved = purchaseRepository.findByIdempotencyKey(purchase.getIdempotencyKey())
                .orElseThrow(() -> new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED));
        if (!reserved.getOrganizationId().equals(purchase.getOrganizationId())
                || !reserved.getPackageId().equals(purchase.getPackageId())
                || !reserved.getPurchasedByUserId().equals(purchase.getPurchasedByUserId())
                || !reserved.getCreditsGranted().equals(purchase.getCreditsGranted())
                || reserved.getPriceJpy().compareTo(purchase.getPriceJpy()) != 0
                || !purchase.getStripeCustomerRef().equals(reserved.getStripeCustomerRef())
                || reserved.getHostedCheckoutReturnUrl() == null) {
            throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
        }
        return reserved;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void recordHostedSession(Long purchaseId, String sessionId) {
        // Session だけを書き込み、同時に反映された Webhook の PAID を上書きしない。
        if (purchaseRepository.assignSessionIfCompatible(purchaseId, sessionId) != 1) {
            throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
        }
    }
}
