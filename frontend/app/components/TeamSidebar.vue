<script setup lang="ts">
import type { SidebarCategory, SidebarItem } from '~/types/sidebar'
import { getScopeAdminMenuItems, type ScopeAdminMenuKey } from '~/composables/useScopeAdminMenuItems'

const props = defineProps<{
  teamId: string
  teamTemplate?: string | null
  teamNumericId?: string | number | null
  memberLensActive?: boolean
  /** 枠が取得した実ロール。サポーターでは学校の出欠権限を取得しない（CMP-261226-0029）。項目の判定は BaseSidebar が自前で取るロールで行う。 */
  roleName?: string | null
}>()

const { isRouteAvailable } = useRouteAvailability()
const schoolId = computed(() => props.teamNumericId ? String(props.teamNumericId) : '')
const schoolAccess = useAttendancePermissions(schoolId)
const isSchool = computed(() => props.teamTemplate === 'SCHOOL' || props.teamTemplate === 'CLASS')
const schoolEnabled = computed(() => props.roleName !== 'SUPPORTER' && !props.memberLensActive && isSchool.value && !!schoolId.value && isRouteAvailable(`/teams/${props.teamId}/school-attendance`))
watch([schoolId, schoolEnabled], () => {
  if (schoolEnabled.value) void schoolAccess.loadPermissions()
}, { immediate: true })
const schoolCategory = computed<SidebarCategory[]>(() => {
  if (!schoolEnabled.value || !schoolAccess.ready.value) return []
  const items: SidebarCategory['items'] = []
  const item = (labelKey: string, path: string, icon: string) => ({
    labelKey, path: `school-attendance/${path}`, icon, moduleSlug: null,
    requiredRole: 'MEMBER' as const,
  })
  if (schoolAccess.canView.value) {
    items.push(item('school.attendance.dailyRollCall.title', 'daily-roll-call', 'pi pi-check-square'))
  }
  if (schoolAccess.canView.value || schoolAccess.canRecordPeriod.value) {
    items.push(item('school.attendance.period.title', 'period-attendance', 'pi pi-clock'))
  }
  if (schoolAccess.canView.value) {
    items.push(item('school.transitionAlert.title', 'transition-alerts', 'pi pi-exclamation-triangle'))
    items.push(item('school.statistics.title', 'statistics', 'pi pi-chart-bar'))
    items.push(item('school.familyNotice.title', 'notices', 'pi pi-envelope'))
  }
  return items.length ? [{ key: 'school', labelKey: 'scopeLabels.template.SCHOOL', icon: 'pi pi-building', items }] : []
})

// /admin/* の管理メニュー項目は設定ハブと共通の定義から組み立てる（CMP-260902-1016）。
// 遷移先は数値スコープ ID で動くため、所属一覧から slug で解決する（slug を scopeId に流さない）。
// /admin/* 画面は useScopeStore().current で動くため、数値 ID が確定・変化したら current をこのスコープへ揃え、
// 揃っていると確認できた間だけ /admin/* 項目を出す（AC-7。ルート同期の所属取得が失敗した後に別経路の取得が
// 成功しても、current が直前の別団体のまま /admin/* へ遷移させない）。
// 所属一覧の取得失敗は通知だけで項目を消さず、再試行できるエラーとして出す（AC-10。Codex6 P2-b）。
const { alignedNumericScopeId, loadError: adminMenuLoadError, retry: retryAdminMenu } = useSidebarAdminMenuScope('team', () => props.teamId)

const adminMenuItems = computed(() => {
  const scope = { scopeType: 'team' as const, slug: props.teamId, numericScopeId: alignedNumericScopeId.value }
  return new Map(getScopeAdminMenuItems(scope, isRouteAvailable).map(item => [item.key, item]))
})
/** 共通定義の項目（数値 ID 未確定・current 未一致の間は無い）。 */
function adminItems(...keys: ScopeAdminMenuKey[]): SidebarItem[] {
  return keys.flatMap(key => adminMenuItems.value.get(key) ?? [])
}

const categories = computed<SidebarCategory[]>(() => [
  ...schoolCategory.value,
  {
    key: 'home',
    labelKey: 'teamSidebar.category.home',
    icon: 'pi pi-home',
    items: [
      // ダッシュボードはスコープのトップへのリンク（CMP-261020-1531）。
      { labelKey: 'teamSidebar.item.dashboard', icon: 'pi pi-th-large', path: '', absolutePath: `/teams/${props.teamId}`, moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.announcements', icon: 'pi pi-megaphone', path: 'announcements', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.chat', icon: 'pi pi-comments', path: 'chat', moduleSlug: 'chat', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.bulletin', icon: 'pi pi-clipboard', path: 'bulletin', moduleSlug: 'bulletin', requiredRole: 'MEMBER' },
    ],
  },
  {
    key: 'schedule',
    labelKey: 'teamSidebar.category.schedule',
    icon: 'pi pi-calendar',
    items: [
      { labelKey: 'teamSidebar.item.schedule', icon: 'pi pi-calendar', path: 'schedule', moduleSlug: 'schedule', requiredRole: 'MEMBER' },
      // シフトは機能ゲートが閉じている間は導線を出さない（GATE_ROUTE_MAP と同じ gate_key。CMP-261014-1425）。
      { labelKey: 'teamSidebar.item.shifts', icon: 'pi pi-clock', path: 'shifts', moduleSlug: 'shift', requiredRole: 'MEMBER' },
      // 時間割は OPTIONAL モジュール（既定 OFF）。組織と同じくモジュール有効時だけ出す（CMP-261105-1507 A6）。
      { labelKey: 'teamSidebar.item.timetable', icon: 'pi pi-table', path: 'timetable', moduleSlug: 'timetable', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.duties', icon: 'pi pi-list', path: 'duties', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.annual_plan', icon: 'pi pi-calendar-plus', path: 'annual-plan', moduleSlug: null, requiredRole: 'MEMBER' },
    ],
  },
  {
    // F08.10: 試合記録・分析（試合一覧＝記録入口、チーム分析＝統計可視化）
    key: 'match',
    labelKey: 'teamSidebar.category.match',
    icon: 'pi pi-flag',
    items: [
      { labelKey: 'teamSidebar.item.matches', icon: 'pi pi-flag', path: 'matches', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.matchAnalytics', icon: 'pi pi-chart-bar', path: 'match-analytics', moduleSlug: null, requiredRole: 'MEMBER' },
    ],
  },
  {
    key: 'market',
    labelKey: 'teamSidebar.category.market',
    icon: 'pi pi-shop',
    items: [
      { labelKey: 'teamSidebar.item.market', icon: 'pi pi-shop', path: 'market', moduleSlug: null, requiredRole: 'MEMBER' },
    ],
  },
  {
    key: 'member',
    labelKey: 'teamSidebar.category.member',
    icon: 'pi pi-users',
    items: [
      { labelKey: 'teamSidebar.item.member_profiles', icon: 'pi pi-id-card', path: 'member-profiles', moduleSlug: 'member_intro', requiredRole: 'MEMBER' },
      // CMP-261012-0313: 資格画面（/teams/*/skills）は FEATURE_SKILL_RESUME_ENABLED のゲート対象。
      // ゲートが閉じている間は導線を出さない（GATE_ROUTE_MAP と同じ gate_key）。
      { labelKey: 'teamSidebar.item.skills', icon: 'pi pi-star', path: 'skills', moduleSlug: 'member_intro', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.serviceRecords', icon: 'pi pi-list', path: 'service-records', moduleSlug: 'service_record', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.circulation', icon: 'pi pi-envelope', path: 'circulation', moduleSlug: 'circular', requiredRole: 'MEMBER' },
      // クイック確認（F04.9）は日常の連絡手段として回覧板の隣に置く。
      // 既存URLと checkAdminOrAbove に合わせた権限は後方互換のため維持する。
      { labelKey: 'teamSidebar.item.confirmableNotifications', icon: 'pi pi-verified', path: 'settings/confirmable-notifications', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'confirmable-manage' },
      { labelKey: 'teamSidebar.item.safety_check', icon: 'pi pi-shield', path: 'safety', moduleSlug: 'safety_check', requiredRole: 'MEMBER', supporterAccess: true },
      // CMP-261224-1538: 組織サイドバー（orgSidebar.onboarding）と同じ条件の管理画面への入口。
      { labelKey: 'teamSidebar.item.onboarding', icon: 'pi pi-flag', path: 'onboarding', moduleSlug: null, requiredRole: 'ADMIN' },
    ],
  },
  {
    // タスク・進行系（MEMBER 以上で使う日常実務）
    key: 'ops_work',
    labelKey: 'teamSidebar.category.ops_work',
    icon: 'pi pi-briefcase',
    items: [
      { labelKey: 'teamSidebar.item.todos', icon: 'pi pi-check-square', path: 'todos', moduleSlug: 'todo', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.workflows', icon: 'pi pi-sitemap', path: 'workflows', moduleSlug: 'workflow', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.forms', icon: 'pi pi-file-edit', path: 'forms', moduleSlug: 'form', requiredRole: 'MEMBER' },
      { labelKey: 'corkboard.listTitle', icon: 'pi pi-th-large', path: 'corkboards', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.voting', icon: 'pi pi-check-square', path: 'voting', moduleSlug: 'voting', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.projects', icon: 'pi pi-folder', path: 'projects', moduleSlug: null, requiredRole: 'MEMBER' },
    ],
  },
  {
    // 運営・予算系（DEPUTY_ADMIN/ADMIN 以上の管理・カネ業務）
    key: 'ops_admin',
    labelKey: 'teamSidebar.category.ops_admin',
    icon: 'pi pi-wallet',
    items: [
      { labelKey: 'jobmatching.list.teamTitle', icon: 'pi pi-briefcase', path: 'jobs', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'jobs-manage' },
      { labelKey: 'loyalty.scan.title', icon: 'pi pi-qrcode', path: 'loyalty', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'loyalty-operate' },
      { labelKey: 'teamSidebar.item.budget', icon: 'pi pi-wallet', path: 'budget', moduleSlug: 'budget', requiredRole: 'DEPUTY_ADMIN' },
      // CMP-260907-0851: 領収書はチームスコープでも発行できる（BE ReceiptScopeType に TEAM がある）ため、
      // 組織サイドバーと同じ条件（payment モジュール有効・DEPUTY_ADMIN 以上）でチームにも導線を置く。
      // CMP-261208-1107: 領収書は ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ（発行者設定は従来どおり DEPUTY_ADMIN 以上）。
      ...adminItems('receipts'),
      ...adminItems('receipt-settings'),
      // F09.17 Phase 11-d-4: チーム広告主機能（チーム ADMIN のみ表示。
      // moduleSlug は組織版と同じ 'ad_display' を流用し、有効化判定を統一する）。
      { labelKey: 'teamSidebar.item.advertiser', icon: 'pi pi-megaphone', path: 'advertiser', moduleSlug: 'ad_display', requiredRole: 'ADMIN' },
      { labelKey: 'teamSidebar.item.webhooks', icon: 'pi pi-code', path: 'webhooks', moduleSlug: null, requiredRole: 'ADMIN' },
    ],
  },
  {
    key: 'facility',
    labelKey: 'teamSidebar.category.facility',
    icon: 'pi pi-building',
    items: [
      { labelKey: 'teamSidebar.item.repair_plan', icon: 'pi pi-wrench', path: 'repair-plan', moduleSlug: 'repair_longterm_plan', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.incidents', icon: 'pi pi-exclamation-triangle', path: 'incidents', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.equipment', icon: 'pi pi-cog', path: 'equipment', moduleSlug: 'equipment', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.parking', icon: 'pi pi-car', path: 'parking', moduleSlug: 'parking', requiredRole: 'MEMBER' },
      // CMP-261127-1814 ALIC-7: /teams/{slug}/signage への入口（従来は URL 直打ちでしか辿り着けなかった）。
      // 画面作成・トークン発行は BE の checkAdminOrAbove（ADMIN/DEPUTY_ADMIN）のため DEPUTY_ADMIN。
      // OPTIONAL モジュール digital_signage（機能設定で ON/OFF）と、route 側の機能ゲートに揃える。
      { labelKey: 'teamSidebar.item.signage', icon: 'pi pi-desktop', path: 'signage', moduleSlug: 'digital_signage', requiredRole: 'DEPUTY_ADMIN' },
      // CMP-260909-1141 Phase 3: 業者マスタ（/admin/vendors）は repair_longterm_plan（修繕長期計画）
      // モジュールが持つ相見積もりカンバンで使う業者台帳。スコープをクエリで受け取る実装のため
      // absolutePath にクエリを付けて渡す（BaseSidebar が itemLinkTo() でそのまま使う）。
      // 閲覧は checkMembership・作成/更新/削除は checkAdminOrAbove（VendorController 参照）のため DEPUTY_ADMIN。
      ...adminItems('vendors'),
    ],
  },
  {
    key: 'data',
    labelKey: 'teamSidebar.category.data',
    icon: 'pi pi-database',
    items: [
      { labelKey: 'teamSidebar.item.files', icon: 'pi pi-folder-open', path: 'files', moduleSlug: 'file_sharing', requiredRole: 'MEMBER' },
      // ナレッジベースは OPTIONAL モジュール。機能設定がオンのチームだけに出す（CMP-261227-0652）。
      { labelKey: 'orgSidebar.kb', icon: 'pi pi-book', path: 'kb', moduleSlug: 'knowledge_base', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.analytics', icon: 'pi pi-chart-bar', path: 'analytics', moduleSlug: 'analytics', requiredRole: 'MEMBER' },
      { labelKey: 'teamSidebar.item.audit_logs', icon: 'pi pi-history', path: 'audit-logs', moduleSlug: 'audit_log', requiredRole: 'ADMIN' },
      { labelKey: 'teamSidebar.item.leagueTransfers', icon: 'pi pi-arrow-right-arrow-left', path: 'league-transfers', moduleSlug: null, requiredRole: 'MEMBER' },
    ],
  },
  {
    key: 'settings',
    labelKey: 'teamSidebar.category.settings',
    icon: 'pi pi-cog',
    items: [
      { labelKey: 'loyalty.settings.title', icon: 'pi pi-star', path: 'settings/loyalty', moduleSlug: null, requiredRole: 'ADMIN', access: 'scope-admin' },
      { labelKey: 'teamSidebar.item.guide', closedLabelKey: 'teamSidebar.item.guide_closed', icon: 'pi pi-book', path: 'guide', moduleSlug: null, requiredRole: 'MEMBER' },
      // F10.1.1 P2a: 管理コンソール（L2 ハブ）への入口。DEPUTY_ADMIN 以上に表示。
      { labelKey: 'teamSidebar.item.adminConsole', icon: 'pi pi-shield', path: 'admin', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN' },
      ...adminItems('member-permissions'),
      { labelKey: 'teamSidebar.item.shiftSettings', icon: 'pi pi-sliders-h', path: 'settings/shift', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'shift-manage' },
      // CMP-260910-1555: 時給を登録する入口が画面に無く、シフトを公開しても予算の消化額が
      // 0 円のままになっていたため新設。金銭情報なので閲覧は ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN・
      // 時給閲覧切替が ON の DEPUTY_ADMIN に限る（CMP-261125-2114）。見られない人には導線を出さない
      // （BaseSidebar が access で判定。URL 直打ちは hourly-rate.vue が「見つかりません」にする）。
      { labelKey: 'teamSidebar.item.hourlyRate', icon: 'pi pi-wallet', path: 'settings/hourly-rate', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'shift-hourly-rate' },
      { labelKey: 'teamSidebar.item.faqSettings', icon: 'pi pi-question-circle', path: 'settings/faq-settings', moduleSlug: null, requiredRole: 'ADMIN' },
      // CMP-261207-0833: ブログ設定（掲載申請の承認不要設定）。ADMIN と MANAGE_CONTENT の DEPUTY_ADMIN だけ（BE と同じ判定）。
      { labelKey: 'teamSidebar.item.blogSettings', icon: 'pi pi-pen-to-square', path: 'settings/blog', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'content-manage' },

      // F20.1: 課金・プラン管理（閲覧はメンバー可・操作はADMIN限定。ナビはメンバー以上に表示）
      { labelKey: 'teamSidebar.item.billing', icon: 'pi pi-credit-card', path: 'settings/billing', moduleSlug: null, requiredRole: 'MEMBER' },
      // CMP-260909-1141 Phase 3: /admin/line-settings・/admin/sns-settings・/admin/schedule-settings・
      // /admin/bulletin-categories はスコープ横断ルートで、実装は useScopeStore().current を読む。リンクは共通定義が
      // 対象スコープをクエリ（scope / scopeId）で付け、遷移先の admin-scope-query ミドルウェアが current を揃える（CMP-260902-1016 AC-7）。
      // LINE 連携・SNS フィード連携はモジュール定義に対応スラッグが無い（module_definitions に存在しない）ため moduleSlug: null。
      // 権限は LineBotConfigService/SnsFeedConfigService の checkAdminOrAbove（作成/更新/削除）に合わせ DEPUTY_ADMIN。
      ...adminItems('line-settings'),
      ...adminItems('sns-settings'),
      // EventCategoryCommonController.checkCategoryScopeAdminAccess は checkAdminOrAbove。schedule モジュールは
      // 全レベル常時有効（V2.024/CLAUDE.md）のため moduleSlug: 'schedule' を付けても実害はないが、
      // カテゴリ管理自体はモジュール可否と無関係の設定画面なので他の設定項目と同じく null とする。
      ...adminItems('schedule-settings'),
      // BulletinCategoryService はカテゴリの作成・更新・削除で checkMembership に加えて
      // requireManageContent を呼ぶ（BulletinAccessGuard）。共通定義の access 'content-manage' で、
      // ADMIN と MANAGE_CONTENT を持つ DEPUTY_ADMIN にだけ出す（CMP-261020-1531）。
      ...adminItems('bulletin-categories'),
    ],
  },
])
</script>

<template>
  <div>
    <PageLoading v-if="schoolEnabled && !schoolAccess.ready.value && !schoolAccess.loadFailed.value" class="!min-h-0 py-4" />
    <DashboardErrorState
      v-if="schoolEnabled && schoolAccess.loadFailed.value"
      :title="$t('school.attendance.permissionError.title')"
      :message="$t('school.attendance.permissionError.message')"
      testid="school-sidebar-permission-error"
      @retry="schoolAccess.loadPermissions"
    />
    <BaseSidebar
      :key="props.teamId"
      scope-type="team"
      :scope-id="props.teamId"
      :categories="categories"
      :member-lens-active="props.memberLensActive"
    >
      <template #notices>
        <DashboardErrorState
          v-if="adminMenuLoadError !== null"
          :error="adminMenuLoadError"
          :title="$t('adminConsole.sidebarAdminMenu.loadError.title')"
          :message="$t('adminConsole.sidebarAdminMenu.loadError.message')"
          :show-retry="true"
          testid="scope-sidebar-admin-menu-error"
          @retry="retryAdminMenu"
        />
      </template>
    </BaseSidebar>
  </div>
</template>
