package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

/**
 * F22.1 第二波: {@link ScopeWidgetSummaryService} の単体テスト（ブログ・カレンダー中心）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeWidgetSummaryService 単体テスト")
class ScopeWidgetSummaryServiceTest {

    @Mock
    private BlogPostRepository blogPostRepository;
    @Mock
    private com.mannschaft.app.chat.repository.ChatChannelRepository chatChannelRepository;
    @Mock
    private com.mannschaft.app.chat.repository.ChatChannelMemberRepository chatChannelMemberRepository;
    @Mock
    private ScheduleRepository scheduleRepository;
    @Mock
    private com.mannschaft.app.timeline.repository.TimelinePostRepository timelinePostRepository;
    @Mock
    private com.mannschaft.app.bulletin.repository.BulletinThreadRepository bulletinThreadRepository;
    @Mock
    private com.mannschaft.app.bulletin.repository.BulletinReadStatusRepository bulletinReadStatusRepository;
    @Mock
    private NameResolverService nameResolverService;
    @Mock
    private ContentVisibilityChecker contentVisibilityChecker;

    @Mock
    private com.mannschaft.app.bulletin.service.BulletinUnreadQueryService bulletinUnreadQueryService;
    @Mock
    private com.mannschaft.app.chat.service.ChatMemberBatchQueryService chatMemberBatchQueryService;
    @InjectMocks
    private ScopeWidgetSummaryService service;

    /** CMP-017b 第五隊: filterAccessible は既定で「渡された ID を全て可視」として通す（pass-through）。 */
    @org.junit.jupiter.api.BeforeEach
    void stubVisibilityPassThrough() {
        org.mockito.Mockito.lenient()
                .when(contentVisibilityChecker.filterAccessible(any(), org.mockito.ArgumentMatchers.anyCollection(), any()))
                .thenAnswer(inv -> {
                    java.util.Collection<Long> ids = inv.getArgument(1);
                    return new java.util.HashSet<>(ids);
                });
    }

    @Nested
    @DisplayName("buildLatestBlogPosts")
    class Blog {

        @Test
        @DisplayName("TEAM: 直近公開記事を author 名解決つきで返す")
        void team_blog() {
            BlogPostEntity post = BlogPostEntity.builder()
                    .teamId(10L).authorId(99L).title("お知らせ").slug("team-news")
                    .status(PostStatus.PUBLISHED).publishedAt(LocalDateTime.now()).build();
            Page<BlogPostEntity> page = new PageImpl<>(List.of(post));
            given(blogPostRepository.findByTeamIdAndStatusOrderByPinnedDescPublishedAtDesc(
                    eq(10L), eq(PostStatus.PUBLISHED), any(Pageable.class))).willReturn(page);
            given(nameResolverService.resolveUserDisplayNames(List.of(99L)))
                    .willReturn(Map.of(99L, "山田太郎"));

            List<Map<String, Object>> result = service.buildLatestBlogPosts("TEAM", 10L);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).get("title")).isEqualTo("お知らせ");
            assertThat(result.get(0).get("slug")).isEqualTo("team-news");
            assertThat(result.get(0).get("author")).isEqualTo("山田太郎");
            assertThat(result.get(0)).containsKey("published_at");
        }

        @Test
        @DisplayName("記事なしは空配列を正直に返す")
        void blog_空() {
            given(blogPostRepository.findByOrganizationIdAndStatusOrderByPinnedDescPublishedAtDesc(
                    eq(20L), eq(PostStatus.PUBLISHED), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of()));

            List<Map<String, Object>> result = service.buildLatestBlogPosts("ORGANIZATION", 20L);

            assertThat(result).isEmpty();
        }
    }

    @Nested
    @DisplayName("buildCalendarSummary")
    class Calendar {

        private ScheduleEntity event(LocalDateTime startAt, String title) {
            return ScheduleEntity.builder()
                    .teamId(10L).title(title).startAt(startAt)
                    .eventType(EventType.MEETING)
                    .visibility(ScheduleVisibility.MEMBERS_ONLY)
                    .minViewRole(MinViewRole.MEMBER_PLUS)
                    .status(ScheduleStatus.SCHEDULED)
                    .build();
        }

        @Test
        @DisplayName("days_with_events と next_event を集計する")
        void calendar_集計() {
            LocalDate today = LocalDate.now(ZoneId.of("UTC"));
            LocalDateTime e1 = today.atTime(10, 0);
            LocalDateTime e2 = today.plusDays(2).atTime(9, 0);
            // すべての scopeEvents 呼び出しに対し同じ 2 件を返す（件数・日集合・next を検証）
            given(scheduleRepository.findByTeamIdAndStartAtBetweenOrderByStartAtAsc(eq(10L), any(), any()))
                    .willReturn(List.of(event(e1, "今日の会議"), event(e2, "明後日の会議")));

            Map<String, Object> result = service.buildCalendarSummary("TEAM", 10L, ZoneId.of("UTC"), 7L);

            assertThat(result).containsKeys("events_today", "events_this_week", "next_event", "days_with_events");
            @SuppressWarnings("unchecked")
            List<Integer> days = (List<Integer>) result.get("days_with_events");
            assertThat(days).contains(today.getDayOfMonth());
        }

        @Test
        @DisplayName("CMP-017b 第五隊 AC-13: 不可視な予定は next_event / 件数 / days_with_events から除外される")
        void calendar_不可視予定は除外() {
            LocalDate today = LocalDate.now(ZoneId.of("UTC"));
            LocalDateTime e1 = today.atTime(10, 0);
            ScheduleEntity hidden = event(e1, "応援者に見せないMEMBER_PLUS予定");
            org.springframework.test.util.ReflectionTestUtils.setField(hidden, "id", 99L);
            given(scheduleRepository.findByTeamIdAndStartAtBetweenOrderByStartAtAsc(eq(10L), any(), any()))
                    .willReturn(List.of(hidden));
            // filterAccessible は空集合を返す（応援者には不可視）。
            given(contentVisibilityChecker.filterAccessible(any(), any(), any()))
                    .willReturn(java.util.Set.of());

            Map<String, Object> result = service.buildCalendarSummary("TEAM", 10L, ZoneId.of("UTC"), 7L);

            assertThat(result.get("events_today")).isEqualTo(0L);
            assertThat(result.get("events_this_week")).isEqualTo(0L);
            assertThat(result.get("next_event")).isNull();
            assertThat((List<?>) result.get("days_with_events")).isEmpty();
        }

        @Test
        @DisplayName("CMP-017b 第五隊: 塞ぎすぎていない側 — SUPPORTER_PLUS 予定は可視なら通常どおり集計される")
        void calendar_可視な予定はSUPPORTER_PLUSでも集計される() {
            // next_event 判定（実装側）は LocalDateTime.now()（システムデフォルトTZ）で比較するため、
            // テストもシステムデフォルトTZの「現在」から1時間後に固定する（UTC基準だと環境のTZ次第でずれる）。
            LocalDateTime e1 = LocalDateTime.now().plusHours(1);
            ScheduleEntity visible = ScheduleEntity.builder()
                    .teamId(10L).title("応援者にも見えるSUPPORTER_PLUS予定").startAt(e1)
                    .eventType(EventType.MEETING)
                    .visibility(ScheduleVisibility.MEMBERS_ONLY)
                    .minViewRole(MinViewRole.SUPPORTER_PLUS)
                    .status(ScheduleStatus.SCHEDULED)
                    .build();
            org.springframework.test.util.ReflectionTestUtils.setField(visible, "id", 42L);
            given(scheduleRepository.findByTeamIdAndStartAtBetweenOrderByStartAtAsc(eq(10L), any(), any()))
                    .willReturn(List.of(visible));
            given(contentVisibilityChecker.filterAccessible(any(), any(), any()))
                    .willReturn(java.util.Set.of(42L));

            Map<String, Object> result = service.buildCalendarSummary("TEAM", 10L, ZoneId.of("UTC"), 7L);

            // next_event 判定はシステムデフォルトTZの「現在」基準（実装側の既存仕様を維持）。
            // events_today は zoneId=UTC 基準のため環境TZ次第でずれうるので、本テストでは next_event のみ検証する。
            assertThat(result.get("next_event")).isEqualTo("応援者にも見えるSUPPORTER_PLUS予定");
        }
    }

    @Nested
    @DisplayName("組織スコープの新規実装")
    class OrgScope {

        @Test
        @DisplayName("buildOrgLatestPosts: 実体なしは空配列を返す")
        void orgPosts_空() {
            given(timelinePostRepository.findFeedByScopeType(
                    eq(com.mannschaft.app.timeline.PostScopeType.ORGANIZATION), anyLong(), any(Pageable.class)))
                    .willReturn(List.of());

            assertThat(service.buildOrgLatestPosts(20L)).isEmpty();
        }

        @Test
        @DisplayName("buildOrgUpcomingEvents: 今後7日のイベントを返す")
        void orgUpcoming() {
            ScheduleEntity ev = ScheduleEntity.builder()
                    .organizationId(20L).title("総会").startAt(LocalDateTime.now().plusDays(1))
                    .eventType(EventType.EVENT).visibility(ScheduleVisibility.ORGANIZATION)
                    .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED).build();
            given(scheduleRepository.findByOrganizationIdAndStartAtBetweenOrderByStartAtAsc(eq(20L), any(), any()))
                    .willReturn(List.of(ev));

            List<Map<String, Object>> result = service.buildOrgUpcomingEvents(20L, 7L);
            assertThat(result).hasSize(1);
            assertThat(result.get(0).get("title")).isEqualTo("総会");
        }

        @Test
        @DisplayName("buildOrgUnreadThreads: bulletin_threads(直近3件) と bulletin_count を同時に返す（AC-B4）")
        @SuppressWarnings("unchecked")
        void orgUnreadThreads_bulletinThreads() {
            var t1 = thread(1L, "組織スレA", false, LocalDateTime.of(2026, 7, 2, 0, 0));
            var t2 = thread(2L, "組織スレB", false, LocalDateTime.of(2026, 7, 1, 0, 0));
            given(bulletinThreadRepository.findVisibleByScope(eq(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION), eq(20L), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(t1, t2)));
            // CMP-261103-1225: 既読判定はスレッドごとではなく既読 ID の一括取得 1 回
            given(bulletinUnreadQueryService.findReadThreadIds(eq(List.of(1L, 2L)), eq(7L)))
                    .willReturn(new java.util.HashSet<>(Set.of(2L)));
            // チャンネルなし（未読チャット 0）
            given(chatChannelRepository.findByOrganizationIdAndIsArchivedFalseOrderByLastMessageAtDesc(20L))
                    .willReturn(List.of());

            Map<String, Object> result = service.buildOrgUnreadThreads(20L, 7L);

            assertThat(result).containsKeys("bulletin_count", "chat_count", "bulletin_threads");
            assertThat(result.get("bulletin_count")).isEqualTo(1L); // t1 のみ未読
            List<Map<String, Object>> threads = (List<Map<String, Object>>) result.get("bulletin_threads");
            assertThat(threads).hasSize(2);
            assertThat(threads.get(0)).containsKeys("id", "title", "updated_at", "is_read");
            assertThat(threads.get(0).get("id")).isEqualTo(1L);
            assertThat(threads.get(0).get("is_read")).isEqualTo(false);
            assertThat(threads.get(1).get("is_read")).isEqualTo(true);
        }

        @Test
        @DisplayName("buildThreadListForScope: 直近3件をクエリ順で id/title/updated_at/is_read 付きで返す（AC-B2/B3）")
        @SuppressWarnings("unchecked")
        void threadList_直近3件() {
            var pinned = thread(1L, "固定", true, LocalDateTime.of(2026, 6, 1, 0, 0));
            var newest = thread(2L, "最新", false, LocalDateTime.of(2026, 7, 2, 0, 0));
            var mid = thread(3L, "中間", false, LocalDateTime.of(2026, 7, 1, 0, 0));
            given(bulletinThreadRepository.findVisibleByScope(eq(com.mannschaft.app.bulletin.ScopeType.TEAM), eq(10L), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(pinned, newest, mid)));
            given(bulletinUnreadQueryService.findReadThreadIds(any(), eq(7L))).willReturn(new java.util.HashSet<>());

            List<Map<String, Object>> result = service.buildThreadListForScope("TEAM", 10L, 7L);

            assertThat(result).hasSize(3);
            assertThat(result).extracting(m -> m.get("id")).containsExactly(1L, 2L, 3L);
            assertThat(result.get(0)).containsKeys("id", "title", "updated_at", "is_read");
        }

        @Test
        @DisplayName("buildThreadListForScope: スレッドなしは空配列を正直に返す")
        void threadList_空() {
            given(bulletinThreadRepository.findVisibleByScope(eq(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION), eq(20L), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of()));

            assertThat(service.buildThreadListForScope("ORGANIZATION", 20L, 7L)).isEmpty();
        }

        private com.mannschaft.app.bulletin.entity.BulletinThreadEntity thread(
                Long id, String title, boolean pinned, LocalDateTime updatedAt) {
            return com.mannschaft.app.bulletin.entity.BulletinThreadEntity.builder()
                    .id(id)
                    .scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM)
                    .scopeId(10L)
                    .title(title)
                    .body("body")
                    .isPinned(pinned)
                    .updatedAt(updatedAt)
                    .build();
        }
    }
}
