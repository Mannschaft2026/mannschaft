package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.admin.entity.PlatformAnnouncementEntity;
import com.mannschaft.app.admin.repository.PlatformAnnouncementRepository;
import com.mannschaft.app.bulletin.repository.BulletinReadStatusRepository;
import com.mannschaft.app.bulletin.service.BulletinUnreadQueryService;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.config.AsyncConfig;
import com.mannschaft.app.dashboard.dto.ChatHubResponse;
import com.mannschaft.app.dashboard.MinRole;
import com.mannschaft.app.dashboard.ScopeType;
import com.mannschaft.app.dashboard.SwipeWidgetKey;
import com.mannschaft.app.dashboard.ViewerRole;
import com.mannschaft.app.dashboard.WidgetKey;
import com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse;
import com.mannschaft.app.dashboard.dto.ActivityFeedResponse;
import com.mannschaft.app.dashboard.dto.GreetingResponse;
import com.mannschaft.app.dashboard.dto.OrgDashboardResponse;
import com.mannschaft.app.dashboard.dto.PersonalDashboardResponse;
import com.mannschaft.app.dashboard.dto.ScopeCoverageResponse;
import com.mannschaft.app.dashboard.dto.TeamDashboardResponse;
import com.mannschaft.app.dashboard.dto.WidgetSettingResponse;
import com.mannschaft.app.dashboard.dto.WidgetVisibilityRowDto;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import com.mannschaft.app.social.announcement.AnnouncementFeedEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedQueryRepository;
import com.mannschaft.app.social.announcement.audience.AnnouncementAudienceMatcher;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.social.announcement.AnnouncementSourceReadability;
import com.mannschaft.app.social.announcement.AnnouncementSourceReadability.SourceState;
import com.mannschaft.app.social.announcement.AnnouncementVisibility;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;

/**
 * ダッシュボードデータ集約サービス。
 * 個人・チーム・組織ダッシュボードの一括取得を担当する。
 * 各ウィジェットのデータは将来的にCompletableFuture（Virtual Threads）で並行取得するが、
 * 現時点では各リポジトリから実データを取得する。他機能のServiceが実装され次第、段階的に連携する。
 *
 * <p><b>トランザクションを持たない</b>（クラス・メソッドとも {@code @Transactional} を付けない）。
 * 本クラスは多数のドメイン（通知・予定・TODO・タイムライン・掲示板・チャット・告知・課金・チーム・組織）を
 * 読み集めるだけの集約であり、1 本の読み取り tx にそれらを束ねる理由が無い（原則 #5: tx はドメイン内に閉じる）。
 * 各読み取りは呼び出し先（各ドメインの Service / Spring Data Repository）が自分の tx で行う。
 * open-in-view=false のため、ここで受け取る Entity は呼び出しから戻った時点で切り離されている。
 * 受け取る Entity（Notification / Schedule / Todo / PlatformAnnouncement / TimelinePost / BulletinThread /
 * ChatChannelMember / AnnouncementFeed）はいずれも関連（{@code @ManyToOne} 等）を持たず、
 * 本クラスは列の値しか読まないため遅延ロードは起きない。関連を持つ Entity をここで受け取る場合は、
 * 呼び出し先で DTO / ID に変換してから返すこと。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DashboardService {

    /**
     * 並列集計の実行先。F10.9 サポート閲覧（戦役Z-B）: 共有 ForkJoin プール（引数なしの supplyAsync）には代理閲覧の
     * 文脈と MDC が伝播しないため、文脈を伝播する {@code dashboard-aggregation-pool}（AsyncConfig）を使う。
     * 手組み（{@code @InjectMocks} 等）で注入されないときも、文脈を伝播する共有プールを既定にする。
     */
    private Executor aggregationExecutor = AsyncConfig.contextPropagating(ForkJoinPool.commonPool());

    @Autowired
    void setAggregationExecutor(@Qualifier("dashboard-aggregation-pool") Executor aggregationExecutor) {
        this.aggregationExecutor = aggregationExecutor;
    }

    /**
     * ダッシュボードの告知の元コンテンツ（ブログ・掲示板）の資格の判定（CMP-261231-1620）。<b>セッター注入にしている理由</b>:
     * 本クラスのコンストラクタの引数並びは凍結ストア（D-1 / D-5）の照合キーに含まれており、引数を足すと既存の越境依存の行が
     * すべて新しい違反として再計上される（{@link #chatChannelMemberRepository} の注記と同じ事情）。凍結の行を増やさないため、
     * 並列集計の実行先と同じくセッターで注入する。手組み（{@code @InjectMocks}）の試験は {@link #setAnnouncementSourceReadability}
     * で渡すこと（渡さないと告知の経路で落ちる。黙って判定を飛ばさない）。
     */
    private com.mannschaft.app.social.announcement.AnnouncementSourceReadability announcementSourceReadability;

    @Autowired
    public void setAnnouncementSourceReadability(
            com.mannschaft.app.social.announcement.AnnouncementSourceReadability announcementSourceReadability) {
        this.announcementSourceReadability = announcementSourceReadability;
    }

    private final DashboardWidgetService widgetService;
    private final NameResolverService nameResolverService;
    private final AccessControlService accessControlService;
    private final ActivityFeedService activityFeedService;
    private final RoleResolver roleResolver;
    private final WidgetVisibilityResolver widgetVisibilityResolver;
    private final NotificationRepository notificationRepository;
    private final ScheduleRepository scheduleRepository;
    private final TodoRepository todoRepository;
    private final TimelinePostRepository timelinePostRepository;
    private final BulletinUnreadQueryService bulletinUnreadQueryService;
    private final BulletinReadStatusRepository bulletinReadStatusRepository;
    /**
     * 未使用（CMP-261124-0159 でチャットの未読件数を chat ドメインの照会 Service 経由の集計へ移した）。ただしコンストラクタの
     * 引数並びが凍結ストア（D-3 / D-5）の照合キーに含まれており、ここで外すと既存の越境依存が新規違反として再計上されるため
     * 残している（{@code ChatChannelService#accessControlService} と同じ扱い）。凍結ストアの棚卸しで外すこと。
     */
    @SuppressWarnings("unused")
    private final ChatChannelMemberRepository chatChannelMemberRepository;
    private final PlatformAnnouncementRepository platformAnnouncementRepository;
    private final UserRoleRepository userRoleRepository;
    private final MembershipScopeQueryService membershipScopeQueryService;
    private final AnnouncementFeedQueryRepository announcementFeedQueryRepository;
    private final AnnouncementAudienceMatcher announcementAudienceMatcher;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final PaymentGateService paymentGateService;
    private final com.mannschaft.app.social.announcement.AnnouncementReadService announcementReadService;

    // F22.1 第二波: 厳選ウィジェットサマリ + 統合「要対応」集計 + SWIPE 可視性
    private final ScopeWidgetSummaryService scopeWidgetSummaryService;
    private final ScopeActionRequiredFacade scopeActionRequiredFacade;
    private final SwipeWidgetVisibilityResolver swipeWidgetVisibilityResolver;

    /** スコープ横断取得の上限スコープ数 */
    private static final int MAX_DISPLAY_SCOPES = 20;
    /** ダッシュボード表示用の最新件数 */
    private static final int DASHBOARD_ITEM_LIMIT = 5;
    /** 掲示板の直近スレッド一覧の表示件数（dashboard-scope-panel-content 第二陣） */
    private static final int DASHBOARD_ITEM_LIMIT_THREADS = 3;

    /**
     * 個人ダッシュボードを一括取得する。
     *
     * @param userId   ユーザーID
     * @param priority 取得優先度（CRITICAL: 第1段階のみ / ALL: 全ウィジェット）
     */
    public PersonalDashboardResponse getPersonalDashboard(Long userId, String priority) {
        List<WidgetSettingResponse> widgetSettings = widgetService.getWidgetSettings(userId, ScopeType.PERSONAL, 0L, false);

        GreetingResponse greeting = buildGreeting(userId);
        ScopeCoverageResponse scopeCoverage = buildScopeCoverage(userId);

        PersonalDashboardResponse.PersonalDashboardResponseBuilder builder = PersonalDashboardResponse.builder()
                .greeting(greeting)
                .widgetSettings(widgetSettings)
                .scopeCoverage(scopeCoverage);

        boolean criticalOnly = "CRITICAL".equalsIgnoreCase(priority);

        // 第1段階ウィジェット（常に取得）

        // notifications 連携: 未読数 + 最新5件
        long unreadCount = notificationRepository.countByUserIdAndIsReadFalse(userId);
        long totalCount = notificationRepository.countByUserId(userId);
        Page<NotificationEntity> notificationPage = notificationRepository
                .findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, DASHBOARD_ITEM_LIMIT));
        List<Map<String, Object>> notificationItems = notificationPage.getContent().stream()
                .map(this::toNotificationMap)
                .toList();
        builder.notices(Map.of("items", notificationItems, "unread_count", unreadCount, "total_count", totalCount));

        // schedules 連携: 今日〜7日後のスケジュール
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime weekLater = now.plusDays(7);
        List<ScheduleEntity> personalSchedules = scheduleRepository
                .findByUserIdAndStartAtBetweenOrderByStartAtAsc(userId, now, weekLater);
        // 所属チームのスケジュールも取得（N+1 解消: チーム ID を IN 句で一括取得）
        // CMP-027: user_roles ∪ memberships の在籍チーム ID（素メンバー/応援者を取りこぼさない）
        List<Long> teamIds = membershipScopeQueryService.findActiveTeamIds(userId);
        List<ScheduleEntity> teamSchedules = teamIds.isEmpty()
                ? List.of()
                : scheduleRepository.findByTeamIdInAndStartAtBetween(teamIds, now, weekLater);
        // F00 認可基盤連携（CMP-017b 第五隊）: チーム予定は所属チームIDだけで取得しており
        // min_view_role 等の可視性判定を通していなかった（title/location が丸見え）。
        // filterAccessible で可視なものだけに絞る。個人予定は本人所有のため常に可視。
        Set<Long> visibleTeamScheduleIds = teamSchedules.isEmpty()
                ? Set.of()
                : contentVisibilityChecker.filterAccessible(
                        ReferenceType.SCHEDULE,
                        teamSchedules.stream().map(ScheduleEntity::getId).toList(),
                        userId);
        List<Map<String, Object>> upcomingItems = new java.util.ArrayList<>();
        personalSchedules.stream().map(this::toScheduleMap).forEach(upcomingItems::add);
        teamSchedules.stream()
                .filter(s -> visibleTeamScheduleIds.contains(s.getId()))
                .map(this::toScheduleMap).forEach(upcomingItems::add);
        upcomingItems.sort((a, b) -> ((LocalDateTime) a.get("start_at")).compareTo((LocalDateTime) b.get("start_at")));
        if (upcomingItems.size() > 10) {
            upcomingItems = upcomingItems.subList(0, 10);
        }
        builder.upcomingEvents(upcomingItems);

        // todos 連携: 自分に割り当てられた未完了TODO
        List<TodoEntity> myTodos = todoRepository.findMyTodos(userId);
        List<TodoEntity> incompleteTodos = myTodos.stream()
                .filter(t -> t.getStatus() == TodoStatus.OPEN || t.getStatus() == TodoStatus.IN_PROGRESS)
                .toList();
        long overdueCount = incompleteTodos.stream()
                .filter(t -> t.getDueDate() != null && t.getDueDate().isBefore(LocalDate.now(TimezoneContextHolder.get())))
                .count();
        builder.personalTodo(personalTodoSummary(userId, incompleteTodos, overdueCount));

        // platform_announcements 連携: 有効な告知を取得
        List<PlatformAnnouncementEntity> announcements = platformAnnouncementRepository
                .findActiveAnnouncements(LocalDateTime.now());
        List<Map<String, Object>> announcementItems = announcements.stream()
                .limit(DASHBOARD_ITEM_LIMIT)
                .map(this::toAnnouncementMap)
                .toList();
        builder.platformAnnouncements(announcementItems);

        if (!criticalOnly) {
            // 第2段階ウィジェット。
            //
            // 各ウィジェットは独立した読み取りで、相互に依存しないため CompletableFuture で
            // 並列取得する（チームダッシュボードの SWIPE サマリと同じ作法）。open-in-view=false の
            // ため、各 future 内では遅延ロードに依存せず、エンティティを Map / プリミティブへ
            // 即時変換して返すことで Hibernate セッション越境を避ける。
            final List<Long> finalTeamIds = teamIds;
            // F03.18: アクティビティフィードは所属組織スコープの行も対象とする。
            // 従来はチームIDしか渡しておらず ORGANIZATION スコープの活動が原理的に0件だった。
            final List<Long> finalOrgIds = membershipScopeQueryService.findActiveOrganizationIds(userId);
            // TimezoneContextHolder は inheritable=false の ThreadLocal のため、リクエストスレッドで
            // 取得した ZoneId を future へ明示的に引き渡す（async ワーカーでは UTC に化けるのを防ぐ。
            // チームダッシュボードの buildCalendarSummary と同じ作法）。
            final java.time.ZoneId userZone = TimezoneContextHolder.get();

            CompletableFuture<List<Map<String, Object>>> myPostsFuture =
                    CompletableFuture.supplyAsync(() -> loadMyPosts(userId), aggregationExecutor);
            CompletableFuture<Map<String, Object>> unreadThreadsFuture =
                    CompletableFuture.supplyAsync(() -> loadUnreadThreads(userId, finalTeamIds), aggregationExecutor);
            CompletableFuture<List<Map<String, Object>>> recentActivityFuture =
                    CompletableFuture.supplyAsync(() -> loadRecentActivity(userId, finalTeamIds, finalOrgIds), aggregationExecutor);
            CompletableFuture<Map<String, Object>> personalCalendarFuture =
                    CompletableFuture.supplyAsync(() -> loadPersonalCalendarCounts(userId, finalTeamIds, userZone), aggregationExecutor);

            // すべて join（例外は CompletionException として伝播させ握り潰さない: 障害対応の原則）。
            builder.myPosts(myPostsFuture.join());
            builder.unreadThreads(unreadThreadsFuture.join());
            builder.recentActivity(recentActivityFuture.join());
            builder.personalCalendar(personalCalendarFuture.join());

            // パフォーマンス管理・プロジェクト進捗・チャットハブはウィジェット設定のモジュール有効判定で制御
            // データ取得は各モジュール実装完了後に連携予定
            builder.performanceSummary(null);
            builder.personalProjectProgress(null);
            builder.chatHub(null);
        }

        return builder.build();
    }

    /**
     * 第2段階: 自分の最新投稿（直近 {@value #DASHBOARD_ITEM_LIMIT} 件）を Map リストで取得する。
     */
    private List<Map<String, Object>> loadMyPosts(Long userId) {
        // CMP-261124-0159（AC-0159-23）: 閲覧できなくなったチーム（非公開チームから外された・正式メンバー以上でない）への
        // 自分の投稿は、件数の制限より前に除く（timeline ドメインの照会 Service。除外分で表示枠を欠けさせない）。
        return scopeActionRequiredFacade.findOwnRecentPostsWithinTeamContentCap(userId, DASHBOARD_ITEM_LIMIT).stream()
                .map(post -> {
                    // 一括取得の自分の投稿は従来どおり id / content / created_at だけを返す
                    Map<String, Object> map = new HashMap<>();
                    map.put("id", post.get("id"));
                    map.put("content", post.get("content"));
                    map.put("created_at", post.get("created_at"));
                    return map;
                })
                .toList();
    }

    /**
     * 第2段階: 掲示板・チャットの未読サマリを取得する（掲示板未読は N+1 を撲滅した 2 クエリ集計）。
     *
     * <p>掲示板: 所属チームのスレッド ID を 1 クエリで一括取得し（{@code findIdsByScopeTypeAndScopeIdIn}）、
     * そのうち既読のスレッド ID を 1 クエリで取得（{@code findReadThreadIds}）。未読数 =
     * 「対象スレッド ID 集合 − 既読スレッド ID 集合」の要素数。所属チームが無い場合は既読クエリを
     * 発行しない（{@code IN ()} 非発行）。</p>
     */
    private Map<String, Object> loadUnreadThreads(Long userId, List<Long> teamIds) {
        long totalUnreadBulletin = 0;
        if (!teamIds.isEmpty()) {
            // CMP-261126-2258: 親アンケートが下書きの間、非著者の未読集計から専用スレッドを除く
            // （bulletin の Repository と下書きの判定は bulletin ドメインの照会 Service が扱う。番人 D-5）
            List<Long> threadIds = bulletinUnreadQueryService.findVisibleThreadIds(
                    com.mannschaft.app.bulletin.ScopeType.TEAM, teamIds, userId);
            if (!threadIds.isEmpty()) {
                Set<Long> readThreadIds = new java.util.HashSet<>(
                        bulletinReadStatusRepository.findReadThreadIds(threadIds, userId));
                // distinct なスレッド ID のうち未読のものを数える（重複スレッド ID は集合化で吸収）。
                totalUnreadBulletin = threadIds.stream()
                        .distinct()
                        .filter(id -> !readThreadIds.contains(id))
                        .count();
            }
        }
        // チャット: ユーザーが参加しているチャンネルの未読数合計。
        // CMP-261124-0159（AC-0159-23）: 親チーム上限を越えるチーム系チャンネルの未読は件数バッジに含めない
        //（chat ドメインの照会 Service で一括判定。チャンネル数・チーム数に比例しない）。
        long totalUnreadChat = countUnreadChatExcludingBeyondTeamContentCap(userId);
        return Map.of(
                "bulletin_threads", List.of(),
                "chat_channels", List.of(),
                "total_unread_bulletin", totalUnreadBulletin,
                "total_unread_chat", totalUnreadChat
        );
    }

    /**
     * 参加チャンネルの未読数の合計（件数バッジ）。親チーム上限を越えるチーム系チャンネルの未読は含めない
     * （CMP-261124-0159・AC-0159-23。個人ダッシュボードの一括取得と {@code GET /dashboard/unread-threads} が共有する）。
     *
     * @param userId 閲覧者
     * @return 未読数の合計
     */
    public long countUnreadChatExcludingBeyondTeamContentCap(Long userId) {
        return scopeWidgetSummaryService.sumUnreadChatCount(userId);
    }

    /**
     * チャットハブから、参加行はあるが閲覧できないチャンネルを除く（CMP-261230-0000）。
     * 本クラスはトランザクションを持たないので、他ドメインを読む判定をここで行える（番人 D-3T）。
     *
     * @param userId 閲覧者
     * @param hub    ハブの取得結果
     * @return 除いた後のハブ
     */
    public ChatHubResponse hideUnviewableChatChannels(Long userId, ChatHubResponse hub) {
        return scopeWidgetSummaryService.hideUnviewableChatChannels(userId, hub);
    }

    /**
     * 第2段階: アクティビティフィードを Map リストで取得する（ActivityFeedService に委譲）。
     */
    private List<Map<String, Object>> loadRecentActivity(Long userId, List<Long> teamIds, List<Long> orgIds) {
        // F03.18: 可視性フィルタは ActivityFeedService 側に一元化されており、
        // ダッシュボード初期表示のこの経路にも自動的に適用される
        // （ウィジェット単体の GET /dashboard/activity と同一のフィルタを通る）。
        List<ActivityFeedResponse> recentActivity = activityFeedService
                .getActivityFeed(userId, null, DASHBOARD_ITEM_LIMIT, teamIds, orgIds)
                .getItems();
        return recentActivity.stream()
                .map(a -> {
                    Map<String, Object> map = new HashMap<>();
                    map.put("id", a.getId());
                    map.put("type", a.getType());
                    map.put("actor", a.getActor());
                    map.put("scope_name", a.getScopeName());
                    map.put("created_at", a.getCreatedAt());
                    return map;
                })
                .toList();
    }

    /**
     * 第2段階: 個人 + チーム公開イベントの today/week/month 件数を集計する。
     *
     * <p>従来は期間（today/week/month）ごとに個人・チームのスケジュールを取得しており、
     * 同一テーブルへ計 6 クエリを発行していた。本メソッドは最大範囲（当日 0:00〜1か月後）を
     * <b>個人 1 クエリ + チーム 1 バッチクエリ</b>で取得し、アプリ層で today/week/month を集計する。
     * すべての期間が当日 0:00 起点で、境界は元の {@code BETWEEN}（両端含む）と同値になるよう
     * {@code <=} で判定する。所属チームが無い場合はチーム取得を発行しない（{@code IN ()} 非発行）。</p>
     */
    private Map<String, Object> loadPersonalCalendarCounts(Long userId, List<Long> teamIds, java.time.ZoneId userZone) {
        LocalDate today = LocalDate.now(userZone);
        LocalDateTime todayStart = today.atStartOfDay();
        LocalDateTime todayEnd = today.atTime(LocalTime.MAX);
        LocalDateTime weekEnd = todayStart.plusDays(7);
        LocalDateTime monthEnd = todayStart.plusMonths(1);

        // 最大範囲（todayStart〜monthEnd）を 1 回だけ取得（個人 1 クエリ + チーム 1 バッチクエリ）。
        List<ScheduleEntity> schedules = new ArrayList<>(
                scheduleRepository.findByUserIdAndStartAtBetweenOrderByStartAtAsc(userId, todayStart, monthEnd));
        if (!teamIds.isEmpty()) {
            List<ScheduleEntity> teamSchedules =
                    scheduleRepository.findByTeamIdInAndStartAtBetween(teamIds, todayStart, monthEnd);
            // F00 認可基盤連携（CMP-017b 第五隊）: 件数集計であっても正規の可視性判定を通す
            // （件数専用の軽い判定を新設するのは二重実装＝今回の事故の再生産のため禁止）。
            Set<Long> visibleTeamScheduleIds = contentVisibilityChecker.filterAccessible(
                    ReferenceType.SCHEDULE,
                    teamSchedules.stream().map(ScheduleEntity::getId).toList(),
                    userId);
            teamSchedules.stream()
                    .filter(s -> visibleTeamScheduleIds.contains(s.getId()))
                    .forEach(schedules::add);
        }

        long eventsToday = 0;
        long eventsThisWeek = 0;
        long eventsThisMonth = 0;
        for (ScheduleEntity s : schedules) {
            LocalDateTime startAt = s.getStartAt();
            if (startAt == null) {
                continue;
            }
            // monthEnd までを取得済みなので全件が month に含まれる（境界含む）。
            eventsThisMonth++;
            if (!startAt.isAfter(weekEnd)) {
                eventsThisWeek++;
            }
            if (!startAt.isAfter(todayEnd)) {
                eventsToday++;
            }
        }
        return Map.of(
                "events_today", eventsToday,
                "events_this_week", eventsThisWeek,
                "events_this_month", eventsThisMonth
        );
    }

    /**
     * 個人TODOウィジェット用データを取得する。
     * 自分がアサインされた未完了TODOの一覧と期限切れ件数を返す。
     *
     * @param userId ユーザーID
     * @return items / overdue_count / total_incomplete を含む Map
     */
    public Map<String, Object> getPersonalTodos(Long userId) {
        List<TodoEntity> myTodos = todoRepository.findMyTodos(userId);
        List<TodoEntity> incompleteTodos = myTodos.stream()
                .filter(t -> t.getStatus() == TodoStatus.OPEN || t.getStatus() == TodoStatus.IN_PROGRESS)
                .toList();
        long overdueCount = incompleteTodos.stream()
                .filter(t -> t.getDueDate() != null && t.getDueDate().isBefore(LocalDate.now(TimezoneContextHolder.get())))
                .count();
        return personalTodoSummary(userId, incompleteTodos, overdueCount);
    }

    /**
     * 未完了 TODO の表示用サマリ（items / overdue_count / total_incomplete）。
     *
     * <p>CMP-261124-0159（AC-0159-23）・CMP-261230-1248: 担当の行は脱退しても残るため、いま見られない TODO を
     * 表示・件数に含めない。表示候補として取得した行の ID をそのまま todo ドメインの照会 Service に渡し、同じ行のスコープごとに
     * 1 回だけ判定する（件数に比例しない。状態で引き直さないため、取得の後に完了へ変わった TODO も除外から漏れない）。
     * 一覧・期限超過・未完了件数は、除外後の同じ集合から計算する。</p>
     *
     * @param overdueCount 表示候補全体の期限超過件数（除くものが無いときはそのまま使う）
     */
    private Map<String, Object> personalTodoSummary(Long userId, List<?> incompleteTodos, long overdueCount) {
        @SuppressWarnings("unchecked")
        List<TodoEntity> todos = (List<TodoEntity>) incompleteTodos;
        List<Map<String, Object>> candidates = todos.stream().map(this::toTodoMap).toList();
        List<Long> candidateIds = candidates.stream()
                .map(todo -> (Long) todo.get("id"))
                .filter(java.util.Objects::nonNull)
                .toList();
        Set<Long> excluded = candidateIds.isEmpty()
                ? Set.of()
                : java.util.Objects.requireNonNullElse(
                        scopeActionRequiredFacade.findHiddenTodoIds(userId, candidateIds), Set.of());
        if (excluded.isEmpty()) {
            return Map.of("items", candidates.stream().limit(DASHBOARD_ITEM_LIMIT).toList(),
                    "overdue_count", overdueCount,
                    "total_incomplete", (long) candidates.size());
        }
        List<Map<String, Object>> visible = candidates.stream()
                .filter(todo -> !excluded.contains((Long) todo.get("id")))
                .toList();
        LocalDate today = LocalDate.now(TimezoneContextHolder.get());
        long visibleOverdue = visible.stream()
                .filter(todo -> todo.get("due_date") instanceof LocalDate dueDate && dueDate.isBefore(today))
                .count();
        return Map.of("items", visible.stream().limit(DASHBOARD_ITEM_LIMIT).toList(),
                "overdue_count", visibleOverdue,
                "total_incomplete", (long) visible.size());
    }

    /**
     * チームダッシュボードを一括取得する。
     *
     * @param userId     ユーザーID
     * @param teamId     チームID
     * @param statsPeriod 統計期間（TODAY / WEEK / MONTH）
     */
    public TeamDashboardResponse getTeamDashboard(Long userId, Long teamId, String statsPeriod) {
        // CMP-261124-0159（AC-0159-23）: チームダッシュボードはチームの中身。非公開チームでは正式メンバー以上だけが読める
        //（共通の門。拒否は checkMembership の部外者拒否と同一の 403 COMMON_002）。
        scopeActionRequiredFacade.checkScopeContentAccess(userId, teamId, "TEAM");
        boolean isAdmin = accessControlService.isAdminOrAbove(userId, teamId, "TEAM");

        // F02.2.1: 閲覧者ロール解決と可視性マップ取得（管理者バイパスにも対応）
        ViewerRole viewerRole = roleResolver.resolveViewerRole(userId, "TEAM", teamId);
        Map<WidgetKey, MinRole> visibilityMap = widgetVisibilityResolver.resolve("TEAM", teamId);

        List<WidgetSettingResponse> widgetSettings = widgetService.getWidgetSettings(userId, ScopeType.TEAM, teamId, isAdmin);

        LocalDateTime now = LocalDateTime.now();
        LocalDateTime periodStart = resolvePeriodStart(now, statsPeriod);

        // チームお知らせ: チームスコープの通知最新5件
        // (通知はユーザー単位のためチーム共有お知らせはスケジュール等で代替)
        // ここではチームのスケジュールを今後7日間取得
        List<ScheduleEntity> teamUpcoming = scheduleRepository
                .findByTeamIdAndStartAtBetweenOrderByStartAtAsc(teamId, now, now.plusDays(7));
        // F00 認可基盤連携（CMP-017b 第五隊）: チーム所属だけで取得しており min_view_role
        // 等の可視性判定を通していなかった（title/location が丸見え）。
        Set<Long> visibleTeamUpcomingIds = teamUpcoming.isEmpty()
                ? Set.of()
                : contentVisibilityChecker.filterAccessible(
                        ReferenceType.SCHEDULE,
                        teamUpcoming.stream().map(ScheduleEntity::getId).toList(),
                        userId);
        List<Map<String, Object>> teamUpcomingItems = teamUpcoming.stream()
                .filter(s -> visibleTeamUpcomingIds.contains(s.getId()))
                .limit(10)
                .map(this::toScheduleMap)
                .toList();

        // チームTODO: チームスコープの未完了TODO
        Page<TodoEntity> teamTodos = todoRepository.findByScopeTypeAndScopeIdAndDeletedAtIsNull(
                com.mannschaft.app.todo.TodoScopeType.TEAM, teamId, PageRequest.of(0, 100));
        List<TodoEntity> incompleteTeamTodos = teamTodos.getContent().stream()
                .filter(t -> t.getStatus() == TodoStatus.OPEN || t.getStatus() == TodoStatus.IN_PROGRESS)
                .toList();
        long teamOverdue = incompleteTeamTodos.stream()
                .filter(t -> t.getDueDate() != null && t.getDueDate().isBefore(LocalDate.now(TimezoneContextHolder.get())))
                .count();
        List<Map<String, Object>> teamTodoItems = incompleteTeamTodos.stream()
                .limit(DASHBOARD_ITEM_LIMIT)
                .map(this::toTodoMap)
                .toList();

        // チームアクティビティ統計
        List<TimelinePostEntity> teamPosts = timelinePostRepository
                .findFeedByScopeType(PostScopeType.TEAM, teamId, PageRequest.of(0, 100));
        long postsThisWeek = teamPosts.stream()
                .filter(p -> p.getCreatedAt() != null && p.getCreatedAt().isAfter(periodStart))
                .count();
        List<ScheduleEntity> teamPeriodSchedules = scheduleRepository
                .findByTeamIdAndStartAtBetweenOrderByStartAtAsc(teamId, periodStart, now);
        Set<Long> visibleTeamPeriodIds = teamPeriodSchedules.isEmpty()
                ? Set.of()
                : contentVisibilityChecker.filterAccessible(
                        ReferenceType.SCHEDULE,
                        teamPeriodSchedules.stream().map(ScheduleEntity::getId).toList(),
                        userId);
        long eventsThisWeek = teamPeriodSchedules.stream()
                .filter(s -> visibleTeamPeriodIds.contains(s.getId()))
                .count();
        long totalMembers = userRoleRepository.countByTeamId(teamId);

        // チーム最新投稿
        List<TimelinePostEntity> latestPosts = timelinePostRepository
                .findFeedByScopeType(PostScopeType.TEAM, teamId, PageRequest.of(0, DASHBOARD_ITEM_LIMIT));

        // チーム未読スレッド
        // CMP-261126-2258: 親アンケートが下書きの間、非著者の一覧・集計から専用スレッドを除く（番人 D-5 のため
        // bulletin ドメインの照会 Service 経由）
        List<BulletinUnreadQueryService.ThreadSummary> teamThreads = bulletinUnreadQueryService
                .findVisibleRecentThreads(com.mannschaft.app.bulletin.ScopeType.TEAM, teamId, userId, 100);
        Set<Long> readThreadIds = bulletinUnreadQueryService.findReadThreadIds(
                teamThreads.stream().map(BulletinUnreadQueryService.ThreadSummary::id).toList(), userId);
        long unreadBulletinCount = 0;
        // dashboard-scope-panel-content 第二陣: 直近スレッド一覧（クエリ順の先頭3件）を件数集計と
        // 同一ループで構築する（既読状態は表示上限前の全スレッドについて一括取得）。
        List<Map<String, Object>> teamBulletinThreads = new ArrayList<>();
        for (BulletinUnreadQueryService.ThreadSummary thread : teamThreads) {
            boolean read = readThreadIds.contains(thread.id());
            if (!read) {
                unreadBulletinCount++;
            }
            if (teamBulletinThreads.size() < DASHBOARD_ITEM_LIMIT_THREADS) {
                Map<String, Object> threadMap = new HashMap<>();
                threadMap.put("id", thread.id());
                threadMap.put("title", thread.title());
                threadMap.put("updated_at", thread.updatedAt() == null ? null
                        : java.time.LocalDateTime.ofInstant(thread.updatedAt(),
                                com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE));
                threadMap.put("is_read", read);
                teamBulletinThreads.add(threadMap);
            }
        }

        // チャットチャンネル未読（閲覧者の参加チャンネル全体の件数バッジ）。CMP-261124-0159（AC-0159-23）: 親チーム上限を越える
        // チーム系チャンネル（他の非公開チームのものを含む）の未読は含めない（個人ダッシュボードと同じ集計）。
        long unreadChatCount = countUnreadChatExcludingBeyondTeamContentCap(userId);

        // platform_announcements
        List<PlatformAnnouncementEntity> announcements = platformAnnouncementRepository
                .findActiveAnnouncements(LocalDateTime.now());
        List<Map<String, Object>> announcementItems = announcements.stream()
                .limit(DASHBOARD_ITEM_LIMIT)
                .map(this::toAnnouncementMap)
                .toList();

        // F02.8: チームスコープの告知フィードを取得
        // 告知の可視性に使う役割はキャッシュ（60 秒）を使わない。降格・離脱の直後に会員限定の告知の title_cache・excerpt_cache・
        // source_id などが見え続けるのを防ぐ（ALIC-1 §2.6）。ウィジェットの表示可否（viewerRole）はキャッシュのまま。
        ViewerRole announcementRole = roleResolver.resolveViewerRoleForPreview(userId, "TEAM", teamId);
        Set<String> allowedVisibilities = resolveVisibilityParam(announcementRole);
        List<AnnouncementFeedEntity> teamAnnouncementFeeds = announcementFeedQueryRepository
                .findByScope(AnnouncementScopeType.TEAM, teamId, allowedVisibilities, null, 10);

        // F02.8: 親組織の告知フィードを取得（宛先の判定付き）
        // 対象はチームが ACTIVE で加盟している組織（組織ロールを持たないチームメンバーにも出す。F01.2.1 AC-E01）。
        // 閲覧者本人の在籍組織（CMP-027）でもチームが加盟していなければ宛先の判定で必ず落ちるため、起点にしない。
        // 宛先の判定（加盟・チーム指定・グループ・スナップショット）は AnnouncementAudienceMatcher が行い、
        // 組織あたり 20 件の上限は判定を通った後に掛かる（上位 20 件を取ってから判定すると、他グループ宛ての
        // 新しい告知の後ろにある自チーム宛ての告知を取りこぼすため）。
        List<AnnouncementFeedEntity> orgVisibleFeeds =
                announcementAudienceMatcher.findVisibleOrgFeeds(teamId, allowedVisibilities, 20);
        // 防御的な feedId 重複排除（インボックス（AnnouncementInboxAdapter の feedById.putIfAbsent）と同等に
        // feedId で先勝ち dedup する）。
        List<AnnouncementFeedEntity> orgAnnouncementFeeds = new ArrayList<>(orgVisibleFeeds.stream()
                .collect(java.util.stream.Collectors.toMap(
                        AnnouncementFeedEntity::getId,
                        feed -> feed,
                        (existing, duplicate) -> existing,
                        java.util.LinkedHashMap::new))
                .values());

        // 課金ゲートの ADMIN 素通しは、告知の所有スコープでの役割で決める。チーム告知はチームの役割、組織告知は組織での役割
        // （キャッシュなし）。チームの ADMIN でも組織告知の課金は素通ししない（M2）。
        Map<Long, ViewerRole> orgRolesOfFeeds = resolveOrgRolesFresh(userId, orgAnnouncementFeeds);

        // CMP-261231-1620: 元コンテンツ（ブログ・掲示板）の資格を本文プレビューと同じ判定で一括に求める。直属の役割は上で解いたもの
        // （チームはキャッシュなしのチームの役割、組織は resolveViewerRolesFresh の 1 回の結果）を渡し、重ねて照会しない。
        // 絞り込みは 5 件の上限の前に掛ける（DENIED で抜けた分は次の候補で埋まる）。
        Map<com.mannschaft.app.common.visibility.ScopeKey, ViewerRole> directRoles = new HashMap<>();
        directRoles.put(new com.mannschaft.app.common.visibility.ScopeKey("TEAM", teamId), announcementRole);
        orgRolesOfFeeds.forEach((orgId, role) ->
                directRoles.put(new com.mannschaft.app.common.visibility.ScopeKey("ORGANIZATION", orgId), role));
        List<AnnouncementFeedEntity> noticeCandidates = new ArrayList<>(teamAnnouncementFeeds);
        noticeCandidates.addAll(orgAnnouncementFeeds);
        Map<Long, SourceState> sourceStates = classifySources(noticeCandidates, userId, directRoles);

        // 結合して createdAt 降順で上位5件
        List<GatedAnnouncement> teamNoticeFeeds = java.util.stream.Stream.concat(
                        filterAnnouncementGated(teamAnnouncementFeeds, userId, feed -> announcementRole,
                                sourceStates).stream(),
                        filterAnnouncementGated(orgAnnouncementFeeds, userId,
                                feed -> orgRolesOfFeeds.getOrDefault(feed.getScopeId(), ViewerRole.PUBLIC),
                                sourceStates).stream())
                .sorted(java.util.Comparator.comparing(item -> item.feed().getCreatedAt(),
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .limit(DASHBOARD_ITEM_LIMIT)
                .toList();
        // チームのダッシュボードには組織のグループ構成（宛先の記録）を出さない（チーム告知一覧の API と同じ）
        List<Map<String, Object>> teamNoticeItems = toAnnouncementFeedMaps(teamNoticeFeeds, userId, false);

        // F02.2.1: 各ウィジェットを viewerRole.isAtLeast(min_role) で判定し、不可視は null にする
        // 管理者（DEPUTY_ADMIN/ADMIN/SYSTEM_ADMIN）は全ウィジェットをバイパスして閲覧可
        Map<String, Object> teamTodoData = Map.of("items", teamTodoItems, "overdue_count", teamOverdue,
                "total_incomplete", (long) incompleteTeamTodos.size());
        Map<String, Object> teamActivityData = Map.of(
                "posts_this_week", postsThisWeek,
                "events_this_week", eventsThisWeek,
                "active_members_this_week", 0,
                "total_members", totalMembers);
        Map<String, Object> teamUnreadData = Map.of(
                "bulletin_count", unreadBulletinCount,
                "chat_count", unreadChatCount,
                "bulletin_threads", teamBulletinThreads);
        Map<String, Object> teamAttendanceData = Map.of("attending", 0, "absent", 0, "pending", 0);

        // F22.1 第二波: 厳選ウィジェットサマリ（④ブログ/⑤チャット/⑥カレンダー/⑧要対応）を並行取得し、
        // SWIPE_* キーの可視性（min_role=MEMBER 既定 + DB 上書き）でフィルタする。
        Map<SwipeWidgetKey, MinRole> swipeVisibility =
                swipeWidgetVisibilityResolver.resolve("TEAM", teamId);
        final java.time.ZoneId userZone = TimezoneContextHolder.get();

        CompletableFuture<List<Map<String, Object>>> blogFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildLatestBlogPosts("TEAM", teamId), aggregationExecutor);
        CompletableFuture<Map<String, Object>> chatFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildChatSummary("TEAM", teamId, userId), aggregationExecutor);
        CompletableFuture<Map<String, Object>> calendarFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildCalendarSummary("TEAM", teamId, userZone, userId), aggregationExecutor);
        CompletableFuture<ActionRequiredSummaryResponse> actionFuture =
                CompletableFuture.supplyAsync(() -> scopeActionRequiredFacade.getActionRequired(userId, "TEAM", teamId), aggregationExecutor);

        List<Map<String, Object>> teamLatestBlogPosts = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_TEAM_BLOG, joinSwipe(blogFuture));
        Map<String, Object> teamChatSummary = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_TEAM_CHAT, joinSwipe(chatFuture));
        Map<String, Object> teamCalendarSummary = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_TEAM_CALENDAR, joinSwipe(calendarFuture));
        ActionRequiredSummaryResponse teamActionRequired = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_TEAM_ACTION_REQUIRED, joinSwipe(actionFuture));

        return TeamDashboardResponse.builder()
                .teamNotices(filterIfVisible(viewerRole, visibilityMap, WidgetKey.TEAM_NOTICES, teamNoticeItems))
                .teamUpcomingEvents(filterIfVisible(
                        viewerRole, visibilityMap, WidgetKey.TEAM_UPCOMING_EVENTS, teamUpcomingItems))
                .teamTodo(scopeActionRequiredFacade.canViewTodosIn(userId, "TEAM", teamId)
                        ? filterIfVisible(viewerRole, visibilityMap, WidgetKey.TEAM_TODO, teamTodoData) : null)
                .teamProjectProgress(filterIfVisible(
                        viewerRole, visibilityMap, WidgetKey.TEAM_PROJECT_PROGRESS, List.of()))
                .teamActivity(filterIfVisible(
                        viewerRole, visibilityMap, WidgetKey.TEAM_ACTIVITY, teamActivityData))
                .teamLatestPosts(filterIfVisible(
                        viewerRole, visibilityMap, WidgetKey.TEAM_LATEST_POSTS,
                        latestPosts.stream().map(this::toTimelinePostMap).toList()))
                .teamUnreadThreads(filterIfVisible(
                        viewerRole, visibilityMap, WidgetKey.TEAM_UNREAD_THREADS, teamUnreadData))
                .teamMemberAttendance(filterIfVisible(
                        viewerRole, visibilityMap, WidgetKey.TEAM_MEMBER_ATTENDANCE, teamAttendanceData))
                // ADMIN 限定ウィジェットは F02.2 既存ルール（isAdmin）でフィルタ。本機能の対象外
                .teamBilling(isAdmin ? Map.of() : null)
                .teamPageViews(null)
                .widgetSettings(widgetSettings)
                .platformAnnouncements(announcementItems)
                .viewerRole(viewerRole)
                .widgetVisibility(buildVisibilityList(viewerRole, visibilityMap))
                // F22.1 第二波 追加フィールド
                .teamLatestBlogPosts(teamLatestBlogPosts)
                .teamChatSummary(teamChatSummary)
                .teamCalendarSummary(teamCalendarSummary)
                .teamActionRequired(teamActionRequired)
                .build();
    }

    /**
     * 組織ダッシュボードを一括取得する。
     *
     * @param userId     ユーザーID
     * @param orgId      組織ID
     * @param statsPeriod 統計期間（TODAY / WEEK / MONTH）
     */
    public OrgDashboardResponse getOrgDashboard(Long userId, Long orgId, String statsPeriod) {
        // CMP-261124-0159: 組織スコープの門は checkMembership と同一の判定（挙動不変。直呼びを門の名前へ書き分ける）
        scopeActionRequiredFacade.checkScopeContentAccess(userId, orgId, "ORGANIZATION");
        boolean isAdmin = accessControlService.isAdminOrAbove(userId, orgId, "ORGANIZATION");

        // F02.2.1: 閲覧者ロール解決と可視性マップ取得
        ViewerRole viewerRole = roleResolver.resolveViewerRole(userId, "ORGANIZATION", orgId);
        Map<WidgetKey, MinRole> visibilityMap = widgetVisibilityResolver.resolve("ORGANIZATION", orgId);

        List<WidgetSettingResponse> widgetSettings = widgetService.getWidgetSettings(userId, ScopeType.ORGANIZATION, orgId, isAdmin);

        // 組織TODO: 組織スコープの未完了TODO
        Page<TodoEntity> orgTodos = todoRepository.findByScopeTypeAndScopeIdAndDeletedAtIsNull(
                com.mannschaft.app.todo.TodoScopeType.ORGANIZATION, orgId, PageRequest.of(0, 100));
        List<TodoEntity> incompleteOrgTodos = orgTodos.getContent().stream()
                .filter(t -> t.getStatus() == TodoStatus.OPEN || t.getStatus() == TodoStatus.IN_PROGRESS)
                .toList();
        long orgOverdue = incompleteOrgTodos.stream()
                .filter(t -> t.getDueDate() != null && t.getDueDate().isBefore(LocalDate.now(TimezoneContextHolder.get())))
                .count();
        List<Map<String, Object>> orgTodoItems = incompleteOrgTodos.stream()
                .limit(DASHBOARD_ITEM_LIMIT)
                .map(this::toTodoMap)
                .toList();

        // 組織統計
        long totalMembers = userRoleRepository.countByOrganizationId(orgId);

        // F02.8: 組織スコープの告知フィードを取得してお知らせウィジェットに連携
        LocalDateTime now = LocalDateTime.now();
        // 告知の可視性に使う役割はキャッシュなし（降格・離脱の直後に会員限定の項目が見え続けない。ALIC-1 §2.6）
        ViewerRole orgAnnouncementRole = roleResolver.resolveViewerRoleForPreview(userId, "ORGANIZATION", orgId);
        Set<String> orgAllowedVisibilities = resolveVisibilityParam(orgAnnouncementRole);
        List<AnnouncementFeedEntity> orgAnnouncementFeeds = announcementFeedQueryRepository
                .findByScope(AnnouncementScopeType.ORGANIZATION, orgId, orgAllowedVisibilities, null, 10);
        // CMP-261231-1620: 元コンテンツの資格（本文プレビューと同じ判定。5 件の上限の前に絞る）
        Map<Long, SourceState> orgSourceStates = classifySources(orgAnnouncementFeeds, userId,
                java.util.Collections.singletonMap(
                        new com.mannschaft.app.common.visibility.ScopeKey("ORGANIZATION", orgId), orgAnnouncementRole));
        List<GatedAnnouncement> orgNoticeFeeds = filterAnnouncementGated(orgAnnouncementFeeds, userId,
                        feed -> orgAnnouncementRole, orgSourceStates).stream()
                .limit(DASHBOARD_ITEM_LIMIT)
                .toList();
        // F01.2.1 AC-H17: 送信時の宛先の記録（「宛先: …（送信時 N チーム）」）を組織お知らせ一覧と同じ判定で載せる
        List<Map<String, Object>> orgNoticeItems = toAnnouncementFeedMaps(
                orgNoticeFeeds, userId, canViewTargetAudience(userId, orgId));

        // platform_announcements
        List<PlatformAnnouncementEntity> announcements = platformAnnouncementRepository
                .findActiveAnnouncements(LocalDateTime.now());
        List<Map<String, Object>> announcementItems = announcements.stream()
                .limit(DASHBOARD_ITEM_LIMIT)
                .map(this::toAnnouncementMap)
                .toList();

        // F02.2.1: 各ウィジェットを viewerRole.isAtLeast(min_role) で判定し、不可視は null にする
        Map<String, Object> orgTodoData = Map.of("items", orgTodoItems, "overdue_count", orgOverdue,
                "total_incomplete", (long) incompleteOrgTodos.size());
        Map<String, Object> orgStatsData = Map.of(
                "total_teams", 0,
                "total_members", totalMembers,
                "new_members_this_month", 0,
                "active_rate", 0.0);

        // F22.1 第二波: 組織スコープの厳選ウィジェットを並行取得。
        // ①②③（今後の予定/タイムライン/掲示板）は F02.2 組織未実装のため新規実装、④⑤⑥⑧も新設。
        // SWIPE_* キーの可視性（min_role=MEMBER 既定 + DB 上書き）でフィルタする。
        Map<SwipeWidgetKey, MinRole> swipeVisibility =
                swipeWidgetVisibilityResolver.resolve("ORGANIZATION", orgId);
        final java.time.ZoneId userZone = TimezoneContextHolder.get();

        CompletableFuture<List<Map<String, Object>>> upcomingFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildOrgUpcomingEvents(orgId, userId), aggregationExecutor);
        CompletableFuture<List<Map<String, Object>>> postsFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildOrgLatestPosts(orgId), aggregationExecutor);
        CompletableFuture<Map<String, Object>> unreadFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildOrgUnreadThreads(orgId, userId), aggregationExecutor);
        CompletableFuture<List<Map<String, Object>>> blogFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildLatestBlogPosts("ORGANIZATION", orgId), aggregationExecutor);
        CompletableFuture<Map<String, Object>> chatFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildChatSummary("ORGANIZATION", orgId, userId), aggregationExecutor);
        CompletableFuture<Map<String, Object>> calendarFuture =
                CompletableFuture.supplyAsync(() -> scopeWidgetSummaryService.buildCalendarSummary("ORGANIZATION", orgId, userZone, userId), aggregationExecutor);
        CompletableFuture<ActionRequiredSummaryResponse> actionFuture =
                CompletableFuture.supplyAsync(() -> scopeActionRequiredFacade.getActionRequired(userId, "ORGANIZATION", orgId), aggregationExecutor);

        List<Map<String, Object>> orgUpcomingEvents = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_ORG_UPCOMING, joinSwipe(upcomingFuture));
        List<Map<String, Object>> orgLatestPosts = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_ORG_TIMELINE, joinSwipe(postsFuture));
        Map<String, Object> orgUnreadThreads = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_ORG_BULLETIN, joinSwipe(unreadFuture));
        List<Map<String, Object>> orgLatestBlogPosts = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_ORG_BLOG, joinSwipe(blogFuture));
        Map<String, Object> orgChatSummary = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_ORG_CHAT, joinSwipe(chatFuture));
        Map<String, Object> orgCalendarSummary = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_ORG_CALENDAR, joinSwipe(calendarFuture));
        ActionRequiredSummaryResponse orgActionRequired = swipeWidgetVisibilityResolver.filterIfVisible(
                viewerRole, swipeVisibility, SwipeWidgetKey.SWIPE_ORG_ACTION_REQUIRED, joinSwipe(actionFuture));

        return OrgDashboardResponse.builder()
                .orgTeamList(filterIfVisible(viewerRole, visibilityMap, WidgetKey.ORG_TEAM_LIST, List.of()))
                .orgNotices(filterIfVisible(viewerRole, visibilityMap, WidgetKey.ORG_NOTICES, orgNoticeItems))
                .orgTodo(scopeActionRequiredFacade.canViewTodosIn(userId, "ORGANIZATION", orgId)
                        ? filterIfVisible(viewerRole, visibilityMap, WidgetKey.ORG_TODO, orgTodoData) : null)
                .orgProjectProgress(filterIfVisible(
                        viewerRole, visibilityMap, WidgetKey.ORG_PROJECT_PROGRESS, List.of()))
                .orgStats(filterIfVisible(viewerRole, visibilityMap, WidgetKey.ORG_STATS, orgStatsData))
                // ADMIN 限定ウィジェットは F02.2 既存ルール（isAdmin）でフィルタ。本機能の対象外
                .orgBilling(isAdmin ? Map.of() : null)
                .widgetSettings(widgetSettings)
                .platformAnnouncements(announcementItems)
                .viewerRole(viewerRole)
                .widgetVisibility(buildVisibilityList(viewerRole, visibilityMap))
                // F22.1 第二波 追加フィールド（①②③ 組織新設 + ④⑤⑥⑧）
                .orgUpcomingEvents(orgUpcomingEvents)
                .orgLatestPosts(orgLatestPosts)
                .orgUnreadThreads(orgUnreadThreads)
                .orgLatestBlogPosts(orgLatestBlogPosts)
                .orgChatSummary(orgChatSummary)
                .orgCalendarSummary(orgCalendarSummary)
                .orgActionRequired(orgActionRequired)
                .build();
    }

    /**
     * F22.1 第二波: SWIPE サマリの並行取得結果を取り出す。
     *
     * <p>各サマリは独立した {@link CompletableFuture} で取得され、本メソッドで結果を join する。
     * 取得中の例外は握り潰さずログに出し、当該ウィジェットのみ null（＝レスポンスから省略）に縮退する
     * （対処療法禁止: 1 ウィジェットの一時障害でダッシュボード全体を 500 にしない）。</p>
     */
    private <T> T joinSwipe(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (RuntimeException ex) {
            log.warn("DashboardService: SWIPE ウィジェットサマリの取得に失敗。当該ウィジェットを省略します。", ex);
            return null;
        }
    }

    /**
     * 挨拶ヘッダーを生成する。時間帯に応じた挨拶文とサマリーを返す。
     */
    private GreetingResponse buildGreeting(Long userId) {
        String displayName = nameResolverService.resolveUserDisplayName(userId);

        LocalTime now = LocalTime.now();
        String greetingPrefix;
        int hour = now.getHour();
        if (hour >= 5 && hour < 12) {
            greetingPrefix = "おはようございます";
        } else if (hour >= 12 && hour < 18) {
            greetingPrefix = "こんにちは";
        } else {
            greetingPrefix = "こんばんは";
        }

        String message = greetingPrefix + "、" + displayName + "さん";

        // 未読通知数に基づくサマリー構築
        long unreadNotifications = notificationRepository.countByUserIdAndIsReadFalse(userId);
        String summary;
        if (unreadNotifications > 0) {
            summary = "未読のお知らせが" + unreadNotifications + "件あります";
        } else {
            summary = "新しいお知らせはありません";
        }

        return new GreetingResponse(message, summary);
    }

    /**
     * スコープカバレッジ情報を構築する。
     */
    private ScopeCoverageResponse buildScopeCoverage(Long userId) {
        // チーム所属 + 組織所属の合計をスコープ数とする
        // CMP-027: user_roles ∪ memberships の在籍スコープ数（素メンバー/応援者を取りこぼさない）
        List<Long> teamIds = membershipScopeQueryService.findActiveTeamIds(userId);
        List<Long> orgIds = membershipScopeQueryService.findActiveOrganizationIds(userId);
        int totalScopes = teamIds.size() + orgIds.size();
        int displayedScopes = Math.min(totalScopes, MAX_DISPLAY_SCOPES);
        boolean hasHiddenScopes = totalScopes > MAX_DISPLAY_SCOPES;

        return new ScopeCoverageResponse(totalScopes, displayedScopes, hasHiddenScopes);
    }

    /**
     * 統計期間の開始日時を解決する。
     */
    private LocalDateTime resolvePeriodStart(LocalDateTime now, String statsPeriod) {
        return switch (statsPeriod != null ? statsPeriod.toUpperCase() : "WEEK") {
            case "TODAY" -> now.toLocalDate().atStartOfDay();
            case "MONTH" -> now.minusMonths(1);
            default -> now.minusWeeks(1);
        };
    }

    /**
     * 通知エンティティをMap表現に変換する。
     */
    private Map<String, Object> toNotificationMap(NotificationEntity entity) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", entity.getId());
        map.put("type", entity.getNotificationType());
        map.put("title", entity.getTitle());
        map.put("body", entity.getBody());
        map.put("is_read", entity.getIsRead());
        map.put("action_url", entity.getActionUrl());
        map.put("created_at", entity.getCreatedAt());
        return map;
    }

    /**
     * スケジュールエンティティをMap表現に変換する。
     */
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

    /**
     * TODOエンティティをMap表現に変換する。
     */
    private Map<String, Object> toTodoMap(TodoEntity entity) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", entity.getId());
        map.put("title", entity.getTitle());
        map.put("status", entity.getStatus().name());
        map.put("priority", entity.getPriority().name());
        map.put("due_date", entity.getDueDate());
        map.put("parent_id", entity.getParentId());
        map.put("depth", entity.getDepth());
        return map;
    }

    /**
     * タイムライン投稿エンティティをMap表現に変換する。
     */
    private Map<String, Object> toTimelinePostMap(TimelinePostEntity entity) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", entity.getId());
        map.put("content", entity.getContent());
        map.put("created_at", entity.getCreatedAt());
        return map;
    }

    /**
     * F02.2.1: ウィジェットが閲覧者ロールから可視であればデータをそのまま、不可視なら null を返す。
     *
     * <p>{@link ViewerRole#isAdminOrAbove()} が true の場合は可視性チェックをバイパスして
     * 常にデータを返す（管理者は全ウィジェットを閲覧できる）。
     * {@code visibilityMap} に該当キーが含まれない場合（管理対象外ウィジェット）は
     * 既存挙動を保持するため、データをそのまま返す。</p>
     */
    private static <T> T filterIfVisible(ViewerRole viewerRole,
                                         Map<WidgetKey, MinRole> visibilityMap,
                                         WidgetKey key,
                                         T data) {
        if (viewerRole.isAdminOrAbove()) {
            return data;
        }
        MinRole minRole = visibilityMap.get(key);
        if (minRole == null) {
            // 管理対象外ウィジェットは本機能のフィルタ対象外（既存挙動を維持）
            return data;
        }
        return viewerRole.isAtLeast(minRole) ? data : null;
    }

    /**
     * F02.2.1: レスポンス用の可視性配列を構築する。
     *
     * <p>各要素は {@link WidgetVisibilityRowDto} で {@code widget_key / min_role / is_visible} を持つ。
     * 管理者（ADMIN/DEPUTY_ADMIN/SYSTEM_ADMIN）の場合は全ウィジェットが {@code is_visible=true}。</p>
     */
    private static List<WidgetVisibilityRowDto> buildVisibilityList(ViewerRole viewerRole,
                                                                    Map<WidgetKey, MinRole> visibilityMap) {
        List<WidgetVisibilityRowDto> result = new ArrayList<>(visibilityMap.size());
        boolean adminBypass = viewerRole.isAdminOrAbove();
        for (Map.Entry<WidgetKey, MinRole> entry : visibilityMap.entrySet()) {
            result.add(WidgetVisibilityRowDto.builder()
                    .widgetKey(entry.getKey().name())
                    .minRole(entry.getValue())
                    .isVisible(adminBypass || viewerRole.isAtLeast(entry.getValue()))
                    .build());
        }
        return result;
    }

    /**
     * ダッシュボードウィジェット用: 有効なプラットフォームお知らせをFE期待の形式で返す。
     */
    public List<Map<String, Object>> getActivePlatformAnnouncements() {
        List<PlatformAnnouncementEntity> announcements =
                platformAnnouncementRepository.findActiveAnnouncements(LocalDateTime.now());
        return announcements.stream()
                .map(a -> {
                    Map<String, Object> map = new HashMap<>();
                    map.put("id", a.getId());
                    map.put("title", a.getTitle());
                    map.put("content", a.getBody());
                    map.put("severity", toSeverity(a.getPriority()));
                    map.put("isPinned", a.getIsPinned());
                    map.put("publishedAt", a.getPublishedAt());
                    return map;
                })
                .toList();
    }

    /**
     * priority 値を FE 期待の severity 値に変換する。
     */
    private String toSeverity(String priority) {
        if (priority == null) return "INFO";
        return switch (priority.toUpperCase()) {
            case "HIGH" -> "WARNING";
            case "URGENT" -> "URGENT";
            default -> "INFO";
        };
    }

    /**
     * プラットフォームお知らせエンティティをMap表現に変換する。
     */
    private Map<String, Object> toAnnouncementMap(PlatformAnnouncementEntity entity) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", entity.getId());
        map.put("title", entity.getTitle());
        map.put("body", entity.getBody());
        map.put("priority", entity.getPriority());
        return map;
    }

    /**
     * F02.8: ViewerRole から、その閲覧者が閲覧できる visibility 集合を解決する（可視性漏洩根治）。
     *
     * <p>{@link AnnouncementVisibility#allowedFor(String)} の正準マッピングに委譲する:
     * MEMBER 以上は {@code {PUBLIC, SUPPORTERS_AND_ABOVE, MEMBERS_ONLY}}（取りこぼしなし）、
     * SUPPORTER は {@code {PUBLIC, SUPPORTERS_AND_ABOVE}}（MEMBERS_ONLY を露出させない）、
     * PUBLIC / null は {@code {PUBLIC}}。従来の単一文字列方式が抱えていた漏洩・取りこぼしを是正する。</p>
     */
    private Set<String> resolveVisibilityParam(ViewerRole viewerRole) {
        return AnnouncementVisibility.allowedFor(viewerRole == null ? null : viewerRole.name());
    }

    /**
     * F02.8: AnnouncementFeedEntity をダッシュボード表示用 Map に変換する。
     */
    private Map<String, Object> toAnnouncementFeedMap(AnnouncementFeedEntity feed) {
        return toAnnouncementFeedMap(feed, false, false);
    }

    /**
     * @param locked                課金ゲートで本文を見られない告知か（宛先の記録・要約などを伏せる）
     * @param includeTargetAudience 送信時の宛先の記録（{@code target_audience}）を載せるか。
     *                              呼び出し側が閲覧者ごとに判定する（{@link #canViewTargetAudience}）
     */
    private Map<String, Object> toAnnouncementFeedMap(
            AnnouncementFeedEntity feed, boolean locked, boolean includeTargetAudience) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", feed.getId());
        map.put("scope_type", feed.getScopeType().name());
        map.put("scope_id", feed.getScopeId());
        map.put("content_preview_available", feed.getSourceType() == com.mannschaft.app.social.announcement.AnnouncementSourceType.BLOG_POST
                || feed.getSourceType() == com.mannschaft.app.social.announcement.AnnouncementSourceType.BULLETIN_THREAD);
        map.put("title_cache", feed.getTitleCache());
        map.put("priority", feed.getPriority());
        map.put("is_pinned", feed.getIsPinned());
        map.put("expires_at", feed.getExpiresAt());
        map.put("created_at", feed.getCreatedAt());
        map.put("access_state", locked ? "LOCKED" : "FULL");
        if (!locked) {
            map.put("source_type", feed.getSourceType() != null ? feed.getSourceType().name() : null);
            map.put("source_id", feed.getSourceId());
            map.put("excerpt_cache", feed.getExcerptCache());
            // 値は告知 API（AnnouncementFeedItemDto#targetAudience）と同じ型・同じ読み方
            map.put("target_audience", includeTargetAudience
                    ? com.mannschaft.app.social.announcement.audience.TargetAudience.fromJson(feed.getTargetAudience())
                    : null);
        }
        return map;
    }

    /**
     * 閲覧者が、組織のお知らせの宛先の記録（チームグループ名・チーム数）を見てよいか。
     *
     * <p>組織お知らせ一覧（{@code AnnouncementFeedOrgController#canViewTargetAudience}）・チームグループの閲覧 API と
     * 同じ判定: 組織の MEMBER 以上または SYSTEM_ADMIN（F01.2.1 §3.1・§10.1）。ダッシュボードの組織タブだけ
     * 宛先が出ない食い違い（実機E2E #4009 D-2）を起こさないため、判定もそろえる。</p>
     */
    private boolean canViewTargetAudience(Long userId, Long orgId) {
        if (userId == null) {
            return false;
        }
        return accessControlService.isSystemAdmin(userId)
                || accessControlService.hasRoleOrAbove(userId, orgId, "ORGANIZATION", "MEMBER");
    }

    private List<Map<String, Object>> toAnnouncementFeedMaps(
            List<GatedAnnouncement> feeds, Long userId, boolean includeTargetAudience) {
        if (feeds.isEmpty()) return List.of();
        Set<Long> readIds = announcementReadService.fetchReadFeedIds(userId,
                feeds.stream().map(item -> item.feed().getId()).toList());
        return feeds.stream().map(item -> {
            Map<String, Object> map = toAnnouncementFeedMap(item.feed(), item.locked(), includeTargetAudience);
            map.put("is_read", readIds.contains(item.feed().getId()));
            // ×（解除）の本人判定用（CMP-261224-0722）。解除 API と同じ「登録者 = 閲覧者」を真偽値で渡し、作者 ID は返さない
            // （退会者 ID 秘匿 F02.6）。閲覧者は認証済みの本人なので、他人（退会者を含む）の行は常に false
            map.put("mine", userId != null && userId.equals(item.feed().getAuthorId()));
            return map;
        }).toList();
    }

    /**
     * 告知の元コンテンツの元の判定を一括で求める（CMP-261231-1620）。候補が無ければ判定の部品を呼ばない（SQL を撃たない）。
     */
    private Map<Long, SourceState> classifySources(List<AnnouncementFeedEntity> feeds, Long userId,
                                                   Map<com.mannschaft.app.common.visibility.ScopeKey, ViewerRole> directRoles) {
        if (feeds.isEmpty()) {
            return Map.of();
        }
        return announcementSourceReadability.classify(feeds, userId, directRoles);
    }

    /**
     * Dashboardの告知にも一覧と同じ課金軸を適用する（ゲート判定は1回のバッチ）。CMP-261231-1620: 告知自身の課金と元の判定
     * （{@code sourceStates}）を {@link AnnouncementSourceReadability#compose} で合成し、最終結果が「出さない」の告知は項目ごと除き、
     * LOCKED は題名だけの形にする。元の判定が無い告知は fail-closed で除く。
     */
    private List<GatedAnnouncement> filterAnnouncementGated(
            List<AnnouncementFeedEntity> feeds, Long userId,
            java.util.function.Function<AnnouncementFeedEntity, ViewerRole> ownerRoleOf,
            Map<Long, SourceState> sourceStates) {
        if (feeds.isEmpty()) {
            return List.of();
        }
        Map<Long, ContentGateTarget> targets = feeds.stream()
                .filter(feed -> DashboardService.targetOf(feed) != null)
                .collect(java.util.stream.Collectors.toMap(
                        AnnouncementFeedEntity::getId,
                        DashboardService::targetOf,
                        (first, ignored) -> first));
        Map<Long, GateCheckResponse> gates = paymentGateService == null ? Map.of() : paymentGateService.checkAccessBatch(
                ContentGateType.ANNOUNCEMENT,
                feeds.stream().map(AnnouncementFeedEntity::getId).toList(), userId, targets);
        if (gates == null) {
            return List.of();
        }
        List<GatedAnnouncement> gated = new ArrayList<>();
        for (AnnouncementFeedEntity feed : feeds) {
            // 告知の課金の ADMIN 素通しは告知の所有スコープの ADMIN だけ（宛先チームの ADMIN・SYSTEM_ADMIN は素通ししない）
            AnnouncementSourceReadability.FeedGate feedGate = AnnouncementSourceReadability.FeedGate.of(
                    gates.get(feed.getId()), ownerRoleOf.apply(feed) == ViewerRole.ADMIN);
            AnnouncementSourceReadability.FinalState finalState = AnnouncementSourceReadability.compose(
                    sourceStates.getOrDefault(feed.getId(), SourceState.DENIED), feedGate);
            if (finalState != AnnouncementSourceReadability.FinalState.OMIT) {
                gated.add(new GatedAnnouncement(feed, finalState == AnnouncementSourceReadability.FinalState.LOCKED));
            }
        }
        return gated;
    }

    /**
     * 組織告知の所有組織での閲覧者の役割を、キャッシュなしで組織ごとに 1 回（SQL 定数本）まとめて解決する。
     * 課金ゲートの ADMIN 素通しを組織での役割で決めるために使う（チームの役割は使わない）。
     */
    private Map<Long, ViewerRole> resolveOrgRolesFresh(Long userId, List<AnnouncementFeedEntity> orgFeeds) {
        Set<com.mannschaft.app.common.visibility.ScopeKey> scopes = new java.util.LinkedHashSet<>();
        for (AnnouncementFeedEntity feed : orgFeeds) {
            if (feed.getScopeType() == AnnouncementScopeType.ORGANIZATION && feed.getScopeId() != null) {
                scopes.add(new com.mannschaft.app.common.visibility.ScopeKey("ORGANIZATION", feed.getScopeId()));
            }
        }
        if (scopes.isEmpty()) {
            return Map.of();
        }
        Map<Long, ViewerRole> roles = new HashMap<>();
        Map<com.mannschaft.app.common.visibility.ScopeKey, ViewerRole> resolved =
                roleResolver.resolveViewerRolesFresh(userId, scopes);
        if (resolved != null) {
            resolved.forEach((scope, role) -> roles.put(scope.scopeId(), role));
        }
        return roles;
    }

    private static ContentGateTarget targetOf(AnnouncementFeedEntity feed) {
        if (feed == null || feed.getId() == null || feed.getScopeType() == null || feed.getScopeId() == null) {
            return null;
        }
        return feed.getScopeType() == AnnouncementScopeType.TEAM
                ? new ContentGateTarget(feed.getId(), feed.getScopeId(), null)
                : feed.getScopeType() == AnnouncementScopeType.ORGANIZATION
                    ? new ContentGateTarget(feed.getId(), null, feed.getScopeId()) : null;
    }

    private record GatedAnnouncement(AnnouncementFeedEntity feed, boolean locked) {}
}
