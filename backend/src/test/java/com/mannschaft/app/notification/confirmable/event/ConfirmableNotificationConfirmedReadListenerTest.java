package com.mannschaft.app.notification.confirmable.event;

import com.mannschaft.app.notification.repository.NotificationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.Mockito.verify;

/**
 * {@link ConfirmableNotificationConfirmedReadListener} の単体テスト（CMP-261002-1602 AC1-3）。
 * 実 DB での既読化・インボックスのカード状態は {@code ConfirmableInboxAggregationIT} が持つ。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ConfirmableNotificationConfirmedReadListener 単体テスト")
class ConfirmableNotificationConfirmedReadListenerTest {

    @Mock
    private NotificationRepository notificationRepository;

    @InjectMocks
    private ConfirmableNotificationConfirmedReadListener listener;

    @Test
    @DisplayName("確認イベントで、本人宛ての同じソースキーの受信者向け通知行を既読にする（送信者アラートは含めない）")
    void 確認イベントで本人の通知行を既読にする() {
        listener.onConfirmed(new ConfirmableNotificationConfirmedEvent(100L, 1L, LocalDateTime.of(2026, 12, 2, 0, 0)));

        verify(notificationRepository).markAsReadByUserIdAndSource(
                1L, "CONFIRMABLE_NOTIFICATION", 100L,
                List.of("CONFIRMABLE_NOTIFICATION", "RECRUITMENT_PENALTY_APPLIED",
                        "CONFIRMABLE_NOTIFICATION_REMINDER", "CONFIRMABLE_NOTIFICATION_REMINDER_1",
                        "CONFIRMABLE_NOTIFICATION_REMINDER_2"));
    }
}
