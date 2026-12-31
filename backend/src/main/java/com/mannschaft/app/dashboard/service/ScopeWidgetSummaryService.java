package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.bulletin.service.BulletinUnreadQueryService;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.service.ChatMemberBatchQueryService;
import com.mannschaft.app.dashboard.dto.ChatHubResponse;
import com.mannschaft.app.dashboard.dto.ChatHubSummaryDto;
import com.mannschaft.app.dashboard.dto.TeamChannelItemDto;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * F22.1 第二波: チーム/組織パネルの厳選ウィジェット用サマリ生成サービス（dashboard ドメイン）。
 *
 * <p>ブログ（④）・チャット（⑤）・カレンダー（⑥）のサマリと、組織スコープの
 * 今後の予定（①）・タイムライン（②）・掲示板（③）を生成する。各ドメインの既存
 * Repository / Service を流用し、key は新設・実装は再利用（04 §2.1 判断記録）。</p>
 *
 * <p>JSON 形状は設計書 02 §3.3 と FE 型 {@code dashboard-scope.ts} に合わせる。各 Map の
 * キーは既存ダッシュボードレスポンスと同じ snake_case で揃える。実体が無い場合は
 * 空配列 + 0 を正直に返す（フラグで握り潰さない・障害対応の原則）。</p>
 *
 * <p>設計書: docs/features/F22.1_swipe_scope_dashboard/02_api_design.md §3.3 /
 * 04_widgets.md §3 / §4</p>
 */
@Service
@RequiredArgsConstructor
public class ScopeWidgetSummaryService {

    private final BlogPostRepository blogPostRepository;
    private final ChatChannelRepository chatChannelRepository;
    private final ScheduleRepository scheduleRepository;
    private final TimelinePostRepository timelinePostRepository;
    private final BulletinUnreadQueryService bulletinUnreadQueryService;
    private final ChatMemberBatchQueryService chatMemberBatchQueryService;
    private final NameResolverService nameResolverService;
    private final ContentVisibilityChecker contentVisibilityChecker;

    /** 直近アイテムの件数（02 §3.3: ブログ/タイムライン等 直近 3 件）。 */
    private static final int RECENT_LIMIT = 3;
    /** チャットチャンネルのサマリ件数（02 §3.3: 直近 3 チャンネル）。 */
    private static final int CHAT_CHANNEL_LIMIT = 3;
    /** 掲示板スレッドのスキャン上限。 */
    private static final int BULLETIN_SCAN_LIMIT = 100;

    // ─────────────────────────────────────────────
    // ④ ブログ（チーム / 組織共通形）
    // ─────────────────────────────────────────────

    /**
     * 指定スコープの直近公開ブログ記事サマリ（直近 3 件）を返す。
     *
     * @param scopeType {@code "TEAM"} / {@code "ORGANIZATION"}
     * @param scopeId   スコープ ID
     * @return id / slug / title / author / published_at を含む Map のリスト（記事なしは空配列）
     */
    public List<Map<String, Object>> buildLatestBlogPosts(String scopeType, Long scopeId) {
        PageRequest top = PageRequest.of(0, RECENT_LIMIT);
        Page<BlogPostEntity> page = isOrganization(scopeType)
                ? blogPostRepository.findByOrganizationIdAndStatusOrderByPinnedDescPublishedAtDesc(
                        scopeId, PostStatus.PUBLISHED, top)
                : blogPostRepository.findByTeamIdAndStatusOrderByPinnedDescPublishedAtDesc(
                        scopeId, PostStatus.PUBLISHED, top);

        List<BlogPostEntity> posts = page.getContent();
        // 著者名をバッチ解決（N+1 回避）
        List<Long> authorIds = posts.stream()
                .map(BlogPostEntity::getAuthorId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, String> authorNames = authorIds.isEmpty()
                ? Map.of()
                : nameResolverService.resolveUserDisplayNames(authorIds);

        List<Map<String, Object>> result = new ArrayList<>(posts.size());
        for (BlogPostEntity p : posts) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", p.getId());
            map.put("slug", p.getSlug());
            map.put("title", p.getTitle());
            map.put("author", p.getAuthorId() != null ? authorNames.get(p.getAuthorId()) : null);
            map.put("published_at", p.getPublishedAt());
            result.add(map);
        }
        return result;
    }

    // ─────────────────────────────────────────────
    // ⑤ チャット（チーム / 組織共通形）
    // ─────────────────────────────────────────────

    /**
     * 指定スコープのチャットサマリを返す。
     *
     * <p>形状: {@code { total_unread, channels:[{id,name,unread_count,last_message_preview}]（直近3）}}。
     * 当該ユーザーが参加しているチャンネルのみを未読合計・チャンネル一覧に含める。</p>
     *
     * @param scopeType {@code "TEAM"} / {@code "ORGANIZATION"}
     * @param scopeId   スコープ ID
     * @param userId    閲覧ユーザー ID
     * @return total_unread / channels を含む Map
     */
    public Map<String, Object> buildChatSummary(String scopeType, Long scopeId, Long userId) {
        List<ChatChannelEntity> channels = scopeChannels(isOrganization(scopeType), scopeId);

        // CMP-261103-1225: チャンネルごとの findByChannelIdAndUserId（N+1）を、chat ドメインの照会 Service
        // 経由の 1 クエリへまとめる（参加チャンネルだけがキーを持つ）
        List<Long> channelIds = new ArrayList<>(channels.size());
        for (ChatChannelEntity ch : channels) {
            channelIds.add(ch.getId());
        }
        Map<Long, Integer> unreadByChannel = findViewableUnreadByChannel(userId, channelIds);

        long totalUnread = 0;
        List<Map<String, Object>> channelItems = new ArrayList<>();
        for (ChatChannelEntity ch : channels) {
            Long channelId = ch.getId();
            // 当該ユーザーがメンバーのチャンネルのみ対象（未参加チャンネルは要対応に含めない）
            Integer unreadOrNull = unreadByChannel.get(channelId);
            if (unreadOrNull == null) {
                continue;
            }
            int unread = unreadOrNull;
            totalUnread += unread;
            if (channelItems.size() < CHAT_CHANNEL_LIMIT) {
                Map<String, Object> map = new HashMap<>();
                map.put("id", channelId);
                map.put("name", ch.getName());
                map.put("unread_count", unread);
                map.put("last_message_preview", ch.getLastMessagePreview());
                channelItems.add(map);
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("total_unread", totalUnread);
        result.put("channels", channelItems);
        return result;
    }

    // ─────────────────────────────────────────────
    // ⑥ カレンダー（チーム / 組織共通形）
    // ─────────────────────────────────────────────

    /**
     * 指定スコープのカレンダーサマリを返す。
     *
     * <p>形状: {@code { events_today, events_this_week, next_event, days_with_events }}。
     * {@code days_with_events} は当月内でイベントがある日（1〜31）の昇順リスト。
     * {@code next_event} は現在以降の最も近いイベントのタイトル（無ければ null）。</p>
     *
     * @param scopeType {@code "TEAM"} / {@code "ORGANIZATION"}
     * @param scopeId   スコープ ID
     * @param zoneId    閲覧ユーザーのタイムゾーン（並行実行のため呼び出し元で解決して渡す）
     * @param userId    閲覧ユーザー ID（可視性判定用）
     * @return カレンダーサマリ Map
     */
    public Map<String, Object> buildCalendarSummary(String scopeType, Long scopeId, ZoneId zoneId, Long userId) {
        boolean org = isOrganization(scopeType);
        LocalDate today = LocalDate.now(zoneId != null ? zoneId : ZoneId.of("UTC"));
        LocalDateTime todayStart = today.atStartOfDay();
        LocalDateTime todayEnd = today.atTime(LocalTime.MAX);
        LocalDateTime weekEnd = todayStart.plusDays(7);
        LocalDateTime monthStart = today.withDayOfMonth(1).atStartOfDay();
        LocalDateTime monthEnd = monthStart.plusMonths(1);
        LocalDateTime widestEnd = todayStart.plusMonths(3);

        // F00 認可基盤連携（CMP-017b 第五隊）: today ⊂ week ⊂ month ⊂ 3か月先の入れ子期間を
        // 個別に 4 クエリ発行していたのを、最広範囲（todayStart〜3か月先）を 1 クエリで取得し
        // filterAccessible で可視性判定を通してからアプリ層で集計する（AC-13a/b/c）。
        List<ScheduleEntity> widest = scopeEvents(org, scopeId, todayStart, widestEnd);
        Set<Long> visibleIds = widest.isEmpty()
                ? Set.of()
                : contentVisibilityChecker.filterAccessible(
                        ReferenceType.SCHEDULE,
                        widest.stream().map(ScheduleEntity::getId).toList(),
                        userId);
        List<ScheduleEntity> visible = widest.stream().filter(e -> visibleIds.contains(e.getId())).toList();

        long eventsToday = 0;
        long eventsThisWeek = 0;
        TreeSet<Integer> daysWithEvents = new TreeSet<>();
        String nextEvent = null;
        LocalDateTime nextEventStart = null;
        for (ScheduleEntity e : visible) {
            LocalDateTime startAt = e.getStartAt();
            if (startAt == null) {
                continue;
            }
            if (!startAt.isAfter(todayEnd)) {
                eventsToday++;
            }
            if (!startAt.isAfter(weekEnd)) {
                eventsThisWeek++;
            }
            if (!startAt.isBefore(monthStart) && startAt.isBefore(monthEnd)) {
                daysWithEvents.add(startAt.toLocalDate().getDayOfMonth());
            }
            if (!startAt.isBefore(LocalDateTime.now())
                    && (nextEventStart == null || startAt.isBefore(nextEventStart))) {
                nextEventStart = startAt;
                nextEvent = e.getTitle();
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("events_today", eventsToday);
        result.put("events_this_week", eventsThisWeek);
        result.put("next_event", nextEvent);
        result.put("days_with_events", new ArrayList<>(daysWithEvents));
        return result;
    }

    // ─────────────────────────────────────────────
    // ① 今後の予定（組織スコープ・新規）
    // ─────────────────────────────────────────────

    /**
     * 組織スコープの今後の予定（今後 7 日間・最大 10 件）を返す。チーム版と同形。
     *
     * @param orgId  組織 ID
     * @param userId 閲覧ユーザー ID（可視性判定用）
     * @return start_at 昇順の予定 Map リスト
     */
    public List<Map<String, Object>> buildOrgUpcomingEvents(Long orgId, Long userId) {
        LocalDateTime now = LocalDateTime.now();
        List<ScheduleEntity> events = scheduleRepository
                .findByOrganizationIdAndStartAtBetweenOrderByStartAtAsc(orgId, now, now.plusDays(7));
        // F00 認可基盤連携（CMP-017b 第五隊）: 組織所属だけで取得しており min_view_role
        // 等の可視性判定を通していなかった。
        Set<Long> visibleIds = events.isEmpty()
                ? Set.of()
                : contentVisibilityChecker.filterAccessible(
                        ReferenceType.SCHEDULE,
                        events.stream().map(ScheduleEntity::getId).toList(),
                        userId);
        return events.stream()
                .filter(e -> visibleIds.contains(e.getId()))
                .limit(10)
                .map(this::toScheduleMap)
                .toList();
    }

    // ─────────────────────────────────────────────
    // ② タイムライン（組織スコープ・新規）
    // ─────────────────────────────────────────────

    /**
     * 組織スコープの最新タイムライン投稿（直近 3 件）を返す。チーム版（teamLatestPosts）と同形。
     * 実体が無ければ空配列を正直に返す。
     *
     * @param orgId 組織 ID
     * @return id / content / created_at を含む Map リスト
     */
    public List<Map<String, Object>> buildOrgLatestPosts(Long orgId) {
        List<TimelinePostEntity> posts = timelinePostRepository
                .findFeedByScopeType(PostScopeType.ORGANIZATION, orgId, PageRequest.of(0, RECENT_LIMIT));
        return posts.stream().map(this::toTimelinePostMap).toList();
    }

    // ─────────────────────────────────────────────
    // ③ 掲示板（組織スコープ・新規）
    // ─────────────────────────────────────────────

    /**
     * 組織スコープの未読掲示板スレッド集計を返す。チーム版（teamUnreadThreads）と同形。
     *
     * @param orgId  組織 ID
     * @param userId 閲覧ユーザー ID
     * @return bulletin_count / chat_count を含む Map（chat はスコープ別チャット未読合計）
     */
    public Map<String, Object> buildOrgUnreadThreads(Long orgId, Long userId) {
        // CMP-261126-2258: 親アンケートが下書きの間、非著者の集計・一覧から専用スレッドを除く（DB 側で除外）。
        // bulletin の Repository と下書きの判定は bulletin ドメインの照会 Service が扱う（番人 D-5）。
        List<BulletinUnreadQueryService.ThreadSummary> threads = bulletinUnreadQueryService.findVisibleRecentThreads(
                com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, orgId, userId, BULLETIN_SCAN_LIMIT);
        // CMP-261103-1225: スレッドごとの既読判定（N+1）を、bulletin ドメインの照会 Service 経由で
        // 既読スレッド ID を 1 クエリで一括取得する形へまとめる。未読数 = 走査スレッド数 − 既読数
        //（既読集合は走査スレッドの部分集合で重複を持たないため、1 件ずつ判定した修正前と同じ件数になる）。
        List<Long> threadIds = new ArrayList<>();
        for (BulletinUnreadQueryService.ThreadSummary thread : threads) {
            threadIds.add(thread.id());
        }
        Set<Long> readIds = bulletinUnreadQueryService.findReadThreadIds(threadIds, userId);
        long unreadBulletin = threadIds.size() - readIds.size();

        // 直近スレッド一覧（クエリ順 = isPinned降順→updated_at降順 の先頭3件）を同時に構築する。
        List<Map<String, Object>> threadList = mapRecentThreads(threads, userId);

        // 組織スコープのチャット未読合計（当該ユーザーが参加するチャンネルのみ）
        // CMP-261103-1225: チャンネルごとの取得（N+1）を chat ドメインの照会 Service 経由の 1 クエリへまとめる
        List<ChatChannelEntity> channels = scopeChannels(true, orgId);
        List<Long> channelIds = new ArrayList<>(channels.size());
        for (ChatChannelEntity ch : channels) {
            channelIds.add(ch.getId());
        }
        long unreadChat = 0;
        for (Integer unread : findViewableUnreadByChannel(userId, channelIds).values()) {
            unreadChat += unread;
        }

        Map<String, Object> result = new HashMap<>();
        result.put("bulletin_count", unreadBulletin);
        result.put("chat_count", unreadChat);
        result.put("bulletin_threads", threadList);
        return result;
    }

    /**
     * dashboard-scope-panel-content 第二陣: 指定スコープの直近掲示板スレッド一覧（直近 3 件）を返す。
     *
     * <p>掲示板の「件数のみ」ウィジェットを「直近スレッド一覧」にコンテンツ化するための共通メソッド。
     * 既存クエリ {@code findByScopeTypeAndScopeIdOrderByIsPinnedDescUpdatedAtDesc}
     * （isPinned 降順 → updated_at 降順）で取得し、先頭 3 件を {@code {id,title,updated_at,is_read}} の
     * Map へ変換する。nested DTO / record は作らず Map で統一する（同名 record 衝突・OpenAPI nested
     * schema 衝突回避）。実体が無ければ空配列を正直に返す（握り潰さない）。</p>
     *
     * <p>IDOR 注意: {@code scopeType/scopeId} で取得スレッドを当該スコープに限定する。
     * 呼び出し元（DashboardService）が会員コンテキストで動くため、これで当該スコープの会員のみに閉じる。</p>
     *
     * @param scopeType {@code "TEAM"} / {@code "ORGANIZATION"}
     * @param scopeId   スコープ ID
     * @param userId    閲覧ユーザー ID（is_read 判定に使用）
     * @return id / title / updated_at / is_read を含む Map のリスト（直近 3 件・スレッド無しは空配列）
     */
    public List<Map<String, Object>> buildThreadListForScope(String scopeType, Long scopeId, Long userId) {
        com.mannschaft.app.bulletin.ScopeType type = isOrganization(scopeType)
                ? com.mannschaft.app.bulletin.ScopeType.ORGANIZATION
                : com.mannschaft.app.bulletin.ScopeType.TEAM;
        // CMP-261126-2258: 親アンケートが下書きの間、非著者の一覧から専用スレッドを除く（DB 側で除外。番人 D-5 のため
        // bulletin ドメインの照会 Service 経由）
        return mapRecentThreads(
                bulletinUnreadQueryService.findVisibleRecentThreads(type, scopeId, userId, RECENT_LIMIT), userId);
    }

    /**
     * 掲示板スレッド要約の列を直近 3 件の表示用 Map リストへ変換する。
     * 入力はクエリ順（isPinned 降順 → updated_at 降順）を前提とし、その順のまま先頭 3 件を採る。
     */
    private List<Map<String, Object>> mapRecentThreads(List<BulletinUnreadQueryService.ThreadSummary> threads,
                                                       Long userId) {
        // CMP-261103-1225: スレッドごとの既読判定（N+1）を、先頭 RECENT_LIMIT 件分の既読 ID 一括取得 1 クエリへまとめる
        List<Long> recentIds = new ArrayList<>(RECENT_LIMIT);
        for (BulletinUnreadQueryService.ThreadSummary thread : threads) {
            if (recentIds.size() >= RECENT_LIMIT) {
                break;
            }
            recentIds.add(thread.id());
        }
        Set<Long> readIds = bulletinUnreadQueryService.findReadThreadIds(recentIds, userId);

        List<Map<String, Object>> result = new ArrayList<>();
        for (BulletinUnreadQueryService.ThreadSummary thread : threads) {
            if (result.size() >= RECENT_LIMIT) {
                break;
            }
            Long threadId = thread.id();
            Map<String, Object> map = new HashMap<>();
            map.put("id", threadId);
            map.put("title", thread.title());
            map.put("updated_at", thread.updatedAt() == null ? null
                        : java.time.LocalDateTime.ofInstant(thread.updatedAt(),
                                com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE));
            map.put("is_read", readIds.contains(threadId));
            result.add(map);
        }
        return result;
    }

    // ─────────────────────────────────────────────
    // ヘルパー
    // ─────────────────────────────────────────────

    private List<ChatChannelEntity> scopeChannels(boolean org, Long scopeId) {
        return org
                ? chatChannelRepository.findByOrganizationIdAndIsArchivedFalseOrderByLastMessageAtDesc(scopeId)
                : chatChannelRepository.findByTeamIdAndIsArchivedFalseOrderByLastMessageAtDesc(scopeId);
    }

    /**
     * 閲覧者が参加し、かつ閲覧できるチャンネルの未読数（CMP-261230-0000。メンバー行で判定しない種別は
     * 行があっても閲覧できなければ含めない）。
     */
    private Map<Long, Integer> findViewableUnreadByChannel(Long userId, List<Long> channelIds) {
        Map<Long, Integer> unread = new HashMap<>(
                chatMemberBatchQueryService.findUnreadCountByChannelForMember(userId, channelIds));
        chatMemberBatchQueryService.findUnviewableNonGatedChannelIds(userId, unread.keySet().stream().toList())
                .forEach(unread::remove);
        return unread;
    }

    private List<ScheduleEntity> scopeEvents(boolean org, Long scopeId, LocalDateTime from, LocalDateTime to) {
        return org
                ? scheduleRepository.findByOrganizationIdAndStartAtBetweenOrderByStartAtAsc(scopeId, from, to)
                : scheduleRepository.findByTeamIdAndStartAtBetweenOrderByStartAtAsc(scopeId, from, to);
    }

    private static boolean isOrganization(String scopeType) {
        return "ORGANIZATION".equalsIgnoreCase(scopeType);
    }

    private Map<String, Object> toScheduleMap(ScheduleEntity entity) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", entity.getId());
        map.put("title", entity.getTitle());
        map.put("start_at", entity.getStartAt());
        map.put("end_at", entity.getEndAt());
        map.put("location", entity.getLocation());
        map.put("all_day", entity.getAllDay());
        return map;
    }

    private Map<String, Object> toTimelinePostMap(TimelinePostEntity entity) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", entity.getId());
        map.put("content", entity.getContent());
        map.put("created_at", entity.getCreatedAt());
        return map;
    }

    /**
     * チャットハブから、参加行はあるが閲覧できないイベント・村ロビー・大会チャットを除き、その未読を件数からも引く
     * （CMP-261230-0000）。これらの種別は DM ではないため、対象はチャンネル欄だけである。
     *
     * @param userId 閲覧者
     * @param hub    ハブの取得結果
     * @return 除いた後のハブ
     */
    public ChatHubResponse hideUnviewableChatChannels(Long userId, ChatHubResponse hub) {
        Set<Long> unviewable = chatMemberBatchQueryService.findUnviewableNonGatedChannelIds(userId,
                hub.teamChannels().stream().map(TeamChannelItemDto::channelId).toList());
        if (unviewable.isEmpty()) {
            return hub;
        }
        List<TeamChannelItemDto> visible = new ArrayList<>();
        int hiddenUnread = 0;
        for (TeamChannelItemDto channel : hub.teamChannels()) {
            if (unviewable.contains(channel.channelId())) {
                hiddenUnread += channel.unreadCount();
            } else {
                visible.add(channel);
            }
        }
        ChatHubSummaryDto summary = hub.summary();
        return new ChatHubResponse(visible, hub.directMessages(), hub.contacts(), new ChatHubSummaryDto(
                summary.totalUnread() - hiddenUnread, summary.totalDmCount(), summary.totalContactCount()));
    }

    /**
     * 閲覧者が参加しているチャンネルの未読数の合計（個人ダッシュボードの件数バッジ。CMP-261124-0159・AC-0159-23）。
     * 親チーム上限を越えるチーム系チャンネルの未読は含めない（chat ドメインの照会 Service で一括判定）。
     *
     * @param userId 閲覧者
     * @return 未読数の合計
     */
    public long sumUnreadChatCount(Long userId) {
        return chatMemberBatchQueryService.sumUnreadCountExcludingBeyondTeamContentCap(userId);
    }
}
