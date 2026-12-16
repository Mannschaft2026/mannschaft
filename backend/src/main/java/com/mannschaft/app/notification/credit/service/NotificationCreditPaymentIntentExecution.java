package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.OrganizationAdminLock;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentRequest;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentResponse;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentResponse.Status;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseStatus;
import com.mannschaft.app.notification.credit.error.NotificationCreditErrorCode;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.payment.stripe.StripeNotificationCreditPaymentIntents;
import com.mannschaft.app.payment.stripe.StripeNotificationCreditPaymentIntents.Intent;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriComponentsBuilder;

/** 各 Stripe 操作の前に、現在の組織権限と選択済みカードを同じDBトランザクションで検査する。 */
@Service
@RequiredArgsConstructor
class NotificationCreditPaymentIntentExecution {
    private static final int INTENT_VALID_MINUTES = 30;
    private final NotificationCreditPurchaseRepository purchases;
    private final NotificationCreditCustomerService customers;
    private final NotificationCreditPaymentCards cards;
    private final StripeNotificationCreditPaymentIntents stripe;
    private final OrganizationAdminLock adminLock;
    private final NotificationCreditOrganizationScopeLock organizationScopeLock;
    @Qualifier("wallClock")
    private final Clock wallClock;

    @Value("${app.base-url}")
    private String appBaseUrl;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    Long reserve(Long organizationId, Long userId, String sessionDigest, NotificationCreditPackageEntity pkg,
                 NotificationCreditPaymentIntentRequest request) {
        lockPaymentScope(organizationId, userId);
        String paymentMethod = request.savedCardId() == null ? request.paymentMethodId()
                : cards.requireAvailable(organizationId, request.savedCardId(), true).getStripePaymentMethodId();
        String customer = customers.resolve(organizationId);
        return purchases.saveAndFlush(NotificationCreditPurchaseEntity.builder()
                .organizationId(organizationId)
                .packageId(pkg.getId())
                .purchasedByUserId(userId)
                .creditsGranted(pkg.getCredits())
                .remainingCredits(0L)
                .priceJpy(pkg.getPriceJpy())
                .stripeCustomerRef(customer)
                .customerScope("ORGANIZATION")
                .savedCardId(request.savedCardId())
                .paymentMethodRef(paymentMethod)
                .paymentSessionDigest(sessionDigest)
                .paymentConfirmationStep(0)
                .idempotencyKey(NotificationCreditPaymentIntents.purchaseKey(request.transactionId()))
                .build()).getId();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void ensureIntent(Long organizationId, Long userId, String sessionDigest, Long purchaseId) {
        lockPaymentScope(organizationId, userId);
        var purchase = lockPurchase(organizationId, userId, sessionDigest, purchaseId);
        if (purchase.getStripePaymentIntentId() != null) return;
        requireStillValid(purchase);
        requirePaymentMethod(purchase);
        var intent = stripe.create(purchaseId, purchase.getStripeCustomerRef(), purchase.getPaymentMethodRef(),
                purchase.getPriceJpy().longValueExact(), purchase.getIdempotencyKey());
        verifyStripeIntent(purchase, intent);
        purchase.assignPaymentIntent(intent.id());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    NotificationCreditPaymentIntentResponse confirm(Long organizationId, Long userId, String sessionDigest,
                                                      Long purchaseId) {
        String slug = lockPaymentScope(organizationId, userId);
        var purchase = lockPurchase(organizationId, userId, sessionDigest, purchaseId);
        if (purchase.getPaymentStatus() == NotificationCreditPurchaseStatus.PAID) {
            return response(purchaseId, Status.SUCCEEDED);
        }
        if (purchase.getPaymentStatus() == NotificationCreditPurchaseStatus.CANCELLED) {
            return response(purchaseId, Status.CANCELED);
        }
        if (purchase.getStripePaymentIntentId() == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var intent = stripe.retrieve(purchase.getStripePaymentIntentId());
        verifyStripeIntent(purchase, intent);
        if ("requires_confirmation".equals(intent.status())) {
            requireStillValid(purchase);
            requirePaymentMethod(purchase);
            String url = UriComponentsBuilder.fromUriString(appBaseUrl)
                    .pathSegment("organizations", slug, "settings", "notification-credits")
                    .queryParam("payment", "verify")
                    .queryParam("purchaseId", purchaseId)
                    .build().encode().toUriString();
            intent = stripe.confirm(intent.id(), url,
                    purchase.getIdempotencyKey() + "-" + purchase.getPaymentConfirmationStep());
            verifyStripeIntent(purchase, intent);
        }
        return present(purchase, intent);
    }

    private NotificationCreditPurchaseEntity lockPurchase(Long organizationId, Long userId, String sessionDigest,
                                                           Long purchaseId) {
        var purchase = purchases.findByIdForUpdate(purchaseId)
                .orElseThrow(() -> new BusinessException(NotificationCreditErrorCode.PURCHASE_NOT_FOUND));
        NotificationCreditPaymentIntents.requireSameInitiator(purchase, organizationId, userId, sessionDigest);
        return purchase;
    }

    private String lockPaymentScope(Long organizationId, Long userId) {
        String slug = organizationScopeLock.lockActiveSlugById(organizationId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_002));
        if (!adminLock.lockOrganizationAdmin(userId, organizationId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return slug;
    }

    private void requirePaymentMethod(NotificationCreditPurchaseEntity purchase) {
        String expectedCustomer = null;
        if (purchase.getSavedCardId() != null) {
            var card = cards.requireAvailable(purchase.getOrganizationId(), purchase.getSavedCardId(), true);
            if (!card.getStripePaymentMethodId().equals(purchase.getPaymentMethodRef())) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            expectedCustomer = purchase.getStripeCustomerRef();
        }
        stripe.requireCardOwnership(purchase.getPaymentMethodRef(), expectedCustomer);
    }

    private NotificationCreditPaymentIntentResponse present(NotificationCreditPurchaseEntity purchase, Intent intent) {
        Long purchaseId = purchase.getId();
        return switch (intent.status()) {
            case "requires_action" -> {
                requireStillValid(purchase);
                requirePaymentMethod(purchase);
                if (intent.clientSecret() == null || intent.actionDigest() == null) {
                    throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
                }
                purchase.recordPaymentActionRequested(intent.actionDigest());
                yield new NotificationCreditPaymentIntentResponse(purchaseId, Status.REQUIRES_ACTION,
                        intent.clientSecret());
            }
            case "succeeded" -> response(purchaseId, Status.SUCCEEDED);
            case "processing" -> response(purchaseId, Status.PROCESSING);
            case "requires_payment_method" -> {
                purchase.cancelPendingPayment();
                yield response(purchaseId, Status.REQUIRES_PAYMENT_METHOD);
            }
            case "canceled" -> {
                purchase.cancelPendingPayment();
                yield response(purchaseId, Status.CANCELED);
            }
            default -> throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
        };
    }

    private static void verifyStripeIntent(NotificationCreditPurchaseEntity purchase, Intent intent) {
        boolean methodMayBeCleared = "requires_payment_method".equals(intent.status()) || "canceled".equals(intent.status());
        if (intent.id() == null || !"manual".equals(intent.confirmationMethod())
                || !purchase.getId().toString().equals(intent.purchaseId())
                || !purchase.getStripeCustomerRef().equals(intent.customer())
                || !Long.valueOf(purchase.getPriceJpy().longValueExact()).equals(intent.amount())
                || !"jpy".equals(intent.currency())
                || (!Objects.equals(purchase.getPaymentMethodRef(), intent.paymentMethod())
                        && !(methodMayBeCleared && intent.paymentMethod() == null))
                || (purchase.getStripePaymentIntentId() != null
                        && !purchase.getStripePaymentIntentId().equals(intent.id()))) {
            throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
        }
    }

    private void requireStillValid(NotificationCreditPurchaseEntity purchase) {
        if (!LocalDateTime.now(wallClock).isBefore(purchase.getCreatedAt().plusMinutes(INTENT_VALID_MINUTES))) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    private static NotificationCreditPaymentIntentResponse response(Long purchaseId, Status status) {
        return new NotificationCreditPaymentIntentResponse(purchaseId, status, null);
    }
}
