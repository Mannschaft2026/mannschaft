package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentRequest;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentResponse;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.organization.service.OrganizationService;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class NotificationCreditPaymentIntents {
    private final NotificationCreditApprovalService approvals;
    private final NotificationCreditPurchaseRepository purchases;
    private final NotificationCreditPaymentIntentExecution execution;
    private final NotificationCreditPaymentMode mode;
    private final ExtendedScopeGate gate;
    private final AccessControlService access;
    private final OrganizationService organizations;

    public record Configuration(boolean enabled, boolean savedCardRegistrationEnabled) {}

    public Configuration configuration(Long organizationId, Long userId) {
        requireAdmin(organizationId, userId);
        return new Configuration(mode.usesPaymentElement(), mode.usesSavedCardRegistration());
    }

    public NotificationCreditPaymentIntentResponse start(Long organizationId, Long userId, String session,
                                                         NotificationCreditPaymentIntentRequest request) {
        requireAdmin(organizationId, userId);
        if (!mode.usesPaymentElement() || session == null || session.isBlank()) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        if ((request.savedCardId() == null) == (request.paymentMethodId() == null)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        String sessionDigest = SessionHashUtil.hash(session);
        String key = purchaseKey(request.transactionId());
        var existing = purchases.findByIdempotencyKey(key);
        Long purchaseId;
        if (existing.isPresent()) {
            var purchase = existing.get();
            requireSameInitiator(purchase, organizationId, userId, sessionDigest);
            if (!Objects.equals(purchase.getPackageId(), request.packageId())
                    || !Objects.equals(purchase.getSavedCardId(), request.savedCardId())
                    || (request.savedCardId() == null
                            && !Objects.equals(purchase.getPaymentMethodRef(), request.paymentMethodId()))) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            purchaseId = purchase.getId();
        } else {
            var pkg = approvals.consumePaymentElement(organizationId, request.packageId(),
                    userId, session, request.transactionId(), request.savedCardId());
            purchaseId = execution.reserve(organizationId, userId, sessionDigest, pkg, request);
        }
        // Stripe の ID が初回 confirm の前に永続化され、確定Webhookが参照できる。
        execution.ensureIntent(organizationId, userId, sessionDigest, purchaseId);
        return execution.confirm(organizationId, userId, sessionDigest, purchaseId, requireOrganizationSlug(organizationId));
    }

    public NotificationCreditPaymentIntentResponse confirm(Long organizationId, Long userId, String session,
                                                           Long purchaseId) {
        requireAdmin(organizationId, userId);
        if (session == null || session.isBlank()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        return execution.confirm(organizationId, userId, SessionHashUtil.hash(session), purchaseId,
                requireOrganizationSlug(organizationId));
    }

    private String requireOrganizationSlug(Long organizationId) {
        String slug = organizations.getSlugById(organizationId);
        if (slug == null) throw new BusinessException(CommonErrorCode.COMMON_002);
        return slug;
    }

    private void requireAdmin(Long organizationId, Long userId) {
        if (!gate.isOpen()) throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        if (!access.isAdmin(userId, organizationId, "ORGANIZATION")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    static String purchaseKey(UUID transactionId) {
        return "element-notification-credit:" + transactionId;
    }

    static void requireSameInitiator(NotificationCreditPurchaseEntity purchase, Long organizationId,
                                     Long userId, String sessionDigest) {
        if (purchase.getPaymentSessionDigest() == null
                || !purchase.getPaymentSessionDigest().equals(sessionDigest)
                || !purchase.getOrganizationId().equals(organizationId)
                || !purchase.getPurchasedByUserId().equals(userId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
