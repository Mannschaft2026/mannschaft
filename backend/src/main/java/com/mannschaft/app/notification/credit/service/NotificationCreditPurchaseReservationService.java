package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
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
}
