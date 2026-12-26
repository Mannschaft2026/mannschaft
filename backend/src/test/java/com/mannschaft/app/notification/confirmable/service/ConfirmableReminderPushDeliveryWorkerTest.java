package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.dto.MyConfirmableNotificationResponse;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.service.ConfirmableReminderPushDeliveryRepository.Claim;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.PushSubscriptionEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.notification.repository.PushSubscriptionRepository;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationDispatchService.ReminderPushNotification;
import com.mannschaft.app.notification.service.NotificationDispatchService.ReminderPushSubscription;
import com.mannschaft.app.notification.service.WebPushService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ConfirmableReminderPushDeliveryWorkerTest {
    private static final Instant NOW = Instant.parse("2026-12-26T09:00:00Z");
    private final ConfirmableReminderPushDeliveryRepository deliveries =
            mock(ConfirmableReminderPushDeliveryRepository.class);
    private final NotificationRepository notifications = mock(NotificationRepository.class);
    private final PushSubscriptionRepository subscriptions = mock(PushSubscriptionRepository.class);
    private final MyConfirmableNotificationReader reader = mock(MyConfirmableNotificationReader.class);
    private final NotificationDispatchService dispatch = mock(NotificationDispatchService.class);
    private final ConfirmableReminderPushDeliveryWorker worker = new ConfirmableReminderPushDeliveryWorker(
            deliveries, notifications, subscriptions, reader, dispatch, Clock.fixed(NOW, ZoneOffset.UTC),
            new SimpleMeterRegistry());
    private final Claim claim = new Claim(UUID.randomUUID(), 1L, 2L, UUID.randomUUID(), 0,
            NOW.plusSeconds(3600), NOW.plusSeconds(60));
    private final NotificationEntity unread = NotificationEntity.builder()
            .id(1L).userId(3L).scopeType(NotificationScopeType.TEAM).scopeId(4L)
            .notificationType("CONFIRMABLE_NOTIFICATION_REMINDER_1")
            .sourceType("CONFIRMABLE_NOTIFICATION").sourceId(5L).isRead(false).build();
    private final PushSubscriptionEntity subscription = PushSubscriptionEntity.builder().id(2L).userId(3L).build();

    @BeforeEach
    void setUp() {
        when(notifications.findById(1L)).thenReturn(Optional.of(unread));
        when(subscriptions.findById(2L)).thenReturn(Optional.of(subscription));
        when(reader.read(5L, 3L)).thenReturn(MyConfirmableNotificationResponse.builder()
                .id(5L).scopeType(ScopeType.TEAM).scopeId(4L)
                .status(ConfirmableNotificationStatus.ACTIVE).isConfirmed(false).build());
        when(deliveries.isClaimActive(claim, NOW)).thenReturn(true);
        when(deliveries.isEligibleOnPrimary(any(), any())).thenReturn(true);
    }

    @Test
    void providerAcceptanceIsRecordedForThisSubscription() {
        when(dispatch.sendReminderPushOnce(
                ReminderPushNotification.from(unread), ReminderPushSubscription.from(subscription)))
                .thenReturn(new WebPushService.PushAttempt(WebPushService.PushStatus.ACCEPTED, null));

        worker.process(claim);

        verify(dispatch).sendReminderPushOnce(
                ReminderPushNotification.from(unread), ReminderPushSubscription.from(subscription));
        verify(deliveries).markSent(claim, NOW);
    }

    @Test
    void currentRecipientAccessIsRequired() {
        when(reader.read(5L, 3L)).thenThrow(new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));

        worker.process(claim);

        verify(dispatch, never()).sendReminderPushOnce(any(), any());
        verify(deliveries).markSkipped(claim, NOW, "INELIGIBLE");
    }

    @Test
    void subscriptionOfAnotherUserIsNeverUsed() {
        when(subscriptions.findById(2L))
                .thenReturn(Optional.of(PushSubscriptionEntity.builder().id(2L).userId(6L).build()));

        worker.process(claim);

        verify(dispatch, never()).sendReminderPushOnce(any(), any());
        verify(deliveries).markSkipped(claim, NOW, "SUBSCRIPTION");
    }

    @Test
    void staleLeaseCannotSend() {
        when(deliveries.isClaimActive(claim, NOW)).thenReturn(false);

        worker.process(claim);

        verify(dispatch, never()).sendReminderPushOnce(any(), any());
        verify(deliveries, never()).markSent(any(), any());
    }

    @Test
    void retryAfterDelaysOnlyThisSubscription() {
        when(dispatch.sendReminderPushOnce(
                ReminderPushNotification.from(unread), ReminderPushSubscription.from(subscription)))
                .thenReturn(new WebPushService.PushAttempt(WebPushService.PushStatus.RETRYABLE, Duration.ofMinutes(2)));

        worker.process(claim);

        verify(deliveries).reschedule(claim, NOW, NOW.plusSeconds(120), "TRANSIENT");
        verify(deliveries, never()).markSent(any(), any());
    }

    @Test
    void confirmedRecipientIsSkippedEvenIfNotificationIsUnread() {
        var confirmed = MyConfirmableNotificationResponse.builder().id(5L)
                .scopeType(ScopeType.TEAM).scopeId(4L)
                .status(ConfirmableNotificationStatus.ACTIVE).isConfirmed(true).build();
        when(reader.read(5L, 3L)).thenReturn(confirmed);

        worker.process(claim);

        verify(dispatch, never()).sendReminderPushOnce(any(), any());
        verify(deliveries).markSkipped(claim, NOW, "INELIGIBLE");
    }

    @Test
    void platformScopeMatchesTheSystemInboxScope() {
        var systemNotification = unread.toBuilder().scopeType(NotificationScopeType.SYSTEM).scopeId(null).build();
        when(notifications.findById(1L)).thenReturn(Optional.of(systemNotification));
        when(reader.read(5L, 3L)).thenReturn(MyConfirmableNotificationResponse.builder()
                .id(5L).scopeType(ScopeType.PLATFORM)
                .status(ConfirmableNotificationStatus.ACTIVE).isConfirmed(false).build());
        when(dispatch.sendReminderPushOnce(
                ReminderPushNotification.from(systemNotification), ReminderPushSubscription.from(subscription)))
                .thenReturn(new WebPushService.PushAttempt(WebPushService.PushStatus.ACCEPTED, null));

        worker.process(claim);

        verify(deliveries).markSent(claim, NOW);
    }

    @Test
    void providerDelayBeyondExpiryEndsTheReservation() {
        when(dispatch.sendReminderPushOnce(
                ReminderPushNotification.from(unread), ReminderPushSubscription.from(subscription)))
                .thenReturn(new WebPushService.PushAttempt(WebPushService.PushStatus.RETRYABLE,
                        Duration.ofSeconds(Long.MAX_VALUE)));

        worker.process(claim);

        verify(deliveries).markFailed(claim, NOW, "EXPIRED");
        verify(deliveries, never()).reschedule(any(), any(), any(), any());
    }

    @Test
    void sendIsSkippedWhenLeaseCannotCoverTheRequest() {
        Claim nearlyExpired = new Claim(claim.id(), 1L, 2L, claim.claimToken(), 0,
                claim.expiresAt(), NOW.plusSeconds(11));

        worker.process(nearlyExpired);

        verify(dispatch, never()).sendReminderPushOnce(any(), any());
    }

    @Test
    void retryBackoffCapsAtOneHour() {
        Claim repeated = new Claim(claim.id(), 1L, 2L, claim.claimToken(), 8,
                NOW.plusSeconds(7200), claim.leaseUntil());
        when(deliveries.isClaimActive(repeated, NOW)).thenReturn(true);
        when(dispatch.sendReminderPushOnce(
                ReminderPushNotification.from(unread), ReminderPushSubscription.from(subscription)))
                .thenReturn(new WebPushService.PushAttempt(WebPushService.PushStatus.RETRYABLE, null));

        worker.process(repeated);

        verify(deliveries).reschedule(repeated, NOW, NOW.plusSeconds(3600), "TRANSIENT");
    }

    @Test
    void tenthFailedAttemptEndsTheReservation() {
        Claim ninthFailure = new Claim(claim.id(), 1L, 2L, claim.claimToken(), 9,
                NOW.plusSeconds(7200), claim.leaseUntil());
        when(deliveries.isClaimActive(ninthFailure, NOW)).thenReturn(true);
        when(dispatch.sendReminderPushOnce(
                ReminderPushNotification.from(unread), ReminderPushSubscription.from(subscription)))
                .thenReturn(new WebPushService.PushAttempt(WebPushService.PushStatus.RETRYABLE, null));

        worker.process(ninthFailure);

        verify(deliveries).markFailed(ninthFailure, NOW, "TRANSIENT");
        verify(deliveries, never()).reschedule(any(), any(), any(), any());
    }

    @Test
    void primaryDatabaseCanSuppressSendingWhenReplicaStillShowsUnread() {
        when(deliveries.isEligibleOnPrimary(claim, NOW)).thenReturn(false);

        worker.process(claim);

        verify(dispatch, never()).sendReminderPushOnce(any(), any());
        verify(deliveries).markSkipped(claim, NOW, "INELIGIBLE");
    }

    @Test
    void primaryUnreadStateAllowsSendingIfReplicaStillShowsRead() {
        NotificationEntity stale = unread.toBuilder().isRead(true).build();
        when(notifications.findById(1L)).thenReturn(Optional.of(stale));
        when(dispatch.sendReminderPushOnce(
                ReminderPushNotification.from(stale), ReminderPushSubscription.from(subscription)))
                .thenReturn(new WebPushService.PushAttempt(WebPushService.PushStatus.ACCEPTED, null));

        worker.process(claim);

        verify(deliveries).markSent(claim, NOW);
    }

}
