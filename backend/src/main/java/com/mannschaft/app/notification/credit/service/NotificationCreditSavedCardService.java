package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.OrganizationAdminLock;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.notification.credit.entity.SavedCardEntity;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle.Evidence;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle.Ownership;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle.State;
import com.mannschaft.app.notification.credit.entity.SavedCardRegistrationEntity;
import com.mannschaft.app.notification.credit.error.NotificationCreditErrorCode;
import com.mannschaft.app.notification.credit.repository.SavedCardRegistrationRepository;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import com.mannschaft.app.organization.service.OrganizationQueryService;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.NotificationCardMethod;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 通知用カードの登録と法人継続確認。当該組織のADMINだけが操作できる。 */
@Service
public class NotificationCreditSavedCardService {
    static final String MANAGER_CONSENT_VERSION = "notification-card-manager-2026-12";
    static final String ORGANIZATION_CONSENT_VERSION = "notification-card-organization-2026-12";
    static final String CONFIRMATION_VERSION = "notification-card-confirmation-2026-12";

    private final SavedCardRegistrationRepository registrations;
    private final SavedCardRepository cards;
    private final NotificationCreditCustomerService customers;
    private final StripePaymentProvider stripe;
    private final AccessControlService access;
    private final OrganizationAdminLock adminLock;
    private final OrganizationQueryService organizations;
    private final NotificationCreditOrganizationScopeLock organizationScopeLock;
    private final ExtendedScopeGate gate;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final boolean paymentElementEnabled;
    private final boolean registrationEnabled;

    NotificationCreditSavedCardService(SavedCardRegistrationRepository registrations, SavedCardRepository cards,
                                       NotificationCreditCustomerService customers, StripePaymentProvider stripe,
                                       AccessControlService access, OrganizationAdminLock adminLock,
                                       OrganizationQueryService organizations,
                                       NotificationCreditOrganizationScopeLock organizationScopeLock,
                                       ExtendedScopeGate gate,
                                       PlatformTransactionManager transactionManager, @Qualifier("wallClock") Clock clock,
                                       @Value("${mannschaft.notification-credit.payment-element-enabled:false}")
                                       boolean paymentElementEnabled,
                                       @Value("${mannschaft.notification-credit.saved-card-registration-enabled:false}")
                                       boolean registrationEnabled) {
        this.registrations = registrations;
        this.cards = cards;
        this.customers = customers;
        this.stripe = stripe;
        this.access = access;
        this.adminLock = adminLock;
        this.organizations = organizations;
        this.organizationScopeLock = organizationScopeLock;
        this.gate = gate;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.paymentElementEnabled = paymentElementEnabled;
        this.registrationEnabled = registrationEnabled;
    }

    public record Setup(UUID setupId, String clientSecret) {
        @Override
        public String toString() {
            return "Setup[setupId=" + setupId + ", clientSecret=redacted]";
        }
    }

    public record Card(UUID id, Ownership ownership, State state, String brand, String last4, boolean available) {}

    public Setup start(Long orgId, Long actorId, Ownership ownership, boolean acceptedConsent) {
        requireRegistrationEnabled();
        requireOpenAndAdmin(orgId, actorId);
        if (ownership == null || !acceptedConsent) {
            throw invalid();
        }
        return transaction.execute(status -> {
            lockAndRequireAdmin(orgId, actorId);
            String customer = customers.resolve(orgId);
            String version = ownership == Ownership.MANAGER ? MANAGER_CONSENT_VERSION : ORGANIZATION_CONSENT_VERSION;
            var registration = registrations.save(SavedCardRegistrationEntity.start(
                    orgId, actorId, ownership, version, customer, clock.instant().plusSeconds(900)));
            var setup = stripe.createNotificationCardSetup(registration.getId().toString());
            if (setup.setupIntentId() == null || setup.clientSecret() == null) {
                throw invalid();
            }
            registration.recordSetup(setup.setupIntentId());
            return new Setup(registration.getId(), setup.clientSecret());
        });
    }

    public Card complete(Long orgId, Long actorId, UUID setupId) {
        requireRegistrationEnabled();
        requireOpenAndAdmin(orgId, actorId);
        transaction.executeWithoutResult(status -> {
            lockAndRequireAdmin(orgId, actorId);
            reservePaymentMethod(lockRegistration(orgId, actorId, setupId));
        });
        // 取り外し処理が追跡可能になるよう、カード行を先に確定してから Stripe を変更する。
        return transaction.execute(status -> {
            lockAndRequireAdmin(orgId, actorId);
            var registration = lockRegistration(orgId, actorId, setupId);
            var card = lockCard(orgId, registration.getSavedCardId());
            if (card.getState() == State.REVOKED) {
                throw invalid();
            }
            var previous = stripe.getNotificationCardMethod(card.getStripePaymentMethodId());
            if (card.getState() == State.REGISTERING) {
                if (!isCard(previous) || (previous.customerId() != null
                        && !registration.getStripeCustomerId().equals(previous.customerId()))) {
                    throw invalid();
                }
                stripe.attachNotificationCardMethod(card.getStripePaymentMethodId(), registration.getStripeCustomerId(),
                        registration.getId().toString());
                card.finishRegistration();
                return view(card, previous);
            }
            return view(card, requireAttached(previous, registration.getStripeCustomerId()));
        });
    }

    public List<Card> list(Long orgId, Long actorId) {
        requireOpenAndAdmin(orgId, actorId);
        String customer = customers.findExisting(orgId).orElse(null);
        var result = new ArrayList<Card>();
        for (var card : cards.findByOrganizationId(orgId)) {
            if (card.getState() == State.PENDING || card.getState() == State.CONFIRMED) {
                result.add(cardSummary(card, customer));
            }
        }
        return result;
    }

    private Card cardSummary(SavedCardEntity card, String customer) {
        if (customer != null) {
            try {
                var method = stripe.getNotificationCardMethod(card.getStripePaymentMethodId());
                if (isCard(method) && customer.equals(method.customerId())) {
                    return view(card, method);
                }
            } catch (BusinessException e) {
                if (e.getErrorCode() != PaymentErrorCode.STRIPE_API_ERROR) {
                    throw e;
                }
            }
        }
        return new Card(card.getId(), card.getOwnership(), card.getState(), null, null, false);
    }

    public Card confirmOrganizationCard(Long orgId, Long actorId, UUID cardId, Evidence evidence,
                                         boolean delegated, boolean uniquelyMatched, boolean organizationContractHolder,
                                         boolean noIndividualRestriction, boolean successorUseApproved) {
        requireOpenAndAdmin(orgId, actorId);
        if (evidence == null || !delegated || !uniquelyMatched || !organizationContractHolder
                || !noIndividualRestriction || !successorUseApproved) {
            throw invalid();
        }
        return transaction.execute(status -> {
            lockAndRequireAdmin(orgId, actorId);
            var card = lockCard(orgId, cardId);
            if (card.getOwnership() != Ownership.ORGANIZATION || card.getState() != State.PENDING) {
                throw invalid();
            }
            var method = requireAttached(stripe.getNotificationCardMethod(card.getStripePaymentMethodId()),
                    customers.findExisting(orgId).orElse(null));
            card.confirm(evidence, true, actorId, clock.instant(), CONFIRMATION_VERSION);
            return view(card, method);
        });
    }

    public void revoke(Long orgId, Long actorId, UUID cardId) {
        if (!gate.isOpen()) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
        requireAdmin(orgId, actorId);
        transaction.executeWithoutResult(status -> {
            lockAndRequireAdmin(orgId, actorId);
            lockCard(orgId, cardId).revokeByAdmin(clock.instant(), actorId);
        });
    }

    private void reservePaymentMethod(SavedCardRegistrationEntity registration) {
        if (registration.getSavedCardId() != null) {
            return;
        }
        var setup = stripe.getNotificationCardSetup(registration.getStripeSetupId());
        if (setup == null || !"succeeded".equals(setup.status()) || setup.customerId() != null
                || !registration.getId().toString().equals(setup.registrationId())
                || setup.paymentMethodId() == null || cards.existsByStripePaymentMethodId(setup.paymentMethodId())) {
            throw invalid();
        }
        var method = stripe.getNotificationCardMethod(setup.paymentMethodId());
        if (!isCard(method) || method.customerId() != null) {
            throw invalid();
        }
        var card = cards.save(SavedCardEntity.registering(registration.getOrganizationId(), registration.getActorId(),
                setup.paymentMethodId(), registration.getOwnership(), registration.getConsentVersion()));
        registration.reserveCard(card.getId());
    }

    private SavedCardRegistrationEntity lockRegistration(Long orgId, Long actorId, UUID id) {
        return registrations.lockRegistration(id, orgId, actorId)
                .filter(registration -> !registration.isCancelled())
                .filter(registration -> registration.getStripeSetupId() != null)
                .filter(registration -> clock.instant().isBefore(registration.getExpiresAt()))
                .orElseThrow(NotificationCreditSavedCardService::notFound);
    }

    private SavedCardEntity lockCard(Long orgId, UUID id) {
        return cards.lockCard(id, orgId).orElseThrow(NotificationCreditSavedCardService::notFound);
    }

    private void requireRegistrationEnabled() {
        if (!registrationEnabled) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
    }

    private void requireOpenAndAdmin(Long orgId, Long actorId) {
        if (!gate.isOpen() || !paymentElementEnabled) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
        if (!access.isAdmin(actorId, orgId, "ORGANIZATION")
                || !organizations.findActiveIds(List.of(orgId)).contains(orgId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    private void lockAndRequireAdmin(Long orgId, Long actorId) {
        if (organizationScopeLock.lockActiveSlugById(orgId).isEmpty()
                || !adminLock.lockOrganizationAdmin(actorId, orgId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    private void requireAdmin(Long orgId, Long actorId) {
        if (!access.isAdmin(actorId, orgId, "ORGANIZATION")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    private static NotificationCardMethod requireAttached(NotificationCardMethod method, String customer) {
        if (!isCard(method) || customer == null || !customer.equals(method.customerId())) {
            throw invalid();
        }
        return method;
    }

    private static boolean isCard(NotificationCardMethod method) {
        return method != null && "card".equals(method.type()) && method.brand() != null
                && method.last4() != null && method.last4().matches("[0-9]{4}");
    }

    private static Card view(SavedCardEntity card, NotificationCardMethod method) {
        return new Card(card.getId(), card.getOwnership(), card.getState(), method.brand(), method.last4(), true);
    }

    private static BusinessException invalid() {
        return new BusinessException(NotificationCreditErrorCode.SAVED_CARD_REGISTRATION_INVALID);
    }

    private static BusinessException notFound() {
        return new BusinessException(NotificationCreditErrorCode.SAVED_CARD_NOT_FOUND);
    }
}
