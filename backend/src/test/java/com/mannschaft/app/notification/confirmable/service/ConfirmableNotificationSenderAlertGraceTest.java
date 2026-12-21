package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationSettingsRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ConfirmableNotificationSenderAlertGraceTest {
    @Mock private ConfirmableNotificationRepository notificationRepository;
    @Mock private ConfirmableNotificationRecipientRepository recipientRepository;
    @Mock private ConfirmableNotificationSettingsRepository settingsRepository;
    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private ConfirmableNotificationEntity notification;
    @InjectMocks private ConfirmableNotificationReminderRunner runner;

    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 1, 1, 10, 0);

    private void eligibleNotification() {
        when(notificationRepository.findById(1L)).thenReturn(Optional.of(notification));
        when(notification.isSenderAlertPending()).thenReturn(true);
        when(notification.getStatus()).thenReturn(ConfirmableNotificationStatus.ACTIVE);
        when(notification.getCreatedByUserId()).thenReturn(2L);
        when(notification.getCreatedAt()).thenReturn(CREATED);
    }

    @Test
    void 五分未満は待機し送信済みを消費しない() {
        eligibleNotification();

        assertThat(runner.evaluateSenderAlert(1L, CREATED.plusMinutes(5).minusNanos(1))).isEmpty();

        verify(settingsRepository, never()).findByScopeTypeAndScopeId(any(), anyLong());
        verify(notificationRepository, never()).findByIdForUpdate(anyLong());
    }

    @Test
    void 五分ちょうどと以後は閾値未満なら判定対象() {
        eligibleNotification();
        when(notification.getId()).thenReturn(1L);
        when(notification.getScopeId()).thenReturn(1L);
        when(notification.getScopeType()).thenReturn(com.mannschaft.app.membership.ScopeType.TEAM);
        when(recipientRepository.countByConfirmableNotificationIdAndExcludedAtIsNull(1L)).thenReturn(1L);

        assertThat(runner.evaluateSenderAlert(1L, CREATED.plusMinutes(5))).isPresent();
        assertThat(runner.evaluateSenderAlert(1L, CREATED.plusMinutes(6))).isPresent();
    }

    @Test
    void 猶予経過後も確認率が閾値以上なら送らない() {
        eligibleNotification();
        when(notification.getId()).thenReturn(1L);
        when(recipientRepository.countByConfirmableNotificationIdAndExcludedAtIsNull(1L)).thenReturn(1L);
        when(recipientRepository.countByConfirmableNotificationIdAndIsConfirmedTrue(1L)).thenReturn(1L);

        assertThat(runner.evaluateSenderAlert(1L, CREATED.plusMinutes(5))).isEmpty();
    }
}
