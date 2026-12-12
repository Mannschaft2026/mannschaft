package com.mannschaft.app.notification.confirmable.event;

import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.repository.NotificationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * {@link ConfirmableNotificationClosedReadListener} の単体テスト（CMP-261002-1602 マスター裁定）。
 * 実 DB での既読化（全受信者・送信者アラート除外・ほかの確認通知を触らない）は
 * {@code ConfirmableNotificationClosedReadIT} が持つ。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ConfirmableNotificationClosedReadListener 単体テスト")
class ConfirmableNotificationClosedReadListenerTest {

    @Mock
    private NotificationRepository notificationRepository;

    @InjectMocks
    private ConfirmableNotificationClosedReadListener listener;

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ConfirmableNotificationStatus.class, names = {"CANCELLED", "EXPIRED"})
    @DisplayName("閉じたイベントで、同じソースキーの全受信者向け通知行を既読にする（送信者アラートは含めない）")
    void 閉じたイベントで全受信者の通知行を既読にする(ConfirmableNotificationStatus status) {
        listener.onClosed(new ConfirmableNotificationClosedEvent(100L, status));

        verify(notificationRepository).markAsReadBySource(
                "CONFIRMABLE_NOTIFICATION", 100L,
                List.of("CONFIRMABLE_NOTIFICATION", "RECRUITMENT_PENALTY_APPLIED",
                        "CONFIRMABLE_NOTIFICATION_REMINDER", "CONFIRMABLE_NOTIFICATION_REMINDER_1",
                        "CONFIRMABLE_NOTIFICATION_REMINDER_2"));
        verifyNoMoreInteractions(notificationRepository);
    }
}
