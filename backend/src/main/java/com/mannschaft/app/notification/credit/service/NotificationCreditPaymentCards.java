package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.notification.credit.entity.SavedCardEntity;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class NotificationCreditPaymentCards {
    private final SavedCardRepository cards;
    private final AccessControlService access;

    SavedCardEntity requireAvailable(Long organizationId, UUID cardId, boolean lock) {
        Optional<SavedCardEntity> card = lock
                ? cards.findForPayment(cardId, organizationId)
                : cards.findByIdAndOrganizationId(cardId, organizationId);
        return card.filter(SavedCardEntity::isUsable)
                .filter(value -> value.getOwnerId() == null
                        || access.isAdmin(value.getOwnerId(), organizationId, "ORGANIZATION"))
                .orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_002));
    }
}
