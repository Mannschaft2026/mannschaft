package com.mannschaft.app.notification.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** CMP-261231-2120: {@link NotificationSnoozeService} の単体テスト（時刻が来た通知を送る・送らないの判定）。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("NotificationSnoozeService 単体テスト")
class NotificationSnoozeServiceTest {

    private static final Long USER_ID = 1L;
    private static final Long NOTIFICATION_ID = 100L;

    @Mock private NotificationRepository notificationRepository;
    @Mock private NotificationDispatchService notificationDispatchService;
    @Mock private ExtendedScopeTypeGuard extendedScopeTypeGuard;
    @InjectMocks private NotificationSnoozeService service;

    @Test
    @DisplayName("未読なら元の通知の行を配信へ渡す")
    void unread_isDispatched() {
        NotificationEntity row = stub(NotificationScopeType.TEAM, false);

        assertThat(service.redeliverIfUnread(USER_ID, NOTIFICATION_ID)).isTrue();

        verify(notificationDispatchService).dispatch(row);
    }

    @Test
    @DisplayName("スヌーズ中に既読になっていれば送らない")
    void read_isNotDispatched() {
        stub(NotificationScopeType.TEAM, true);

        assertThat(service.redeliverIfUnread(USER_ID, NOTIFICATION_ID)).isFalse();

        verifyNoInteractions(notificationDispatchService);
    }

    @Test
    @DisplayName("行が無い・本人に見えないなら送らない")
    void missing_isNotDispatched() {
        given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.empty());

        assertThat(service.redeliverIfUnread(USER_ID, NOTIFICATION_ID)).isFalse();

        verifyNoInteractions(notificationDispatchService);
    }

    @Test
    @DisplayName("閉鎖中は範囲外スコープ（委員会）の通知を送らず、範囲内は送る")
    void closedScope_isNotDispatched() {
        given(extendedScopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        stub(NotificationScopeType.COMMITTEE, false);
        assertThat(service.redeliverIfUnread(USER_ID, NOTIFICATION_ID)).isFalse();
        verifyNoInteractions(notificationDispatchService);

        NotificationEntity open = stub(NotificationScopeType.TEAM, false);
        assertThat(service.redeliverIfUnread(USER_ID, NOTIFICATION_ID)).isTrue();
        verify(notificationDispatchService).dispatch(open);
    }

    private NotificationEntity stub(NotificationScopeType scopeType, boolean read) {
        NotificationEntity row = NotificationEntity.builder().userId(USER_ID).notificationType("TEST")
                .priority(NotificationPriority.NORMAL).title("題名").body("本文").sourceType("SYSTEM")
                .scopeType(scopeType).scopeId(5L).isRead(read).build();
        given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.of(row));
        return row;
    }
}
