package com.mannschaft.app.dashboard.controller;

import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.bulletin.service.BulletinUnreadQueryService;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.dashboard.ScopeType;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.i18n.ErrorMessageResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import com.mannschaft.app.dashboard.ScheduleFeedErrorCode;
import com.mannschaft.app.dashboard.dto.ActivityFeedPageResponse;
import com.mannschaft.app.dashboard.dto.ChatHubResponse;
import com.mannschaft.app.dashboard.dto.DashboardAnnouncementResponse;
import com.mannschaft.app.dashboard.dto.OrgDashboardResponse;
import com.mannschaft.app.dashboard.dto.PersonalDashboardResponse;
import com.mannschaft.app.dashboard.dto.TeamDashboardResponse;
import com.mannschaft.app.dashboard.dto.UpdateWidgetSettingsRequest;
import com.mannschaft.app.dashboard.dto.WidgetSettingResponse;
import com.mannschaft.app.dashboard.service.ActivityFeedService;
import com.mannschaft.app.dashboard.service.ChatHubService;
import com.mannschaft.app.dashboard.service.DashboardService;
import com.mannschaft.app.dashboard.service.DashboardWidgetService;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.reservation.repository.ReservationRepository;
import com.mannschaft.app.organization.dto.OrganizationNameIconView;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.schedule.dto.ScopeScheduleView;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.service.ScheduleScopeQueryService;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.shift.dto.UpcomingAssignedSlotResponse;
import com.mannschaft.app.shift.service.ShiftMyService;
import com.mannschaft.app.team.dto.TeamNameIconView;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * ダッシュボードコントローラー。
 * 個人・チーム・組織ダッシュボードの一括取得、個別ウィジェットデータ取得、
 * ウィジェット設定のCRUDを提供する。
 */
@RestController
@RequestMapping("/api/v1/dashboard")
@Tag(name = "ダッシュボード")
@RequiredArgsConstructor
public class DashboardController {

    /** 未読スレッド集計で走査するチームあたりのスレッド上限（ピン留め優先→更新日時降順の先頭）。 */
    private static final int UNREAD_BULLETIN_SCAN_LIMIT_PER_TEAM = 100;

    /**
     * CMP-261113-1507: ローカル {@code @ExceptionHandler} が返す message を利用者の言語で解決するための訳ソース。
     * コンストラクタ引数を増やすと多数の単体テストの組み立てが壊れるため、フィールド注入にしている
     * （単体テストで未注入のときは ja の enum 文言へ倒す）。
     */
    @Autowired(required = false)
    private MessageSource messageSource;

    private final DashboardService dashboardService;
    private final DashboardWidgetService widgetService;
    private final ActivityFeedService activityFeedService;
    private final ChatHubService chatHubService;
    private final AccessControlService accessControlService;
    private final NotificationRepository notificationRepository;
    private final TimelinePostRepository timelinePostRepository;
    private final ScheduleRepository scheduleRepository;
    private final MembershipScopeQueryService membershipScopeQueryService;
    private final ChatChannelMemberRepository chatChannelMemberRepository;
    private final TeamRepository teamRepository;
    private final ContentVisibilityChecker contentVisibilityChecker;
    /** 司令塔第二弾: 個人「今後の予定」への本人シフト統合用（ADHD-UX戦役第四陣）。 */
    /**
     * CMP-260908-2117: 「今後の予定」のシフトは割当の正本である
     * {@code shift_slots.assigned_user_ids} から引く（旧: {@code ShiftAssignmentRepository}）。
     * 旧経路は自動割当の確定行しか見ておらず、手動割当が本人に表示されなかった。
     *
     * <p>shift のリポジトリ・エンティティへ直接依存すると番人 D-1/D-5 に反するため、
     * shift ドメインの Service 経由で DTO を受け取る（モジュラーモノリス原則）。</p>
     */
    private final ShiftMyService shiftMyService;
    /** CMP-261103-1225: 「今後の予定」のチーム・組織予定を所属スコープ数に依存せず一括取得する。 */
    private final ScheduleScopeQueryService scheduleScopeQueryService;
    /** CMP-261103-1225: 未読スレッド数をチーム数・スレッド数に依存せず 1 クエリで数える。 */
    private final BulletinUnreadQueryService bulletinUnreadQueryService;
    /** 司令塔第二弾: 個人「今後の予定」への本人予約統合用（ADHD-UX戦役第四陣）。 */
    private final ReservationRepository reservationRepository;
    /**
     * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: シフト・予約は範囲外の機能。範囲外が閉じている間は
     * 「今後の予定」に統合せず、shift・reservation へ問い合わせない（項目を 0 件で埋めるのではなく、種別ごと出さない）。
     */
    private final ExtendedScopeGate extendedScopeGate;

    /** F22.1 第二波: 統合「要対応」集計の遅延取得（第 2 段階）に使用する。 */
    private final com.mannschaft.app.dashboard.service.ScopeActionRequiredFacade scopeActionRequiredFacade;
    private final OrganizationService organizationService;
    private final TeamService teamService;
    private final com.mannschaft.app.admin.service.PlatformAnnouncementService platformAnnouncementService;

    // ============================================
    // 個人ダッシュボード
    // ============================================

    /**
     * 個人ダッシュボードの全ウィジェットデータを一括取得する。
     */
    @SelfScopedEndpoint("dashboardService.getPersonalDashboard の検索キーは SecurityUtils.getCurrentUserId() の"
            + "userId のみで、リクエストは他ユーザーの識別子を受け取らない（DashboardController.java:120）")
    @GetMapping
    @Operation(summary = "個人ダッシュボード一括取得",
            description = "ログインユーザーの個人ダッシュボードを取得する。priority=CRITICALで第1段階ウィジェットのみ高速返却")
    public ResponseEntity<ApiResponse<PersonalDashboardResponse>> getPersonalDashboard(
            @Parameter(description = "取得優先度（CRITICAL / ALL）") @RequestParam(defaultValue = "ALL") String priority) {
        Long userId = SecurityUtils.getCurrentUserId();
        PersonalDashboardResponse response = dashboardService.getPersonalDashboard(userId, priority);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * プラットフォームお知らせ取得（WidgetPlatformAnnouncements 用）。
     */
    // 認可根治戦役 Wave4 ロットD: 本エンドポイントは Controller / Service にコード上の認可判定を
    // 持たないが、SecurityConfig のパス単位宣言的認可（deny-by-default の anyRequest().authenticated()）
    // でログイン済みユーザーにのみ到達が強制されている。
    // 根拠: SecurityConfig の .anyRequest().authenticated()
    // 応答は platformAnnouncementService.getActiveAnnouncements() が返す公開中の全ユーザー共通の
    // お知らせのみで、認証済みユーザーであれば誰が呼んでも同一の結果になる（ユーザー固有データを
    // 含まない）ため、authenticated() のみで安全に成立する。
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/announcements")
    @Operation(summary = "プラットフォームお知らせ取得", description = "公開中のプラットフォームお知らせ一覧を返す")
    public ResponseEntity<ApiResponse<List<DashboardAnnouncementResponse>>> getAnnouncements() {
        List<DashboardAnnouncementResponse> announcements = platformAnnouncementService
                .getActiveAnnouncements()
                .stream()
                .map(a -> new DashboardAnnouncementResponse(
                        a.getId(),
                        a.getTitle(),
                        a.getBody(),
                        mapSeverity(a.getPriority()),
                        a.getIsPinned(),
                        a.getPublishedAt()))
                .toList();
        return ResponseEntity.ok(ApiResponse.of(announcements));
    }

    private static String mapSeverity(String priority) {
        if (priority == null) return "INFO";
        return switch (priority.toUpperCase()) {
            case "URGENT", "CRITICAL" -> "URGENT";
            case "HIGH", "WARNING" -> "WARNING";
            default -> "INFO";
        };
    }

    /**
     * お知らせ欄の詳細一覧（ページネーション対応）。
     */
    @SelfScopedEndpoint("notificationRepository の検索条件が SecurityUtils.getCurrentUserId() の"
            + "userId のみで、リクエストは他ユーザーの識別子を受け取らない（DashboardController.java:163）")
    @GetMapping("/notices")
    @Operation(summary = "お知らせ一覧", description = "個人ダッシュボードのお知らせ欄（カーソルページネーション対応）")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getNotices(
            @RequestParam(required = false) Long cursor,
            @RequestParam(defaultValue = "20") Integer limit,
            @RequestParam(required = false) Boolean isRead) {
        Long userId = SecurityUtils.getCurrentUserId();
        int resolvedLimit = Math.min(limit, 50);

        // CMP-261124-0159 PR-N（F00 §20.3.1・AC-0159-39）: 送り元が非公開チームで本人が正式メンバー未満の通知は出さない
        // （通知一覧と同じ述語。判定は門の一括版 1 回）。注入を変えられない（凍結ストアの照合キー）ため注入済みのファサード経由。
        // 外すチームが無ければ従来の取得のまま。
        Set<Long> hiddenTeamIds = scopeActionRequiredFacade.findHiddenNotificationTeamIds(userId);
        long totalCount;
        boolean hasNext;
        List<Map<String, Object>> items;
        long nextCursor;
        if (hiddenTeamIds.isEmpty()) {
            Page<NotificationEntity> page;
            if (Boolean.FALSE.equals(isRead)) {
                page = notificationRepository.findByUserIdAndIsReadFalseOrderByCreatedAtDesc(
                        userId, PageRequest.of(0, resolvedLimit));
            } else {
                page = notificationRepository.findByUserIdOrderByCreatedAtDesc(
                        userId, PageRequest.of(0, resolvedLimit));
            }
            totalCount = page.getTotalElements();
            hasNext = page.hasNext();
            items = page.getContent().stream()
                    .map(n -> noticeItem(n.getId(), n.getNotificationType(), n.getTitle(), n.getBody(), n.getIsRead(),
                            n.getActionUrl(), n.getCreatedAt()))
                    .toList();
            nextCursor = items.isEmpty() ? 0 : page.getContent().getLast().getId();
        } else {
            Page<com.mannschaft.app.notification.dto.NotificationResponse> page =
                    scopeActionRequiredFacade.listPersonalNoticesExcludingTeams(
                            userId, Boolean.FALSE.equals(isRead) ? Boolean.FALSE : null, hiddenTeamIds, resolvedLimit);
            totalCount = page.getTotalElements();
            hasNext = page.hasNext();
            items = page.getContent().stream()
                    .map(n -> noticeItem(n.getId(), n.getNotificationType(), n.getTitle(), n.getBody(), n.getIsRead(),
                            n.getActionUrl(), n.getCreatedAt()))
                    .toList();
            nextCursor = items.isEmpty() ? 0 : page.getContent().getLast().getId();
        }

        return ResponseEntity.ok(ApiResponse.of(Map.of(
                "items", items,
                "meta", Map.of("next_cursor", nextCursor, "limit", resolvedLimit, "total_count", totalCount, "has_next", hasNext)
        )));
    }

    /** お知らせ欄の 1 件（従来と同じ形。CMP-261124-0159 PR-N で取得経路が 2 つになったため共通化）。 */
    private static Map<String, Object> noticeItem(Long id, String type, String title, String body, Boolean isRead,
                                                  String actionUrl, java.time.LocalDateTime createdAt) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", id);
        map.put("type", type);
        map.put("title", title);
        map.put("body", body);
        map.put("is_read", isRead);
        map.put("action_url", actionUrl);
        map.put("created_at", createdAt);
        return map;
    }

    /**
     * 自分の投稿一覧（ページネーション対応）。
     */
    @SelfScopedEndpoint("scopeActionRequiredFacade.findOwnRecentPostsWithinTeamContentCap の検索条件が"
            + "SecurityUtils.getCurrentUserId() のみで、リクエストは他ユーザーの識別子を受け取らない"
            + "（DashboardController.java:210）")
    @GetMapping("/my-posts")
    @Operation(summary = "自分の投稿一覧", description = "自分のタイムライン投稿一覧（カーソルページネーション対応）")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getMyPosts(
            @RequestParam(required = false) Long cursor,
            @RequestParam(defaultValue = "10") Integer limit) {
        Long userId = SecurityUtils.getCurrentUserId();
        // ページング契約: 未指定は 10、1 未満は 400（COMMON_001）、上限 50 へ丸める
        int resolvedLimit = com.mannschaft.app.common.paging.PageRequests.limit(limit, 10, 50);

        // CMP-261124-0159（AC-0159-23）: 閲覧できなくなったチームへの投稿は件数の制限より前に除く（一括取得と同じ経路）
        // 各要素は id / content / created_at / reaction_count / reply_count（従来の応答と同じキー）
        List<Map<String, Object>> items =
                scopeActionRequiredFacade.findOwnRecentPostsWithinTeamContentCap(userId, resolvedLimit);

        long nextCursor = items.isEmpty() ? 0 : (Long) items.getLast().get("id");

        return ResponseEntity.ok(ApiResponse.of(Map.of(
                "items", items,
                "meta", Map.of("next_cursor", nextCursor, "limit", resolvedLimit, "total_count", items.size(), "has_next", items.size() >= resolvedLimit)
        )));
    }

    /**
     * 個人TODOウィジェット用データ取得。
     */
    @SelfScopedEndpoint("dashboardService.getPersonalTodos の検索キーが SecurityUtils.getCurrentUserId() の"
            + "userId のみで、リクエストは他ユーザーの識別子を受け取らない（DashboardController.java:239）")
    @GetMapping("/todos")
    @Operation(summary = "個人TODO一覧", description = "自分がアサインされた未完了TODOの一覧と期限切れ件数を取得")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getPersonalTodos() {
        Long userId = SecurityUtils.getCurrentUserId();
        Map<String, Object> response = dashboardService.getPersonalTodos(userId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 直近イベント + 出欠状況。
     */
    @GetMapping("/upcoming-events")
    @Operation(summary = "直近イベント",
            description = "今後N日間のイベント + 本人のシフト + 本人の予約を横断統合し、開始日時昇順で返す（kind: EVENT/SHIFT/RESERVATION）")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getUpcomingEvents(
            @RequestParam(defaultValue = "7") Integer days) {
        Long userId = SecurityUtils.getCurrentUserId();
        // ユーザーTZの当日0時を起点とすることで、今日すでに始まった予定・終日予定（start_at=当日00:00）を含める。
        // getCalendar と同じパターンで LocalDate.now(zone).atStartOfDay() を使用する。
        java.time.ZoneId zone = TimezoneContextHolder.get();
        LocalDateTime from = LocalDate.now(zone).atStartOfDay();
        LocalDateTime until = from.plusDays(days);
        // シフト・予約は slot_date（LocalDate）で絞り込むため、日付境界のみ切り出す。
        LocalDate fromDate = from.toLocalDate();
        LocalDate untilDate = until.toLocalDate();

        // 個人スケジュール（チーム・組織に紐付かないもののみ）
        List<ScheduleEntity> personalSchedules = scheduleRepository
                .findByUserIdAndTeamIdIsNullAndOrganizationIdIsNullAndStartAtBetweenOrderByStartAtAsc(userId, from, until);
        // 所属チームのスケジュール（CMP-027: user_roles ∪ memberships の在籍チーム）
        // CMP-261103-1225: 所属スコープごとの取得（N+1）を、schedule ドメインの照会 Service 経由の IN 句 1 クエリへまとめる。
        // 並びは修正前と同じ「所属スコープ順 → 各スコープ内 start_at 昇順」で返る。
        List<Long> teamIdsForSchedule = membershipScopeQueryService.findActiveTeamIds(userId);
        List<ScopeScheduleView> teamSchedules =
                scheduleScopeQueryService.findTeamSchedulesBetween(teamIdsForSchedule, from, until);
        // 所属組織のスケジュール（CMP-027: user_roles ∪ memberships の在籍組織）
        List<Long> orgIdsForSchedule = membershipScopeQueryService.findActiveOrganizationIds(userId);
        List<ScopeScheduleView> orgSchedules =
                scheduleScopeQueryService.findOrganizationSchedulesBetween(orgIdsForSchedule, from, until);

        // F00 認可基盤連携（2026-05-29）: チーム横断・組織横断スケジュールは
        // visibility を必ず反映させるため、ID 群を
        // filterAccessible に通して可視なものだけ採用する（team/org をまとめて 1 回判定）。
        // 個人スケジュールは本人取得のため対象外で常に含める。
        List<Long> teamOrgScheduleIds = new ArrayList<>();
        teamSchedules.forEach(v -> teamOrgScheduleIds.add(v.id()));
        orgSchedules.forEach(v -> teamOrgScheduleIds.add(v.id()));
        Set<Long> visibleTeamOrgIds = teamOrgScheduleIds.isEmpty()
                ? Set.of()
                : contentVisibilityChecker.filterAccessible(
                        ReferenceType.SCHEDULE,
                        teamOrgScheduleIds,
                        userId);
        List<ScopeScheduleView> visibleTeamSchedules = teamSchedules.stream()
                .filter(v -> visibleTeamOrgIds.contains(v.id()))
                .toList();
        List<ScopeScheduleView> visibleOrgSchedules = orgSchedules.stream()
                .filter(v -> visibleTeamOrgIds.contains(v.id()))
                .toList();

        // CMP-261103-1225: 予定ごとの team/organization の findById（N+1）を廃し、team / organization ドメインの
        // Service 経由でそれぞれ IN 句 1 クエリにまとめて名前・アイコンを解決する。
        // 論理削除済みチームは findById と同じく @SQLRestriction で除外され、名前・アイコンは null になる。
        Map<Long, TeamNameIconView> teamLabels = teamService.getNameIconsByIds(visibleTeamSchedules.stream()
                .map(ScopeScheduleView::teamId).filter(java.util.Objects::nonNull).collect(Collectors.toSet()));
        Map<Long, OrganizationNameIconView> orgLabels = organizationService.getNameIconsByIds(
                visibleOrgSchedules.stream()
                        .map(ScopeScheduleView::organizationId).filter(java.util.Objects::nonNull)
                        .collect(Collectors.toSet()));

        List<Map<String, Object>> items = new ArrayList<>();
        personalSchedules.stream()
                .map(e -> toScheduleMapPersonal(e))
                .forEach(items::add);
        for (ScopeScheduleView v : visibleTeamSchedules) {
            TeamNameIconView label = v.teamId() != null ? teamLabels.get(v.teamId()) : null;
            items.add(toScopeScheduleMap(v, "TEAM",
                    label != null ? label.name() : null, label != null ? label.iconUrl() : null));
        }
        for (ScopeScheduleView v : visibleOrgSchedules) {
            OrganizationNameIconView label = v.organizationId() != null ? orgLabels.get(v.organizationId()) : null;
            items.add(toScopeScheduleMap(v, "ORG",
                    label != null ? label.name() : null, label != null ? label.iconUrl() : null));
        }

        // 司令塔第二弾（ADHD-UX戦役第四陣）: 本人のシフト・予約（CONFIRMED・代表行）を統合する。
        // それぞれ userId で絞り込み済みのため他人分の混入はない（AC-B2-2）。
        // CMP-260908-2117: シフトは割当の正本 shift_slots.assigned_user_ids から引く
        //（旧実装は shift_assignments の CONFIRMED を引いており、手動割当が本人に表示されなかった）。
        // 未公開シフト表の遮断は shift ドメイン側のクエリ（FULLY_VISIBLE_SQL）が担う。
        // クエリ本数は「シフト枠1 + シフト表1（shift Service 内）+ 予約1 + チーム名1」の固定 4 本で、
        // items 件数に依存しない（AC-B2-5・N+1回避。旧実装比で +1 本）。
        // 先行リリース 陣 A3-3: 範囲外（シフト・予約）が閉じている間は問い合わせず、SHIFT・RESERVATION を出さない。
        boolean extendedScopeOpen = extendedScopeGate.isOpen();
        // CMP-261124-0159（AC-0159-23・殿裁定 2026-12-08）: シフトはチームが作成し本人に割り当てたチームの中身なので、
        // TODO の割り当てと同じく親チーム上限を適用する（外されたチーム・非公開チームで正式メンバー以上でない分を、集計前に
        // 所属チームでまとめて 1 回だけ判定して除く。問い合わせ本数は件数・チーム数に比例しない）。予約は本人が申し込んだ
        // 本人の資産なので上限の対象外。
        List<UpcomingAssignedSlotResponse> shiftSlots = extendedScopeOpen
                ? excludeShiftsBeyondTeamContentCap(userId,
                        shiftMyService.getUpcomingAssignedSlots(userId, fromDate, untilDate))
                : List.of();
        List<Object[]> reservationRows = extendedScopeOpen
                ? reservationRepository.findUpcomingByUserIdBetween(userId, fromDate, untilDate)
                : List.of();

        Set<Long> teamIds = new HashSet<>();
        for (UpcomingAssignedSlotResponse slot : shiftSlots) {
            if (slot.getTeamId() != null) teamIds.add(slot.getTeamId());
        }
        for (Object[] row : reservationRows) {
            Long teamId = (Long) row[5];
            if (teamId != null) teamIds.add(teamId);
        }
        Map<Long, TeamEntity> teamMap = teamIds.isEmpty()
                ? Map.of()
                : teamRepository.findAllById(teamIds).stream()
                        .collect(Collectors.toMap(TeamEntity::getId, t -> t));

        shiftSlots.stream()
                .map(slot -> toShiftMap(slot, teamMap))
                .forEach(items::add);
        reservationRows.stream().map(row -> toReservationMap(row, teamMap)).forEach(items::add);

        items.sort((a, b) -> ((LocalDateTime) a.get("start_at")).compareTo((LocalDateTime) b.get("start_at")));

        return ResponseEntity.ok(ApiResponse.of(items));
    }

    /** 親チーム上限を越えるチームのシフトを除く（CMP-261124-0159。チーム ID でまとめて 1 回だけ判定する）。 */
    private List<UpcomingAssignedSlotResponse> excludeShiftsBeyondTeamContentCap(
            Long userId, List<UpcomingAssignedSlotResponse> shiftSlots) {
        List<Long> shiftTeamIds = shiftSlots.stream()
                .map(UpcomingAssignedSlotResponse::getTeamId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (shiftTeamIds.isEmpty()) {
            return shiftSlots;
        }
        Set<Long> beyond = scopeActionRequiredFacade.findShiftTeamIdsBeyondContentCap(userId, shiftTeamIds);
        if (beyond == null || beyond.isEmpty()) {
            return shiftSlots;
        }
        return shiftSlots.stream()
                .filter(slot -> slot.getTeamId() == null || !beyond.contains(slot.getTeamId()))
                .toList();
    }

    /**
     * 未読スレッド一覧。
     */
    @SelfScopedEndpoint("userRoleRepository.findByUserIdAndTeamIdIsNotNull と "
            + "chatChannelMemberRepository.findByUserId がいずれも SecurityUtils.getCurrentUserId() の"
            + "userId のみで絞り込まれ、リクエストは他ユーザーの識別子を受け取らない（DashboardController.java:340）")
    @GetMapping("/unread-threads")
    @Operation(summary = "未読スレッド一覧", description = "未読の掲示板スレッド + チャットチャネルを横断取得")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getUnreadThreads(
            @RequestParam(defaultValue = "10") Integer limit) {
        Long userId = SecurityUtils.getCurrentUserId();

        // 掲示板: 所属チームのスレッドで未読のもの（CMP-027: user_roles ∪ memberships の在籍チーム）
        List<Long> bulletinTeamIds = membershipScopeQueryService.findActiveTeamIds(userId);
        // CMP-261103-1225: チームごとの先頭 100 件取得 × スレッドごとの既読判定（N+1）を、
        // 「チームごとの先頭 100 件のうち未読の件数」を数える 1 クエリへまとめる（走査上限の意味は不変）。
        // bulletin ドメインの照会 Service を経由する（他ドメインの Repository を直接呼ばない）。
        long totalUnreadBulletin = bulletinUnreadQueryService.countUnreadInTopThreadsPerScope(
                com.mannschaft.app.bulletin.ScopeType.TEAM, bulletinTeamIds,
                UNREAD_BULLETIN_SCAN_LIMIT_PER_TEAM, userId);

        // チャット: 未読数合計。CMP-261124-0159（AC-0159-23）: 親チーム上限を越えるチーム系チャンネルの未読は含めない
        //（個人ダッシュボードの一括取得と同じ集計。チャンネル数・チーム数に比例しない）。
        long totalUnreadChat = dashboardService.countUnreadChatExcludingBeyondTeamContentCap(userId);

        return ResponseEntity.ok(ApiResponse.of(Map.of(
                "bulletin_threads", List.of(),
                "chat_channels", List.of(),
                "total_unread_bulletin", totalUnreadBulletin,
                "total_unread_chat", totalUnreadChat
        )));
    }

    /**
     * 最近のアクティビティ。
     */
    @SelfScopedEndpoint("スコープIDが membershipScopeQueryService.findActiveTeamIds / findActiveOrganizationIds"
            + "（いずれも認証主体の userId のみで絞り込む）から導出された自分の所属チーム・所属組織IDのみで、"
            + "リクエストで他ユーザーの識別子は受け取らない（DashboardController.java:399-419）")
    @GetMapping("/activity")
    @Operation(summary = "最近のアクティビティ", description = "所属チーム/組織を横断した最近の活動フィード")
    public ResponseEntity<ApiResponse<ActivityFeedPageResponse>> getActivity(
            @RequestParam(required = false) Long cursor,
            @RequestParam(defaultValue = "10") Integer limit) {
        // F03.18 §7 D-1: 入口で cursor / limit を検証する。ErrorCode をデッドコードにしない。
        if (cursor != null && cursor <= 0) {
            throw new BusinessException(ScheduleFeedErrorCode.INVALID_CURSOR);
        }
        if (limit != null && limit <= 0) {
            throw new BusinessException(ScheduleFeedErrorCode.INVALID_LIMIT);
        }

        Long userId = SecurityUtils.getCurrentUserId();
        // 所属チームIDと所属組織IDの «両方» をスコープとする（CMP-027: user_roles ∪ memberships の在籍）。
        // 従来はチームIDしか集めておらず、ORGANIZATION スコープの活動が原理的に一件も表示されなかった
        // （SCHEDULE 系だけでなく既存7種別も同じく被害を受けていた）。
        List<Long> teamIds = membershipScopeQueryService.findActiveTeamIds(userId);
        List<Long> orgIds = membershipScopeQueryService.findActiveOrganizationIds(userId);
        ActivityFeedPageResponse response =
                activityFeedService.getActivityFeed(userId, cursor, limit, teamIds, orgIds);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 本コントローラのクエリパラメータ型変換失敗を、ドメイン固有のエラーコードへ写像する。
     *
     * <p>F03.18 §7: {@code cursor=abc} のような非数値カーソルは、{@code @RequestParam Long cursor}
     * のバインドが本体到達 «前» に失敗するため、そのままでは {@code GlobalExceptionHandler} の
     * 既定写像で {@code COMMON_001} になり、入口バリデーションが投げる {@code SCHEDULE_FEED_001}
     * （範囲外カーソル）と契約が食い違う。「不正なカーソルは常に SCHEDULE_FEED_001」という
     * 契約を守るため、当該パラメータの型変換例外だけをここで写像する。</p>
     *
     * <p>コントローラ局所の {@code @ExceptionHandler} を使うのは、{@code GlobalExceptionHandler}
     * 側に "cursor" という汎用的なパラメータ名の分岐を足すと、無関係な他エンドポイントの
     * 型変換エラーまで巻き込むため（既存の {@code isUnresolvedScopeSlug} は 404 という
     * 全体共通の意味づけだったが、SCHEDULE_FEED_001 は本機能固有である）。
     * 局所ハンドラの前例: {@code WeatherController} / {@code OrganizationTeamSearchController}。</p>
     *
     * <p><b>CMP-045</b>: 本ハンドラは {@code @ExceptionHandler} の性質上コントローラ全体に効くため、
     * パラメータ«名»だけで分岐すると同名パラメータを持つ他エンドポイント（{@code /notices},
     * {@code /my-posts}, {@code /unread-threads}）まで SCHEDULE_FEED_001/002 に巻き込まれる。
     * 発生元メソッドが {@link #getActivity} であることを {@link MethodParameter#getMethod()} で
     * 確認してから写像する（文字列名の直書きに頼らず、メソッド参照から得た {@link Method} 同一性で
     * 判定するため、{@code getActivity} がリネームされてもコンパイルが追従しズレない。
     * 崩れた場合の検知は {@code DashboardActivityValidationTest} の陰性対照テストが担保する）。</p>
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleParameterTypeMismatch(MethodArgumentTypeMismatchException ex) {
        boolean isActivityEndpoint = isGetActivityMethod(ex.getParameter());
        if (isActivityEndpoint && "cursor".equals(ex.getName())) {
            return ResponseEntity.badRequest()
                    .body(localizedError(ScheduleFeedErrorCode.INVALID_CURSOR));
        }
        if (isActivityEndpoint && "limit".equals(ex.getName())) {
            return ResponseEntity.badRequest()
                    .body(localizedError(ScheduleFeedErrorCode.INVALID_LIMIT));
        }
        // 他パラメータ・他エンドポイントは共通の型変換エラーとして扱う（握りつぶさず 400 で返す）。
        return ResponseEntity.badRequest()
                .body(localizedError(CommonErrorCode.COMMON_001));
    }

    /** 現在のリクエストの言語で message を解決した {@link ErrorResponse}（{@code GlobalExceptionHandler} と同じ規則）。 */
    private ErrorResponse localizedError(ErrorCode errorCode) {
        if (messageSource == null) {
            return ErrorResponse.of(errorCode);
        }
        return new ErrorResponse(new ErrorResponse.ErrorDetail(
                errorCode.getCode(), new ErrorMessageResolver(messageSource).resolve(errorCode), java.util.List.of()));
    }

    /**
     * 型変換に失敗したパラメータの発生元が {@link #getActivity} かどうかを判定する。
     *
     * <p>{@link MethodParameter#getMethod()} が返す {@link Method} オブジェクトをリフレクションで
     * 取得した {@code getActivity} の {@link Method} と同一性比較する。メソッド名の文字列直書きは
     * このヘルパー1箇所に閉じ込め、リフレクション自体が失敗した場合は保守的に false（＝共通
     * COMMON_001 側）へフォールバックする。</p>
     */
    private boolean isGetActivityMethod(MethodParameter parameter) {
        Method method = parameter.getMethod();
        if (method == null) {
            return false;
        }
        try {
            Method getActivityMethod = DashboardController.class.getDeclaredMethod(
                    "getActivity", Long.class, Integer.class);
            return method.equals(getActivityMethod);
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /**
     * 個人カレンダーサマリー。
     */
    @SelfScopedEndpoint("scheduleRepository.findByUserIdAndStartAtBetweenOrderByStartAtAsc の検索条件が"
            + "SecurityUtils.getCurrentUserId() の userId のみで、リクエストは他ユーザーの識別子を"
            + "受け取らない（DashboardController.java:400-402）")
    @GetMapping("/calendar")
    @Operation(summary = "個人カレンダーサマリー", description = "個人スケジュール + 所属チームの公開イベントを集約")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getCalendar(
            @RequestParam(required = false) String month) {
        Long userId = SecurityUtils.getCurrentUserId();

        LocalDateTime todayStart = LocalDate.now(TimezoneContextHolder.get()).atStartOfDay();
        LocalDateTime todayEnd = LocalDate.now(TimezoneContextHolder.get()).atTime(LocalTime.MAX);
        LocalDateTime weekEnd = todayStart.plusDays(7);
        LocalDateTime monthEnd = todayStart.plusMonths(1);

        // F00 認可基盤連携（CMP-017b 第五隊）: today ⊂ week ⊂ month の入れ子期間を
        // 個別に 6 クエリ（personal 3 本 + team 3 本）発行していたのを、
        // 最広範囲（todayStart〜monthEnd）を personal 1 本 + team 1 本の計 2 本で取得し、
        // アプリ層で今日/週/月を集計する方式へ変更（AC-24）。
        // 個人スケジュールは本人所有のため常に可視。チーム予定のみ filterAccessible で
        // min_view_role 等の可視性判定を通す（従来はここが未判定で漏洩していた）。
        List<ScheduleEntity> personalSchedules = scheduleRepository
                .findByUserIdAndStartAtBetweenOrderByStartAtAsc(userId, todayStart, monthEnd);

        // CMP-027: user_roles ∪ memberships の在籍チーム ID（素メンバー/応援者を取りこぼさない）
        List<Long> teamIds = membershipScopeQueryService.findActiveTeamIds(userId);
        List<ScheduleEntity> teamSchedules = teamIds.isEmpty()
                ? List.of()
                : scheduleRepository.findByTeamIdInAndStartAtBetween(teamIds, todayStart, monthEnd);
        Set<Long> visibleTeamIds = teamSchedules.isEmpty()
                ? Set.of()
                : contentVisibilityChecker.filterAccessible(
                        ReferenceType.SCHEDULE,
                        teamSchedules.stream().map(ScheduleEntity::getId).toList(),
                        userId);

        List<ScheduleEntity> allSchedules = new ArrayList<>(personalSchedules);
        teamSchedules.stream().filter(s -> visibleTeamIds.contains(s.getId())).forEach(allSchedules::add);

        long eventsToday = 0;
        long eventsThisWeek = 0;
        long eventsThisMonth = 0;
        for (ScheduleEntity s : allSchedules) {
            LocalDateTime startAt = s.getStartAt();
            if (startAt == null) {
                continue;
            }
            eventsThisMonth++;
            if (!startAt.isAfter(weekEnd)) {
                eventsThisWeek++;
            }
            if (!startAt.isAfter(todayEnd)) {
                eventsToday++;
            }
        }

        return ResponseEntity.ok(ApiResponse.of(Map.of(
                "events_today", eventsToday,
                "events_this_week", eventsThisWeek,
                "events_this_month", eventsThisMonth,
                "days_with_events", List.of()
        )));
    }

    /**
     * パフォーマンスサマリー。
     */
    // 認可根治戦役 Wave4 ロットD: 本エンドポイントは Controller / Service にコード上の認可判定を
    // 持たないが、SecurityConfig のパス単位宣言的認可（deny-by-default の anyRequest().authenticated()）
    // でログイン済みユーザーにのみ到達が強制されている。
    // 根拠: SecurityConfig の .anyRequest().authenticated()
    // 現状は静的な空配列のみを返すスタブ実装で、データ取得処理（リポジトリ・他ドメイン Service 呼び出し）
    // 自体が存在しないため authenticated() のみで安全に成立する（認証済みなら誰が呼んでも同一の空応答）。
    // 【重要・将来の実装者への歯止め】パフォーマンス管理モジュールと連携してユーザー固有データを
    // 返すよう実装した瞬間、この根拠は失効する。実データ取得を実装する際は、本注釈をそのまま残さず
    // 認可の要否（所属チーム/組織のスコープ検証等）を必ず再検討すること。
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/performance")
    @Operation(summary = "パフォーマンスサマリー", description = "所属チーム/組織ごとの個人パフォーマンス概要")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getPerformance() {
        // パフォーマンス管理モジュール実装完了後にデータ取得を連携予定
        return ResponseEntity.ok(ApiResponse.of(Map.of("teams", List.of())));
    }

    /**
     * チャットハブデータ取得。
     */
    @SelfScopedEndpoint("chatHubService.getChatHub の検索キーが SecurityUtils.getCurrentUserId() の"
            + "userId のみで、リクエストは他ユーザーの識別子を受け取らない（DashboardController.java:437）")
    @GetMapping("/chat-hub")
    @Operation(summary = "チャットハブ", description = "グループチャンネル・DM・フォルダ別連絡先の一覧を返す")
    public ResponseEntity<ApiResponse<ChatHubResponse>> getChatHub() {
        Long userId = SecurityUtils.getCurrentUserId();
        ChatHubResponse response = chatHubService.getChatHub(userId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    // ============================================
    // チーム・組織ダッシュボード
    // ============================================

    /**
     * チームダッシュボード一括取得。
     */
    @GetMapping("/team/{teamPublicId}")
    @Operation(summary = "チームダッシュボード一括取得", description = "チーム全体の活動状況・お知らせ・イベント等を一括取得")
    public ResponseEntity<ApiResponse<TeamDashboardResponse>> getTeamDashboard(
            @PathVariable String teamPublicId,
            @Parameter(description = "統計期間（TODAY / WEEK / MONTH）") @RequestParam(defaultValue = "WEEK") String statsPeriod) {
        Long teamId = teamService.resolveTeamId(teamPublicId);
        Long userId = SecurityUtils.getCurrentUserId();
        TeamDashboardResponse response = dashboardService.getTeamDashboard(userId, teamId, statsPeriod);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 組織ダッシュボード一括取得。
     */
    @GetMapping("/organization/{orgPublicId}")
    @Operation(summary = "組織ダッシュボード一括取得", description = "傘下チーム一覧・組織全体の統計等を一括取得")
    public ResponseEntity<ApiResponse<OrgDashboardResponse>> getOrgDashboard(
            @PathVariable String orgPublicId,
            @Parameter(description = "統計期間（TODAY / WEEK / MONTH）") @RequestParam(defaultValue = "WEEK") String statsPeriod) {
        Long orgId = organizationService.resolveOrgId(orgPublicId);
        Long userId = SecurityUtils.getCurrentUserId();
        OrgDashboardResponse response = dashboardService.getOrgDashboard(userId, orgId, statsPeriod);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * F22.1 第二波: チームの統合「要対応」集計を取得する（第 2 段階・遅延取得）。
     *
     * <p>回覧板（未確認）/アンケート（未回答）/出欠（未回答）を 1 つに集約して返す。
     * 認可は所属検証（{@code checkMembership}）を {@link com.mannschaft.app.dashboard.service.ScopeActionRequiredFacade}
     * 内で通したうえで、各ドメイン Service が per-scope 認可を再適用する（集計バイパス禁止）。
     * GET 読み取りのため監査ログ対象外（02 §6）。</p>
     */
    @GetMapping("/team/{teamPublicId}/action-required")
    @Operation(summary = "チーム統合「要対応」集計",
            description = "回覧板/アンケート/出欠の未対応を集約。横スワイプ・ダッシュボードのビューポート進入時に遅延取得")
    public ResponseEntity<ApiResponse<com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse>>
            getTeamActionRequired(@PathVariable String teamPublicId) {
        Long teamId = teamService.resolveTeamId(teamPublicId);
        Long userId = SecurityUtils.getCurrentUserId();
        com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse response =
                scopeActionRequiredFacade.getActionRequired(userId, "TEAM", teamId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * F22.1 第二波: 組織の統合「要対応」集計を取得する（第 2 段階・遅延取得）。
     * 仕様は {@link #getTeamActionRequired} の組織版。
     */
    @GetMapping("/organization/{orgPublicId}/action-required")
    @Operation(summary = "組織統合「要対応」集計",
            description = "回覧板/アンケート/出欠の未対応を集約（組織スコープ）")
    public ResponseEntity<ApiResponse<com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse>>
            getOrgActionRequired(@PathVariable String orgPublicId) {
        Long orgId = organizationService.resolveOrgId(orgPublicId);
        Long userId = SecurityUtils.getCurrentUserId();
        com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse response =
                scopeActionRequiredFacade.getActionRequired(userId, "ORGANIZATION", orgId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    // ============================================
    // ウィジェット設定
    // ============================================

    /**
     * ウィジェット設定一覧を取得する。
     */
    @GetMapping("/widgets")
    @Operation(summary = "ウィジェット設定一覧", description = "指定スコープのウィジェット設定一覧を取得する")
    public ResponseEntity<ApiResponse<List<WidgetSettingResponse>>> getWidgetSettings(
            @RequestParam String scopeType,
            @RequestParam(required = false) String scopeId) {
        Long userId = SecurityUtils.getCurrentUserId();
        ScopeType parsed = widgetService.parseScopeType(scopeType);
        Long resolvedScopeId = widgetService.resolveScopeId(parsed, scopeId);
        // 個人スコープには「メンバーシップ上の管理者ロール」の概念が無く、
        // AccessControlService（membership.ScopeType を利用）に PERSONAL を渡すと
        // IllegalArgumentException が発生して500になる。
        // ドメイン的に正しい短絡として個人スコープでは isAdmin=false で確定させ、
        // accessControlService.isAdminOrAbove を呼ばない。
        boolean isAdmin = parsed != ScopeType.PERSONAL
                && accessControlService.isAdminOrAbove(userId, resolvedScopeId, parsed.name());
        List<WidgetSettingResponse> response = widgetService.getWidgetSettings(userId, parsed, resolvedScopeId, isAdmin);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * ウィジェット設定を一括更新する（UPSERT）。
     */
    @PutMapping("/widgets")
    @Operation(summary = "ウィジェット設定一括更新", description = "ウィジェットの表示/非表示・並び順を一括更新する")
    public ResponseEntity<ApiResponse<List<WidgetSettingResponse>>> updateWidgetSettings(
            @Valid @RequestBody UpdateWidgetSettingsRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        List<WidgetSettingResponse> response = widgetService.updateWidgetSettings(userId, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * ウィジェット設定をリセットする。
     */
    // 認可根治戦役 Wave4 ロットD: scopeId はリクエストから受け取るが、
    // widgetService.resetWidgetSettings が呼ぶ
    // widgetSettingRepository.deleteByUserIdAndScopeTypeAndScopeId は
    // userId を必須条件として含む複合キー検索であり、削除対象は常に
    // 「呼び出しユーザー自身のウィジェット設定行」に限定される（DashboardWidgetService.java:236-238）。
    // scopeId に他ユーザーが所属しないチーム/組織のIDを渡しても、当該ユーザー自身の設定行が
    // 存在しなければ 0 件削除で無害。他ユーザーの設定行には userId 不一致のため到達しない。
    @SelfScopedEndpoint("削除対象が (SecurityUtils.getCurrentUserId(), scopeType, scopeId) の複合キーで"
            + "userId を必須条件に含むため、常に呼び出しユーザー自身のウィジェット設定行しか削除できない"
            + "（DashboardWidgetService#resetWidgetSettings, DashboardWidgetService.java:236-238）")
    @DeleteMapping("/widgets")
    @Operation(summary = "ウィジェット設定リセット", description = "指定スコープの全設定を削除しデフォルトに復帰する")
    public ResponseEntity<Void> resetWidgetSettings(
            @RequestParam String scopeType,
            @RequestParam(required = false) String scopeId) {
        Long userId = SecurityUtils.getCurrentUserId();
        ScopeType parsed = widgetService.parseScopeType(scopeType);
        Long resolvedScopeId = widgetService.resolveScopeId(parsed, scopeId);
        widgetService.resetWidgetSettings(userId, parsed, resolvedScopeId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 個人予定をMap表現に変換する。
     */
    private Map<String, Object> toScheduleMapPersonal(ScheduleEntity entity) {
        Map<String, Object> map = toScheduleBaseMap(entity);
        map.put("scope_type", "PERSONAL");
        map.put("scope_name", null);
        map.put("scope_icon_url", null);
        return map;
    }

    /**
     * チーム・組織の予定（schedule ドメインの表示用の値）を統合予定 Map に変換する。
     * キー構成は個人予定（{@link #toScheduleBaseMap}）と同一で、スコープ種別・名前・アイコンを付与する。
     */
    private Map<String, Object> toScopeScheduleMap(ScopeScheduleView view, String scopeType,
                                                   String scopeName, String scopeIconUrl) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", view.id());
        // 司令塔第二弾（ADHD-UX戦役第四陣）: kind でイベント/シフト/予約を区別する（AC-B2-1）。
        map.put("kind", "EVENT");
        map.put("title", view.title());
        // 壁時計の日付・時刻から、予定 Entity と同じ LocalDateTime を復元する（修正前と同じ値・型）
        map.put("start_at", view.startDate() != null ? LocalDateTime.of(view.startDate(), view.startTime()) : null);
        map.put("end_at", view.endDate() != null ? LocalDateTime.of(view.endDate(), view.endTime()) : null);
        map.put("location", view.location());
        map.put("all_day", view.allDay());
        map.put("scope_type", scopeType);
        map.put("scope_name", scopeName);
        map.put("scope_icon_url", scopeIconUrl);
        return map;
    }

    /**
     * スケジュールエンティティの共通フィールドをMapに変換する。
     */
    private Map<String, Object> toScheduleBaseMap(ScheduleEntity entity) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", entity.getId());
        // 司令塔第二弾（ADHD-UX戦役第四陣）: kind でイベント/シフト/予約を区別する（AC-B2-1）。
        map.put("kind", "EVENT");
        map.put("title", entity.getTitle());
        map.put("start_at", entity.getStartAt());
        map.put("end_at", entity.getEndAt());
        map.put("location", entity.getLocation());
        map.put("all_day", entity.getAllDay());
        return map;
    }

    /**
     * シフト枠（本人が割り当てられているもの・公開済みシフト表のみ）を統合予定 Map に変換する。
     *
     * <p>CMP-260908-2117: 入力が {@code shift_assignments} の行から
     * {@link ShiftSlotRepository#findUpcomingAssignedByUserIdBetween} の枠エンティティに変わった。
     * {@code id} は枠 ID（旧: 割当履歴行の ID）。</p>
     */
    private Map<String, Object> toShiftMap(
            UpcomingAssignedSlotResponse slot, Map<Long, TeamEntity> teamMap) {
        Long id = slot.getSlotId();
        String title = slot.getScheduleTitle();
        LocalDate slotDate = slot.getSlotDate();
        LocalTime startTime = slot.getStartTime();
        LocalTime endTime = slot.getEndTime();
        Long teamId = slot.getTeamId();

        Map<String, Object> map = new HashMap<>();
        map.put("id", id);
        map.put("kind", "SHIFT");
        map.put("title", title);
        map.put("start_at", LocalDateTime.of(slotDate, startTime));
        map.put("end_at", buildEndAt(slotDate, startTime, endTime));
        map.put("location", null);
        map.put("all_day", false);
        map.put("scope_type", "TEAM");
        TeamEntity team = teamMap.get(teamId);
        map.put("scope_name", team != null ? team.getName() : null);
        map.put("scope_icon_url", team != null ? team.getIconUrl() : null);
        return map;
    }

    /**
     * 予約（本人分・CONFIRMED・代表行）を統合予定Mapに変換する。
     *
     * <p>row = {@code [id, slotTitle, slotDate, startTime, endTime, teamId]}
     * （{@link ReservationRepository#findUpcomingByUserIdBetween} の返却形）。</p>
     */
    private Map<String, Object> toReservationMap(Object[] row, Map<Long, TeamEntity> teamMap) {
        Long id = (Long) row[0];
        String title = (String) row[1];
        LocalDate slotDate = (LocalDate) row[2];
        LocalTime startTime = (LocalTime) row[3];
        LocalTime endTime = (LocalTime) row[4];
        Long teamId = (Long) row[5];

        Map<String, Object> map = new HashMap<>();
        map.put("id", id);
        map.put("kind", "RESERVATION");
        map.put("title", title != null ? title : "");
        map.put("start_at", LocalDateTime.of(slotDate, startTime));
        map.put("end_at", buildEndAt(slotDate, startTime, endTime));
        map.put("location", null);
        map.put("all_day", false);
        map.put("scope_type", "TEAM");
        TeamEntity team = teamMap.get(teamId);
        map.put("scope_name", team != null ? team.getName() : null);
        map.put("scope_icon_url", team != null ? team.getIconUrl() : null);
        return map;
    }

    /**
     * 終了日時を組み立てる。終了時刻が開始時刻より前（日跨ぎシフト・深夜営業予約）の場合は
     * 翌日扱いにする。
     */
    private LocalDateTime buildEndAt(LocalDate slotDate, LocalTime startTime, LocalTime endTime) {
        LocalDate endDate = endTime.isBefore(startTime) ? slotDate.plusDays(1) : slotDate;
        return LocalDateTime.of(endDate, endTime);
    }
}
