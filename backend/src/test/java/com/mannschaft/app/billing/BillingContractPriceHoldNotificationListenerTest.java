package com.mannschaft.app.billing;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.billing.api.BillingAccessGuard;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.organization.service.OrganizationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** 実送信せず、運営宛先・失敗分離・最小情報・言語を検証する。 */
@ExtendWith(MockitoExtension.class)
class BillingContractPriceHoldNotificationListenerTest {
    @Mock NotificationDeliveryRunner runner;
    @Mock RoleService roles;
    @Mock UserLocaleCache locales;
    @Mock BillingAccessGuard access;
    @Mock TeamService teams;
    @Mock OrganizationService organizations;
    @Mock FeatureFlagService featureFlags;
    @Mock BillingContractPriceReconcileService reconcileService;
    private final UUID contractId = UUID.randomUUID();

    @Test
    void oneRecipientFailureDoesNotPreventTheOtherAdministrator() {
        given(roles.getSystemAdminUserIds()).willReturn(List.of(11L, 12L));
        given(locales.getLocales(List.of(11L, 12L))).willReturn(Map.of(11L, "ja", 12L, "en"));
        given(runner.sendOne(any())).willThrow(new IllegalStateException("delivery failed")).willReturn(null);
        listener().onHold(event());
        var requests = ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(runner, times(2)).sendOne(requests.capture());
        var second = requests.getAllValues().get(1);
        assertThat(second.recipientUserId()).isEqualTo(12L);
        assertThat(second.scopeType()).isEqualTo(NotificationScopeType.SYSTEM);
        assertThat(second.actionUrl()).isEqualTo("/system-admin/billing?tab=price-reconcile&contractId=" + contractId);
        assertThat(second.body()).doesNotContain("ITEM_MISMATCH", "cus_", "sub_", "price_");
        assertThat(second.body()).contains("pricing");
    }

    @Test
    void emptyAdministratorListDoesNotAttemptDelivery() {
        given(roles.getSystemAdminUserIds()).willReturn(List.of());
        listener().onHold(event());
        verifyNoInteractions(locales, runner);
    }

    @Test
    void localeLookupFailureFallsBackWithoutLosingTheAlert() {
        given(roles.getSystemAdminUserIds()).willReturn(List.of(11L));
        given(locales.getLocales(List.of(11L))).willThrow(new IllegalStateException("lookup failed"));
        listener().onHold(event());
        verify(runner).sendOne(any());
    }

    @Test
    void extendedScopeClosureSkipsTheImmediateStripeCheck() {
        listener().onSubscriptionUpdated(new BillingContractPriceReconcileRequestedEvent(contractId));
        verifyNoInteractions(reconcileService);
    }

    @Test
    void paymentClosureSkipsTheImmediateStripeCheck() {
        given(featureFlags.isEnabled("FEATURE_EXTENDED_SCOPE_ENABLED")).willReturn(true);
        listener().onSubscriptionUpdated(new BillingContractPriceReconcileRequestedEvent(contractId));
        verify(featureFlags).isEnabled("FEATURE_BILLING_PAYMENT_ENABLED");
        verifyNoInteractions(reconcileService);
    }

    @Test
    void operationsRecipientsRejectNonPersonalScopesBeforeReadingPlatformRoles() {
        var recipients = new BillingPriceHoldOperationsRecipients(roles);
        assertThat(recipients.forScope(EntitlementScopeKind.TEAM)).isEmpty();
        assertThat(recipients.forScope(EntitlementScopeKind.ORG)).isEmpty();
        verifyNoInteractions(roles);
    }

    @Test
    void subscriptionAndHoldListenersRequireACommittedTransaction() throws Exception {
        for (var signature : List.of(BillingContractPriceHoldEvent.class, BillingContractPriceReconcileRequestedEvent.class)) {
            var method = signature == BillingContractPriceHoldEvent.class ? "onHold" : "onSubscriptionUpdated";
            var annotation = BillingContractPriceHoldNotificationListener.class.getMethod(method, signature)
                    .getAnnotation(TransactionalEventListener.class);
            assertThat(annotation.phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
            assertThat(annotation.fallbackExecution()).isFalse();
        }
    }

    @Test
    void allSixNotificationLanguagesHaveConcreteMessages() {
        var source = messages();
        for (String language : List.of("ja", "en", "de", "es", "ko", "zh")) {
            String title = source.getMessage("notification.billing.priceReconcileHeld.title", null, Locale.forLanguageTag(language));
            assertThat(title).isNotBlank().doesNotStartWith("notification.");
        }
    }

    @Test
    void teamAlertGoesOnlyToThatTeamsBillingManagers() {
        given(roles.getAdminUserIdsByTeamId(8L)).willReturn(List.of(11L, 11L, 12L, 13L, 14L));
        given(access.canManageByActorId(11L, EntitlementScopeKind.TEAM, 8L)).willReturn(true);
        given(access.canManageByActorId(12L, EntitlementScopeKind.TEAM, 8L)).willReturn(true);
        given(teams.getSlugById(8L)).willReturn("my-team");
        given(locales.getLocales(List.of(11L, 12L))).willReturn(Map.of());
        given(runner.sendOne(any())).willThrow(new IllegalStateException("delivery failed")).willReturn(null);
        listener().onHold(scopedEvent(EntitlementScopeKind.TEAM));
        var requests = ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(runner, times(2)).sendOne(requests.capture());
        assertThat(requests.getAllValues()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactly(11L, 12L);
        assertThat(requests.getAllValues()).allSatisfy(request -> {
            assertThat(request.scopeType()).isEqualTo(NotificationScopeType.TEAM);
            assertThat(request.scopeId()).isEqualTo(8L);
            assertThat(request.actionUrl()).isEqualTo("/teams/my-team/settings/billing?priceReconcileContractId=" + contractId);
            assertThat(request.body()).doesNotContain("ITEM_MISMATCH", "price_", "sub_", "cus_");
        });
        verify(access).canManageByActorId(13L, EntitlementScopeKind.TEAM, 8L);
        verify(access).canManageByActorId(14L, EntitlementScopeKind.TEAM, 8L);
        verify(roles, never()).getSystemAdminUserIds();
        verifyNoInteractions(organizations);
    }

    @Test
    void organizationAlertDoesNotUseChildTeamsOrPlatformAdministrators() {
        given(roles.getAdminUserIdsByOrganizationId(8L)).willReturn(List.of(21L, 22L));
        given(access.canManageByActorId(21L, EntitlementScopeKind.ORG, 8L)).willReturn(true);
        given(organizations.getSlugById(8L)).willReturn("my-organization");
        given(locales.getLocales(List.of(21L))).willReturn(Map.of());
        listener().onHold(scopedEvent(EntitlementScopeKind.ORG));
        var request = ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(runner).sendOne(request.capture());
        assertThat(request.getValue().recipientUserId()).isEqualTo(21L);
        assertThat(request.getValue().scopeType()).isEqualTo(NotificationScopeType.ORGANIZATION);
        assertThat(request.getValue().actionUrl()).isEqualTo("/organizations/my-organization/settings/billing?priceReconcileContractId=" + contractId);
        verify(access).canManageByActorId(22L, EntitlementScopeKind.ORG, 8L);
        verify(roles, never()).getSystemAdminUserIds();
        verifyNoInteractions(teams);
    }

    @Test
    void aTeamWithNoBillingManagersDoesNotFallBackToPlatformAdministrators() {
        given(roles.getAdminUserIdsByTeamId(8L)).willReturn(List.of(13L));
        listener().onHold(scopedEvent(EntitlementScopeKind.TEAM));
        verify(access).canManageByActorId(13L, EntitlementScopeKind.TEAM, 8L);
        verify(roles, never()).getSystemAdminUserIds();
        verifyNoInteractions(locales, runner, teams, organizations);
    }

    @Test
    void missingSlugDoesNotCreateAnInvalidBillingLink() {
        given(roles.getAdminUserIdsByTeamId(8L)).willReturn(List.of(11L));
        given(access.canManageByActorId(11L, EntitlementScopeKind.TEAM, 8L)).willReturn(true);
        listener().onHold(scopedEvent(EntitlementScopeKind.TEAM));
        verify(teams).getSlugById(8L);
        verifyNoInteractions(locales, runner);
    }

    @Test
    void onePermissionLookupFailureDoesNotExposeDataOrSuppressOtherManagers() {
        given(roles.getAdminUserIdsByTeamId(8L)).willReturn(List.of(11L, 12L));
        given(access.canManageByActorId(11L, EntitlementScopeKind.TEAM, 8L))
                .willThrow(new IllegalStateException("permission lookup unavailable"));
        given(access.canManageByActorId(12L, EntitlementScopeKind.TEAM, 8L)).willReturn(true);
        given(teams.getSlugById(8L)).willReturn("my-team");
        given(locales.getLocales(List.of(12L))).willReturn(Map.of());
        listener().onHold(scopedEvent(EntitlementScopeKind.TEAM));
        var request = ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(runner).sendOne(request.capture());
        assertThat(request.getValue().recipientUserId()).isEqualTo(12L);
        verify(roles, never()).getSystemAdminUserIds();
    }

    private BillingContractPriceHoldNotificationListener listener() {
        return new BillingContractPriceHoldNotificationListener(runner, roles, locales, messages(),
                reconcileService, access, teams, organizations, new BillingPriceHoldOperationsRecipients(roles),
                featureFlags);
    }

    private ResourceBundleMessageSource messages() {
        var source = new ResourceBundleMessageSource();
        source.setBasename("messages");
        source.setDefaultEncoding("UTF-8");
        source.setFallbackToSystemLocale(false);
        return source;
    }

    private BillingContractPriceHoldEvent event() {
        return new BillingContractPriceHoldEvent(contractId, EntitlementScopeKind.USER, 8L,
                "ITEM_MISMATCH", Instant.EPOCH);
    }

    private BillingContractPriceHoldEvent scopedEvent(EntitlementScopeKind kind) {
        return new BillingContractPriceHoldEvent(contractId, kind, 8L, "ITEM_MISMATCH", Instant.EPOCH);
    }
}
