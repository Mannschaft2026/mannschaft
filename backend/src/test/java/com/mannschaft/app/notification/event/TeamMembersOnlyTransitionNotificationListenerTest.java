package com.mannschaft.app.notification.event;

import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationBulkFanoutService;
import com.mannschaft.app.team.event.TeamMembersOnlyTransitionedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.support.StaticMessageSource;

import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-T: 非公開化の通知リスナー（受信者本人のスコープ・1,000 件単位・失敗の観測）。
 */
@DisplayName("CMP-261124-0159 TeamMembersOnlyTransitionNotificationListener 単体テスト")
class TeamMembersOnlyTransitionNotificationListenerTest {

    private final NotificationBulkFanoutService fanout = mock(NotificationBulkFanoutService.class);
    private final UserLocaleCache locales = mock(UserLocaleCache.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final TeamMembersOnlyTransitionNotificationListener listener = new TeamMembersOnlyTransitionNotificationListener(
            fanout, locales, new StaticMessageSource(), meterRegistry);

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("AC-0159-54: 外したサポーターとゲストに 1 人 1 通（重複除去）・受信者本人のスコープ（PERSONAL）・遷移先はチームのトップ")
    void 外した本人だけに受信者本人のスコープで送る() {
        when(locales.getLocales(anyCollection())).thenReturn(Map.of());

        listener.onTeamMembersOnlyTransitioned(new TeamMembersOnlyTransitionedEvent(10L, "shiren", "試練チーム", 1L,
                List.of(21L, 22L), List.of(22L, 31L)));

        ArgumentCaptor<List<NotificationBulkFanoutService.RecipientMessage>> rows = ArgumentCaptor.forClass(List.class);
        verify(fanout).insertAndDispatchChunk(rows.capture(), eq("TEAM_MEMBERS_ONLY_REMOVED"),
                eq(NotificationPriority.NORMAL), eq("TEAM_VISIBILITY_TRANSITION"), eq(10L),
                eq(NotificationScopeType.PERSONAL), isNull(), eq("/teams/shiren"), eq(1L), isNull());
        assertThat(rows.getValue()).extracting(NotificationBulkFanoutService.RecipientMessage::userId)
                .containsExactly(21L, 22L, 31L);
        assertThat(rows.getValue().get(0).title()).contains("試練チーム");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("AC-0159-103: 1,000 件単位で投入し、1 区切りの失敗はメトリクスに数えて他の区切りを続ける")
    void 千件単位で失敗を観測できる() {
        when(locales.getLocales(anyCollection())).thenReturn(Map.of());
        doThrow(new IllegalStateException("試練")).doNothing().when(fanout).insertAndDispatchChunk(
                any(List.class), any(), any(), any(), any(), any(), any(), any(), any(), any());
        List<Long> supporters = LongStream.rangeClosed(1, 2500).boxed().toList();

        listener.onTeamMembersOnlyTransitioned(new TeamMembersOnlyTransitionedEvent(10L, "shiren", "試練チーム", 1L,
                supporters, List.of()));

        verify(fanout, times(3)).insertAndDispatchChunk(any(List.class), any(), any(), any(), any(), any(), any(),
                any(), any(), any());
        assertThat(meterRegistry.counter(TeamMembersOnlyTransitionNotificationListener.FAILURE_METRIC).count())
                .isEqualTo(1000.0);
    }

    @Test
    @DisplayName("CMP-261124-0159: event-pool（満杯で AbortPolicy）ではなく、満杯でも CallerRuns で取りこぼさない notification-fanout-pool に載せる")
    void 満杯でも失われないプールに載せる() throws Exception {
        org.springframework.scheduling.annotation.Async async = TeamMembersOnlyTransitionNotificationListener.class
                .getMethod("onTeamMembersOnlyTransitioned", TeamMembersOnlyTransitionedEvent.class)
                .getAnnotation(org.springframework.scheduling.annotation.Async.class);
        assertThat(async).isNotNull();
        assertThat(async.value()).isEqualTo("notification-fanout-pool");
    }
}
