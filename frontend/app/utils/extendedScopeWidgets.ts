import { defineAsyncComponent, type Component } from 'vue'

/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: 範囲外の機能に属するダッシュボードウィジェットの部品表。
 *
 * 範囲外が閉じている間、BE はこれらのウィジェットをウィジェット一覧（`GET /api/v1/dashboard/widgets`）から外す
 * （`WidgetKey#isExtendedScope`）。FE は BE が一覧に載せたウィジェットだけを描画する（`useDashboardWidgets`）。
 * 加えて、範囲外ウィジェットの部品はここで遅延読み込みにまとめ、ダッシュボード（範囲内の画面）から静的に参照しない。
 * 閉鎖中は部品を読み込みすらせず、範囲外の API を一切呼ばない。
 *
 * 描画は `components/dashboard/DashboardExtendedScopeWidget.vue` を通す。範囲内画面からこれらの部品をタグや
 * 静的 import で直接参照することは `tests/unit/dashboard/extended-scope-widgets.spec.ts` が拒否する。
 * 抽出スクリプト（`docs/features/early_release/scripts/extract_screen_api_deps.py`）は本表を
 * 「BE のウィジェット一覧に従い閉鎖中は描画しない部品」として読み、`inventory.md` (f) 節に別掲する。
 *
 * キーは FE のウィジェットキー（ケバブ）。BE キーとの対応は `WidgetKeyMap`（useDashboardWidgets.ts）。
 */
export const EXTENDED_SCOPE_WIDGET_COMPONENTS: Readonly<Record<string, Component>> = {
  // --- 個人 ---
  'timetable-today': defineAsyncComponent(() => import('~/components/dashboard/DashboardTimetableTodayWidget.vue')),
  'event-dismissal-reminder': defineAsyncComponent(() => import('~/components/widgets/WidgetEventDismissalReminder.vue')),
  'dinosaur-ranch': defineAsyncComponent(() => import('~/components/widgets/WidgetRanch.vue')),
  'return-stay-plan': defineAsyncComponent(() => import('~/components/dashboard/WidgetReturnStayPlan.vue')),
  'reflection-today': defineAsyncComponent(() => import('~/components/widgets/WidgetReflectionToday.vue')),
  favorites: defineAsyncComponent(() => import('~/components/widgets/WidgetFavorites.vue')),
  'recruitment-feed': defineAsyncComponent(() => import('~/components/widgets/WidgetRecruitmentFeed.vue')),
  'my-recruitments': defineAsyncComponent(() => import('~/components/widgets/WidgetMyRecruitments.vue')),
  'my-corkboard': defineAsyncComponent(() => import('~/components/widgets/WidgetMyCorkboard.vue')),
  'village-lobby-digest': defineAsyncComponent(() => import('~/components/widgets/WidgetVillageLobbyDigest.vue')),
  // --- チーム・組織 ---
  'team-standings-record': defineAsyncComponent(() => import('~/components/widgets/WidgetTeamTournamentRecord.vue')),
  'team-division-standings': defineAsyncComponent(() => import('~/components/widgets/WidgetTeamDivisionStandings.vue')),
  'org-tournament-summary': defineAsyncComponent(() => import('~/components/widgets/WidgetOrgTournamentSummary.vue')),
  'team-match-summary': defineAsyncComponent(() => import('~/components/widgets/WidgetTeamMatchSummary.vue')),
}

/**
 * 管理者レンズ（`DashboardAdminWidgetGrid`）の範囲外カードの部品表。キーは BE の `WidgetKey`（管理者レンズは
 * FE のウィジェットキーを持たないため BE キーで引く）。範囲外が閉じている間、BE はこれらのキーをウィジェット一覧
 * （`GET /api/v1/dashboard/widgets`）から外し、単品 API は 403 `FEATURE_GATE_001` を返す。レンズは一覧に載った
 * キーだけを `DashboardExtendedScopeWidget` 経由で描画する（`useAdminLensWidgetAvailability`）。
 * 支払・通報は対応する BE キーが無かったため、陣 A3-3 で `ADMIN_ORG_PAYMENTS` / `ADMIN_*_REPORTS` を足した。
 */
export const EXTENDED_SCOPE_ADMIN_WIDGET_COMPONENTS: Readonly<Record<string, Component>> = {
  ADMIN_ORG_PAYMENTS: defineAsyncComponent(() => import('~/components/dashboard/DashboardAdminPaymentsWidget.vue')),
  ADMIN_TEAM_REPORTS: defineAsyncComponent(() => import('~/components/dashboard/DashboardAdminReportsWidget.vue')),
  ADMIN_ORG_REPORTS: defineAsyncComponent(() => import('~/components/dashboard/DashboardAdminReportsWidget.vue')),
  ADMIN_TEAM_RESERVATIONS: defineAsyncComponent(() => import('~/components/dashboard/DashboardAdminReservationSummaryWidget.vue')),
  ADMIN_TEAM_BUDGET: defineAsyncComponent(() => import('~/components/dashboard/DashboardAdminBudgetWidget.vue')),
  ADMIN_ORG_BUDGET: defineAsyncComponent(() => import('~/components/dashboard/DashboardAdminBudgetWidget.vue')),
}

/**
 * 公開・ソーシャルプロフィールの通報部品。各画面は useExtendedScopeOpen が開のときだけ描画する。
 * ダッシュボードとは異なり、描画の可否は BE のウィジェット一覧ではなく閉鎖フラグで判定する。
 */
export const EXTENDED_SCOPE_PROFILE_COMPONENTS = {
  'person-report-dialog': defineAsyncComponent(() => import('~/components/person-report/PersonReportDialog.vue')),
}

/** 範囲外の機能に属するウィジェットか（FE のウィジェットキー）。 */
export function isExtendedScopeWidget(widgetKey: string): boolean {
  return Object.hasOwn(EXTENDED_SCOPE_WIDGET_COMPONENTS, widgetKey)
}

/**
 * 範囲外ウィジェットの部品（遅延読み込み）。FE のウィジェットキー、または管理者レンズの BE キーで引く。
 * 範囲内のキーは undefined。
 */
export function extendedScopeWidgetComponent(widgetKey: string): Component | undefined {
  if (isExtendedScopeWidget(widgetKey)) return EXTENDED_SCOPE_WIDGET_COMPONENTS[widgetKey]
  return Object.hasOwn(EXTENDED_SCOPE_ADMIN_WIDGET_COMPONENTS, widgetKey)
    ? EXTENDED_SCOPE_ADMIN_WIDGET_COMPONENTS[widgetKey]
    : undefined
}
