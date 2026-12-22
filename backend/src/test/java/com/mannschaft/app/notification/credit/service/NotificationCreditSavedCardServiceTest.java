package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.OrganizationAdminLock;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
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
import com.mannschaft.app.payment.stripe.StripePaymentProvider.NotificationCardSetup;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NotificationCreditSavedCardServiceTest {
    private static final long ORG = 11L;
    private static final long ACTOR = 22L;
    private static final String CUSTOMER = "cus_notification";
    private static final String METHOD = "pm_newcard";
    private static final String SETUP = "seti_newcard";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC);
    private final SavedCardRegistrationRepository registrations = mock(SavedCardRegistrationRepository.class);
    private final SavedCardRepository cards = mock(SavedCardRepository.class);
    private final NotificationCreditCustomerService customers = mock(NotificationCreditCustomerService.class);
    private final StripePaymentProvider stripe = mock(StripePaymentProvider.class);
    private final AccessControlService access = mock(AccessControlService.class);
    private final OrganizationAdminLock adminLock = mock(OrganizationAdminLock.class);
    private final OrganizationQueryService organizations = mock(OrganizationQueryService.class);
    private final NotificationCreditOrganizationScopeLock organizationScopeLock =
            mock(NotificationCreditOrganizationScopeLock.class);
    private final ExtendedScopeGate gate = mock(ExtendedScopeGate.class);
    private final PlatformTransactionManager transaction = mock(PlatformTransactionManager.class);
    private final NotificationCreditSavedCardService service = new NotificationCreditSavedCardService(
            registrations, cards, customers, stripe, access, adminLock, organizations, organizationScopeLock, gate, transaction, CLOCK,
            true, true);

    @BeforeEach
    void enableFeature() {
        when(gate.isOpen()).thenReturn(true);
        when(organizations.findActiveIds(List.of(ORG))).thenReturn(Set.of(ORG));
        when(organizationScopeLock.lockActiveSlugById(ORG)).thenReturn(Optional.of("our-org"));
    }

    @Test
    void aDifferentOrganizationCannotUseRegistration() {
        long otherOrg = 12L;
        when(organizations.findActiveIds(List.of(otherOrg))).thenReturn(Set.of(otherOrg));
        when(organizationScopeLock.lockActiveSlugById(otherOrg)).thenReturn(Optional.of("other-org"));
        when(access.isAdmin(ACTOR, otherOrg, "ORGANIZATION")).thenReturn(true);
        when(adminLock.lockOrganizationAdmin(ACTOR, otherOrg)).thenReturn(true);
        when(transaction.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var id = UUID.randomUUID();
        when(registrations.lockRegistration(id, otherOrg, ACTOR)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.complete(otherOrg, ACTOR, id))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                        .isEqualTo(NotificationCreditErrorCode.SAVED_CARD_NOT_FOUND));
        verifyNoInteractions(stripe);
    }

    @Test
    void checksActiveAdminAgainBeforeRecordingRegistration() {
        when(access.isAdmin(ACTOR, ORG, "ORGANIZATION")).thenReturn(true);
        when(adminLock.lockOrganizationAdmin(ACTOR, ORG)).thenReturn(false);
        when(transaction.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        assertThatThrownBy(() -> service.start(ORG, ACTOR, Ownership.MANAGER, true))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
        verifyNoInteractions(stripe, cards, registrations, customers);
    }

    @Test
    void refusesRegistrationWhenOrganizationClosesAfterInitialCheck() {
        when(access.isAdmin(ACTOR, ORG, "ORGANIZATION")).thenReturn(true);
        when(organizationScopeLock.lockActiveSlugById(ORG)).thenReturn(Optional.empty());
        when(transaction.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        assertThatThrownBy(() -> service.start(ORG, ACTOR, Ownership.MANAGER, true))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
        verify(adminLock, never()).lockOrganizationAdmin(ACTOR, ORG);
        verifyNoInteractions(stripe, cards, registrations, customers);
    }

    @Test
    void rejectsRegistrationWithoutExplicitConsent() {
        when(access.isAdmin(ACTOR, ORG, "ORGANIZATION")).thenReturn(true);

        assertThatThrownBy(() -> service.start(ORG, ACTOR, Ownership.MANAGER, false))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                        .isEqualTo(NotificationCreditErrorCode.SAVED_CARD_REGISTRATION_INVALID));
        verifyNoInteractions(stripe, cards, registrations, customers);
    }

    @Test
    void rejectsSetupWithMismatchedRegistrationMetadata() {
        allowMutation();
        var registration = setup(Ownership.ORGANIZATION);
        when(stripe.getNotificationCardSetup(SETUP)).thenReturn(
                new NotificationCardSetup(UUID.randomUUID().toString(), null, "succeeded", METHOD));

        assertThatThrownBy(() -> service.complete(ORG, ACTOR, registration.getId()))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                        .isEqualTo(NotificationCreditErrorCode.SAVED_CARD_REGISTRATION_INVALID));
        verifyNoInteractions(cards);
        verify(stripe, never()).getNotificationCardMethod(METHOD);
    }

    @Test
    void setupCannotStealACardAlreadyAttachedToAnotherCustomer() {
        allowMutation();
        var registration = setup(Ownership.ORGANIZATION);
        when(stripe.getNotificationCardSetup(SETUP)).thenReturn(
                new NotificationCardSetup(registration.getId().toString(), null, "succeeded", METHOD));
        when(stripe.getNotificationCardMethod(METHOD)).thenReturn(
                new NotificationCardMethod("cus_other", "card", "visa", "4242"));

        assertThatThrownBy(() -> service.complete(ORG, ACTOR, registration.getId()))
                .isInstanceOf(BusinessException.class);
        verify(cards, never()).save(any());
        verify(stripe, never()).attachNotificationCardMethod(any(), any(), any());
    }

    @Test
    void savesOrganizationCardPendingAndRecordsVerifiedStaffConfirmation() {
        allowMutation();
        var registration = setup(Ownership.ORGANIZATION);
        when(stripe.getNotificationCardSetup(SETUP)).thenReturn(
                new NotificationCardSetup(registration.getId().toString(), null, "succeeded", METHOD));
        when(stripe.getNotificationCardMethod(METHOD)).thenReturn(
                new NotificationCardMethod(null, "card", "visa", "4242"));
        when(cards.save(any(SavedCardEntity.class))).thenAnswer(invocation -> {
            SavedCardEntity card = invocation.getArgument(0);
            card.setId(UUID.randomUUID());
            when(cards.lockCard(card.getId(), ORG)).thenReturn(Optional.of(card));
            return card;
        });

        var view = service.complete(ORG, ACTOR, registration.getId());

        assertThat(view.state()).isEqualTo(State.PENDING);
        assertThat(view.last4()).isEqualTo("4242");
        verify(stripe).attachNotificationCardMethod(METHOD, CUSTOMER, registration.getId().toString());

        when(stripe.getNotificationCardMethod(METHOD)).thenReturn(
                new NotificationCardMethod(CUSTOMER, "card", "visa", "4242"));
        when(customers.findExisting(ORG)).thenReturn(Optional.of(CUSTOMER));
        assertThatThrownBy(() -> service.confirmOrganizationCard(ORG, ACTOR, view.id(), Evidence.CONTRACT,
                true, false, true, true, true)).isInstanceOf(BusinessException.class);
        var confirmed = service.confirmOrganizationCard(ORG, ACTOR, view.id(), Evidence.CONTRACT,
                true, true, true, true, true);
        assertThat(confirmed.state()).isEqualTo(State.CONFIRMED);
        var card = cards.lockCard(view.id(), ORG).orElseThrow();
        assertThat(card.getConfirmedByUserId()).isEqualTo(ACTOR);
        assertThat(card.getEvidence()).isEqualTo(Evidence.CONTRACT);
        assertThat(card.getConsentVersion()).isEqualTo(NotificationCreditSavedCardService.CONFIRMATION_VERSION);
        assertThat(card.getRegistrationConsentVersion()).isEqualTo("test");

        service.revoke(ORG, ACTOR, view.id());
        assertThat(card.getState()).isEqualTo(State.REVOKED);
        assertThat(card.getRevokedByUserId()).isEqualTo(ACTOR);
        assertThat(card.getRevokedAt()).isEqualTo(CLOCK.instant());
        assertThat(card.getRevocationReason().name()).isEqualTo("ORGANIZATION_CONFIRMATION_REVOKED");
    }

    @Test
    void hidesUnavailableCardFromPurchaseWithoutLosingItsRemovalReference() {
        when(access.isAdmin(ACTOR, ORG, "ORGANIZATION")).thenReturn(true);
        when(customers.findExisting(ORG)).thenReturn(Optional.of(CUSTOMER));
        var badCard = SavedCardEntity.managedBy(ORG, ACTOR, "pm_unavailable", ACTOR);
        badCard.setId(UUID.randomUUID());
        var goodCard = SavedCardEntity.managedBy(ORG, ACTOR, METHOD, ACTOR);
        goodCard.setId(UUID.randomUUID());
        when(cards.findByOrganizationId(ORG)).thenReturn(List.of(badCard, goodCard));
        when(stripe.getNotificationCardMethod("pm_unavailable"))
                .thenThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR));
        when(stripe.getNotificationCardMethod(METHOD)).thenReturn(
                new NotificationCardMethod(CUSTOMER, "card", "visa", "4242"));

        var listed = service.list(ORG, ACTOR);

        assertThat(listed).containsExactly(
                new NotificationCreditSavedCardService.Card(badCard.getId(), Ownership.MANAGER, State.CONFIRMED,
                        null, null, false),
                new NotificationCreditSavedCardService.Card(goodCard.getId(), Ownership.MANAGER, State.CONFIRMED,
                        "visa", "4242", true));
    }

    private void allowMutation() {
        when(access.isAdmin(ACTOR, ORG, "ORGANIZATION")).thenReturn(true);
        when(adminLock.lockOrganizationAdmin(ACTOR, ORG)).thenReturn(true);
        when(transaction.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
    }

    private SavedCardRegistrationEntity setup(Ownership ownership) {
        var registration = SavedCardRegistrationEntity.start(ORG, ACTOR, ownership, "test", CUSTOMER,
                CLOCK.instant().plusSeconds(900));
        registration.setId(UUID.randomUUID());
        registration.recordSetup(SETUP);
        when(registrations.lockRegistration(registration.getId(), ORG, ACTOR)).thenReturn(Optional.of(registration));
        return registration;
    }
}
