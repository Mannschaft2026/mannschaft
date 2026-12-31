package com.mannschaft.app.inbox.service;

import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.notification.service.NotificationSnoozeService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("InboxSnoozeService: 時刻が来たときに知らせる項目の選び方（CMP-261231-2120）")
class InboxSnoozeServiceTest {

    private static final Long USER_ID = 1L;
    private static final OffsetDateTime UNTIL = OffsetDateTime.parse("2099-01-01T00:00:00Z");
    private static final InboxItemRef ALERT = new InboxItemRef(InboxSourceType.NOTIFICATION, 5L);
    private static final InboxItemRef NOTICE = new InboxItemRef(InboxSourceType.NOTIFICATION, 6L);

    @Mock private InboxAggregationService aggregationService;
    @Mock private InboxTriageService triageService;
    @Mock private NotificationSnoozeService notificationSnoozeService;
    @InjectMocks private InboxSnoozeService service;

    @Test
    @DisplayName("確認通知の受信者行なら、受信者向けの通知だけを知らせ役の候補にし、その通知を未読へ戻す")
    void confirmable_usesRecipientNotice() {
        InboxItemRef target = new InboxItemRef(InboxSourceType.CONFIRMABLE, 9L);
        given(notificationSnoozeService.findConfirmableRecipientNoticeIds(USER_ID, List.of(5L, 6L)))
                .willReturn(Set.of(6L));
        given(triageService.snooze(any(), any(), any(), any(), any(), any()))
                .willReturn(new InboxTriageService.SnoozeResult(null, NOTICE, List.of()));

        service.snooze(USER_ID, target, List.of(ALERT, NOTICE), UNTIL);

        verify(triageService).snooze(USER_ID, target.sourceType(), 9L, List.of(ALERT, NOTICE), List.of(NOTICE), UNTIL);
        verify(notificationSnoozeService).markUnreadForSnooze(USER_ID, 6L);
    }

    @ParameterizedTest
    @EnumSource(value = InboxSourceType.class, names = {"CONFIRMABLE", "NOTIFICATION"}, mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("確認通知・通知以外は、相手に通知があっても対象自身が知らせる（通知の既読は変えない）")
    void otherSources_notifyThemselves(InboxSourceType type) {
        InboxItemRef target = new InboxItemRef(type, 9L);
        given(triageService.snooze(any(), any(), any(), any(), any(), any()))
                .willReturn(new InboxTriageService.SnoozeResult(null, target, List.of()));

        service.snooze(USER_ID, target, List.of(NOTICE), UNTIL);

        verify(triageService).snooze(USER_ID, type, 9L, List.of(NOTICE), List.of(), UNTIL);
        verifyNoInteractions(notificationSnoozeService);
    }

    @Test
    @DisplayName("通知なら、相手に別の通知があっても対象自身が知らせる")
    void notification_notifiesItself() {
        given(triageService.snooze(any(), any(), any(), any(), any(), any()))
                .willReturn(new InboxTriageService.SnoozeResult(null, NOTICE, List.of()));

        service.snooze(USER_ID, NOTICE, List.of(ALERT), UNTIL);

        verify(triageService).snooze(USER_ID, NOTICE.sourceType(), 6L, List.of(ALERT), List.of(), UNTIL);
        verify(notificationSnoozeService).markUnreadForSnooze(USER_ID, 6L);
        verifyNoMoreInteractions(notificationSnoozeService);
    }
}
