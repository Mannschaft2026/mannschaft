package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.dashboard.DashboardErrorCode;
import com.mannschaft.app.dashboard.DashboardMapper;
import com.mannschaft.app.dashboard.ScopeType;
import com.mannschaft.app.dashboard.WidgetKey;
import com.mannschaft.app.dashboard.dto.UpdateWidgetSettingsRequest;
import com.mannschaft.app.dashboard.dto.WidgetSettingResponse;
import com.mannschaft.app.dashboard.entity.DashboardWidgetSettingEntity;
import com.mannschaft.app.dashboard.repository.DashboardWidgetSettingRepository;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.template.service.ModuleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * ダッシュボードウィジェット設定の管理サービス。
 * ウィジェットの表示/非表示・並び順のCRUDを担当する。
 * レコードが存在しないウィジェットはデフォルト表示として扱い、PUT実行時にUPSERTする遅延作成方式。
 *
 * <p>先行リリース（戦役 CMP-261201-2347 陣 A3-3）: 範囲外が閉じている間、範囲外の機能のウィジェット
 * （{@link WidgetKey#isExtendedScope()}）は一覧から外し、更新・リセットでも保存値に触れない（開けると保存値のまま復活）。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class DashboardWidgetService {

    private final DashboardWidgetSettingRepository widgetSettingRepository;
    private final DashboardMapper dashboardMapper;
    private final AccessControlService accessControlService;
    private final ModuleService moduleService;
    /** slug → 数値ID 解決に使用（クロスドメインだが Service メソッド経由のため許容。Entity 直接参照はしない）。 */
    private final TeamService teamService;
    private final OrganizationService organizationService;
    /** 範囲外の開閉（閉鎖中は範囲外ウィジェットを出さない・保存値に触れない）。 */
    private final ExtendedScopeGate extendedScopeGate;

    /** ウィジェット名のマッピング（将来的にはi18n対応） */
    private static final Map<String, String> WIDGET_NAMES = Map.ofEntries(
            Map.entry("NOTICES", "お知らせ"),
            Map.entry("PLATFORM_ANNOUNCEMENTS", "運営からのお知らせ"),
            Map.entry("UPCOMING_EVENTS", "直近イベント"),
            Map.entry("MY_POSTS", "自分の投稿一覧"),
            Map.entry("UNREAD_THREADS", "未読スレッド"),
            Map.entry("RECENT_ACTIVITY", "最近のアクティビティ"),
            Map.entry("PERFORMANCE_SUMMARY", "パフォーマンスサマリー"),
            Map.entry("PERSONAL_CALENDAR", "個人カレンダー"),
            Map.entry("PERSONAL_TODO", "個人TODO"),
            Map.entry("PERSONAL_PROJECT_PROGRESS", "プロジェクト進捗"),
            Map.entry("CHAT_HUB", "チャットハブ"),
            Map.entry("BILLING_PERSONAL", "課金サマリー（個人）"),
            Map.entry("TIMETABLE_TODAY", "今日の時間割"),
            Map.entry("TIMETABLE_NOTES", "今日のメモ"),
            Map.entry("MY_CORKBOARD", "マイコルクボード"),
            // 対象3-A: 個人ダッシュボード DashboardPersonalPanel.vue の並び替え対象ウィジェット対応キー
            Map.entry("PERSONAL_EVENT_DISMISSAL_REMINDER", "イベント解散通知リマインダー"),
            Map.entry("PERSONAL_WEATHER", "天気"),
            Map.entry("PERSONAL_TODO_COUNTDOWN", "TODOカウントダウン"),
            Map.entry("PERSONAL_REFLECTION_TODAY", "今日のふりかえり"),
            Map.entry("PERSONAL_TEAM_ANNOUNCEMENTS", "チームのお知らせ"),
            Map.entry("PERSONAL_ORG_ANNOUNCEMENTS", "組織のお知らせ"),
            Map.entry("PERSONAL_BLOG", "ブログ"),
            Map.entry("PERSONAL_MY_TEAMS", "参加チーム"),
            Map.entry("PERSONAL_MY_ORGANIZATIONS", "参加組織"),
            Map.entry("PERSONAL_FAVORITES", "お気に入り"),
            Map.entry("RETURN_STAY_PLAN", "帰省・滞在予定"),
            Map.entry("RECRUITMENT_FEED", "新着募集"),
            Map.entry("MY_RECRUITMENTS", "参加予定"),
            Map.entry("VILLAGE_LOBBY_DIGEST", "井戸端ダイジェスト"),
            Map.entry("PERSONAL_DINOSAUR_RANCH", "恐竜の部屋"),
            Map.entry("PERSONAL_EFFORT", "頑張り記録"),
            Map.entry("TEAM_NOTICES", "チームお知らせ"),
            Map.entry("TEAM_UPCOMING_EVENTS", "直近イベント"),
            Map.entry("TEAM_TODO", "チームTODO"),
            Map.entry("TEAM_PROJECT_PROGRESS", "プロジェクト進捗"),
            Map.entry("TEAM_ACTIVITY", "チーム活動サマリー"),
            Map.entry("TEAM_LATEST_POSTS", "最新投稿"),
            Map.entry("TEAM_UNREAD_THREADS", "未読スレッド数"),
            Map.entry("TEAM_MEMBER_ATTENDANCE", "メンバー出欠状況"),
            Map.entry("TEAM_TOURNAMENT_RECORD", "大会成績"),
            Map.entry("TEAM_DIVISION_STANDINGS", "順位表"),
            Map.entry("TEAM_MATCH_SUMMARY", "試合サマリ"),
            Map.entry("TEAM_BILLING", "課金サマリー"),
            Map.entry("TEAM_PAGE_VIEWS", "アクセス解析"),
            // 対象2: FE チームウィジェット対応の追加キー
            Map.entry("TEAM_MEMBERS", "メンバー"),
            Map.entry("TEAM_GALLERY", "ギャラリー"),
            Map.entry("TEAM_CIRCULATION", "回覧板"),
            Map.entry("TEAM_SURVEYS", "アンケート"),
            Map.entry("TEAM_SURVEY_RESULTS", "アンケート結果"),
            Map.entry("TEAM_BLOG", "ブログ"),
            Map.entry("TEAM_SCHEDULE_CALENDAR", "カレンダー"),
            Map.entry("TEAM_MEMBER_INFO", "メンバー情報"),
            Map.entry("ORG_TEAM_LIST", "傘下チーム一覧"),
            Map.entry("ORG_NOTICES", "組織お知らせ"),
            Map.entry("ORG_TODO", "組織TODO"),
            Map.entry("ORG_PROJECT_PROGRESS", "プロジェクト進捗"),
            Map.entry("ORG_STATS", "組織統計サマリー"),
            Map.entry("ORG_TOURNAMENT_SUMMARY", "主催大会サマリ"),
            Map.entry("ORG_BILLING", "課金サマリー"),
            // 対象2: FE 組織ウィジェット対応の追加キー
            Map.entry("ORG_UPCOMING_EVENTS", "今後の予定"),
            Map.entry("ORG_LATEST_POSTS", "タイムライン"),
            Map.entry("ORG_BLOG", "ブログ"),
            Map.entry("ORG_UNREAD_THREADS", "未読スレッド数"),
            Map.entry("ORG_SCHEDULE_CALENDAR", "カレンダー"),
            Map.entry("ORG_MEMBERS", "メンバー"),
            Map.entry("ORG_ACTIVITY", "活動記録"),
            Map.entry("ORG_GALLERY", "ギャラリー"),
            Map.entry("ORG_CIRCULATION", "回覧板"),
            Map.entry("ORG_SURVEYS", "アンケート"),
            Map.entry("ORG_SURVEY_RESULTS", "アンケート結果"),
            Map.entry("ORG_MEMBER_ATTENDANCE", "出席確認状況")
    );

    /**
     * 指定スコープのウィジェット設定一覧を取得する。
     * レコードが存在しないウィジェットはデフォルト値で補完する。
     * ロール制限ウィジェットは isAdmin=false のユーザーには返却しない。
     *
     * @param userId    ユーザーID
     * @param scopeType スコープ種別
     * @param scopeId   スコープID（PERSONALの場合は0）
     * @param isAdmin   ADMIN/DEPUTY_ADMIN かどうか
     */
    public List<WidgetSettingResponse> getWidgetSettings(Long userId, ScopeType scopeType, Long scopeId, boolean isAdmin) {
        List<DashboardWidgetSettingEntity> saved =
                widgetSettingRepository.findByUserIdAndScopeTypeAndScopeIdOrderBySortOrder(userId, scopeType, scopeId);

        Map<String, DashboardWidgetSettingEntity> savedMap = saved.stream()
                .collect(Collectors.toMap(DashboardWidgetSettingEntity::getWidgetKey, e -> e));

        List<WidgetKey> scopeWidgets = WidgetKey.forScope(scopeType);
        List<WidgetSettingResponse> result = new ArrayList<>();
        boolean extendedScopeOpen = extendedScopeGate.isOpen();

        for (WidgetKey wk : scopeWidgets) {
            // 範囲外が閉じている間、範囲外の機能のウィジェットは一覧に出さない（陣 A3-3）
            if (!wk.isAvailable(extendedScopeOpen)) {
                continue;
            }
            // ロール制限ウィジェットは権限なしユーザーに返却しない
            if (wk.isRoleRestricted() && !isAdmin) {
                continue;
            }

            String name = WIDGET_NAMES.getOrDefault(wk.name(), wk.name());

            // モジュール有効/無効判定: F01.3テンプレートモジュールシステムと連携
            boolean moduleEnabled = true;
            String disabledReason = null;
            String requiredSlug = wk.getRequiredModuleSlug();
            if (requiredSlug != null && scopeId != null && scopeId > 0) {
                moduleEnabled = moduleService.isModuleEnabledForTeam(requiredSlug, scopeId);
                if (!moduleEnabled) {
                    disabledReason = moduleService.getModuleDisabledReason(requiredSlug, scopeId);
                }
            }

            DashboardWidgetSettingEntity entity = savedMap.get(wk.name());
            if (entity != null) {
                result.add(dashboardMapper.toWidgetSettingResponse(entity, name, moduleEnabled, disabledReason));
            } else {
                result.add(dashboardMapper.toDefaultWidgetSettingResponse(wk, name, moduleEnabled, disabledReason));
            }
        }

        return result;
    }

    /**
     * ウィジェット設定を一括更新する（UPSERT）。
     * リクエストに含まれないウィジェットの設定は変更しない（差分更新）。
     */
    @Transactional
    public List<WidgetSettingResponse> updateWidgetSettings(Long userId, UpdateWidgetSettingsRequest request) {
        ScopeType scopeType = parseScopeType(request.getScopeType());
        Long scopeId = resolveScopeId(scopeType, request.getScopeId());
        // scopeId 以降は解決済みの数値 ID（slug ではない）。
        // accessControlService.isAdminOrAbove / repository 検索には数値 ID を渡す。
        boolean extendedScopeOpen = extendedScopeGate.isOpen();

        for (UpdateWidgetSettingsRequest.WidgetSettingItem item : request.getWidgets()) {
            validateWidgetKey(item.getWidgetKey(), scopeType);
            if (item.getSortOrder() < 0) {
                throw new BusinessException(DashboardErrorCode.DASHBOARD_015);
            }

            WidgetKey wk;
            try {
                wk = WidgetKey.valueOf(item.getWidgetKey());
            } catch (IllegalArgumentException e) {
                // ロール制限ウィジェットを権限なしユーザーが送信した場合は無視
                continue;
            }

            // 範囲外が閉じている間、範囲外の機能のウィジェットは更新しない（保存値を残し、開けたときに復活させる。陣 A3-3）
            if (!wk.isAvailable(extendedScopeOpen)) {
                continue;
            }

            // ロール制限ウィジェットはADMIN/DEPUTY_ADMIN以外は無視。
            // 個人スコープにはメンバーシップ上の管理者ロール概念が無く、
            // PERSONAL を membership.ScopeType.valueOf に渡すと例外になるため短絡で skip。
            // （個人スコープには role-restricted ウィジェットは定義されていないため影響なし）
            if (wk.isRoleRestricted()
                    && (scopeType == ScopeType.PERSONAL
                            || !accessControlService.isAdminOrAbove(userId, scopeId, scopeType.name()))) {
                continue;
            }

            widgetSettingRepository.findByUserIdAndScopeTypeAndScopeIdAndWidgetKey(
                    userId, scopeType, scopeId, item.getWidgetKey()
            ).ifPresentOrElse(
                    existing -> {
                        existing.changeVisibility(item.getIsVisible());
                        existing.changeSortOrder(item.getSortOrder());
                    },
                    () -> {
                        DashboardWidgetSettingEntity newEntity = DashboardWidgetSettingEntity.builder()
                                .userId(userId)
                                .scopeType(scopeType)
                                .scopeId(scopeId)
                                .widgetKey(item.getWidgetKey())
                                .isVisible(item.getIsVisible())
                                .sortOrder(item.getSortOrder())
                                .build();
                        widgetSettingRepository.save(newEntity);
                    }
            );
        }

        // 個人スコープには管理者ロール概念が無いため短絡で false。
        // PERSONAL を membership.ScopeType に渡すと IllegalArgumentException になる。
        boolean isAdmin = scopeType != ScopeType.PERSONAL
                && accessControlService.isAdminOrAbove(userId, scopeId, scopeType.name());
        return getWidgetSettings(userId, scopeType, scopeId, isAdmin);
    }

    /**
     * 指定スコープのウィジェット設定を全削除しデフォルトにリセットする。
     *
     * @param scopeId 解決済みの数値スコープID（呼び出し側で {@link #resolveScopeId(ScopeType, String)} を通すこと）
     */
    @Transactional
    public void resetWidgetSettings(Long userId, ScopeType scopeType, Long scopeId) {
        if (extendedScopeGate.isOpen()) {
            widgetSettingRepository.deleteByUserIdAndScopeTypeAndScopeId(userId, scopeType, scopeId);
        } else {
            // 範囲外が閉じている間は、見えない範囲外ウィジェットの保存値を残す（開けたときに復活させる。陣 A3-3）
            List<String> extendedKeys = WidgetKey.forScope(scopeType).stream()
                    .filter(WidgetKey::isExtendedScope)
                    .map(WidgetKey::name)
                    .toList();
            if (extendedKeys.isEmpty()) {
                widgetSettingRepository.deleteByUserIdAndScopeTypeAndScopeId(userId, scopeType, scopeId);
            } else {
                widgetSettingRepository.deleteByUserIdAndScopeTypeAndScopeIdExceptWidgetKeys(
                        userId, scopeType, scopeId, extendedKeys);
            }
        }
        log.info("ウィジェット設定リセット userId={}, scopeType={}, scopeId={}", userId, scopeType, scopeId);
    }

    /**
     * スコープタイプ文字列をEnumにパースする。
     * 複数形（organizations, teams）・単数形（organization, team, personal）両対応。
     */
    public ScopeType parseScopeType(String scopeTypeStr) {
        try {
            return ScopeType.fromPathSegment(scopeTypeStr);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_014);
        }
    }

    /**
     * スコープIDを解決する。PERSONALの場合は0を返す。
     *
     * <p>TEAM/ORGANIZATION では slug 文字列（例: {@code org-000001} / {@code team-000017}）と
     * 数値文字列の両方を受け付ける（slug-or-numeric）。数値であればそのまま {@code Long} へ、
     * slug であれば {@link TeamService#resolveTeamId(String)} /
     * {@link OrganizationService#resolveOrgId(String)} 経由で数値IDへ解決する。
     * 数値ID呼び出しの後方互換を保ちつつ、FE が送る slug を受理して 400 を根治する。</p>
     *
     * @param scopeId slug もしくは数値文字列。PERSONAL の場合は無視する（null 可）。
     * @return 解決済みの数値スコープID（PERSONAL は 0）
     */
    public Long resolveScopeId(ScopeType scopeType, String scopeId) {
        if (scopeType == ScopeType.PERSONAL) {
            return 0L;
        }
        if (scopeId == null) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_014);
        }
        try {
            // 数値文字列はそのまま数値IDとして解釈する（既存の数値ID呼び出しの退行防止）。
            return Long.parseLong(scopeId);
        } catch (NumberFormatException e) {
            // 数値でない場合は slug として各ドメイン Service で解決する（解決不能時は Service が例外を投げる＝404相当）。
            return scopeType == ScopeType.TEAM
                    ? teamService.resolveTeamId(scopeId)
                    : organizationService.resolveOrgId(scopeId);
        }
    }

    /**
     * ウィジェットキーが指定スコープで有効か検証する。
     */
    private void validateWidgetKey(String widgetKeyStr, ScopeType scopeType) {
        WidgetKey wk;
        try {
            wk = WidgetKey.valueOf(widgetKeyStr);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_001);
        }

        if (wk.getScopeType() != scopeType) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_002);
        }
    }
}
