<script setup lang="ts">
import type { SidebarCategory, SidebarItem } from '~/types/sidebar'
import { getScopeAdminMenuItems, type ScopeAdminMenuKey } from '~/composables/useScopeAdminMenuItems'

const props = defineProps<{
  orgId: string
  /** 管理者/メンバーレンズが「メンバー」プレビュー中か。BaseSidebar.vue へそのまま転送する。 */
  memberLensActive?: boolean
}>()

// /admin/* の管理メニュー項目は設定ハブと共通の定義から組み立てる（CMP-260902-1016）。
// 遷移先は数値スコープ ID で動くため、所属一覧から slug で解決する（slug を scopeId に流さない）。
// /admin/* 画面は useScopeStore().current で動くため、数値 ID が確定・変化したら current をこのスコープへ揃え、
// 揃っていると確認できた間だけ /admin/* 項目を出す（AC-7。ルート同期の所属取得が失敗した後に別経路の取得が
// 成功しても、current が直前の別団体のまま /admin/* へ遷移させない）。
// 所属一覧の取得失敗は通知だけで項目を消さず、再試行できるエラーとして出す（AC-10。Codex6 P2-b）。
const { alignedNumericScopeId, loadError: adminMenuLoadError, retry: retryAdminMenu } = useSidebarAdminMenuScope('organization', () => props.orgId)

const { isRouteAvailable } = useRouteAvailability()

const adminMenuItems = computed(() => {
  const scope = { scopeType: 'organization' as const, slug: props.orgId, numericScopeId: alignedNumericScopeId.value }
  return new Map(getScopeAdminMenuItems(scope, isRouteAvailable).map(item => [item.key, item]))
})
/** 共通定義の項目（数値 ID 未確定・current 未一致の間は無い）。 */
function adminItems(...keys: ScopeAdminMenuKey[]): SidebarItem[] {
  return keys.flatMap(key => adminMenuItems.value.get(key) ?? [])
}

const categories = computed<SidebarCategory[]>(() => [
  {
    key: 'home',
    labelKey: 'orgSidebar.category.home',
    icon: 'pi pi-home',
    items: [
      { labelKey: 'orgSidebar.timeline', icon: 'pi pi-comments', path: 'timeline', moduleSlug: 'timeline', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.chat', icon: 'pi pi-comment', path: 'chat', moduleSlug: 'chat', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.bulletin', icon: 'pi pi-megaphone', path: 'bulletin', moduleSlug: 'bulletin', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.blog', icon: 'pi pi-pen-to-square', path: 'blog', moduleSlug: 'blog_cms', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.circulation', icon: 'pi pi-sync', path: 'circulation', moduleSlug: 'circular', requiredRole: 'MEMBER' },
      // クイック確認（F04.9）は日常の連絡手段として回覧板の隣に置く。
      // 既存URLと checkAdminOrAbove に合わせた権限は後方互換のため維持する。
      { labelKey: 'orgSidebar.confirmableNotifications', icon: 'pi pi-verified', path: 'settings/confirmable-notifications', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'confirmable-manage' },
    ],
  },
  {
    key: 'schedule',
    labelKey: 'orgSidebar.category.schedule',
    icon: 'pi pi-calendar',
    items: [
      { labelKey: 'orgSidebar.schedule', icon: 'pi pi-calendar', path: 'schedule', moduleSlug: 'schedule', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.events', icon: 'pi pi-calendar-plus', path: 'events', moduleSlug: 'schedule', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.timetable', icon: 'pi pi-table', path: 'timetable', moduleSlug: 'timetable', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.annualPlan', icon: 'pi pi-chart-bar', path: 'annual-plan', moduleSlug: null, requiredRole: 'MEMBER' },
    ],
  },
  {
    key: 'member',
    labelKey: 'orgSidebar.category.member',
    icon: 'pi pi-users',
    items: [
      { labelKey: 'orgSidebar.memberList', icon: 'pi pi-users', path: 'members', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.memberProfiles', icon: 'pi pi-id-card', path: 'member-profiles', moduleSlug: 'member_intro', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.invite', icon: 'pi pi-user-plus', path: 'invites', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN' },
      { labelKey: 'orgSidebar.permissionGroups', icon: 'pi pi-shield', path: 'permission-groups', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'scope-admin-or-deputy' },
      { labelKey: 'orgSidebar.onboarding', icon: 'pi pi-flag', path: 'onboarding', moduleSlug: null, requiredRole: 'ADMIN' },
    ],
  },
  {
    key: 'ops',
    labelKey: 'orgSidebar.category.ops',
    icon: 'pi pi-briefcase',
    items: [
      { labelKey: 'corkboard.listTitle', icon: 'pi pi-th-large', path: 'corkboards', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.todos', icon: 'pi pi-check-square', path: 'todos', moduleSlug: 'todo', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.workflows', icon: 'pi pi-sitemap', path: 'workflows', moduleSlug: 'workflow', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.forms', icon: 'pi pi-file-edit', path: 'forms', moduleSlug: 'form', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.surveys', icon: 'pi pi-chart-pie', path: 'surveys', moduleSlug: 'survey', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.voting', icon: 'pi pi-check-circle', path: 'voting', moduleSlug: 'voting', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.safety', icon: 'pi pi-heart', path: 'safety', moduleSlug: 'safety_check', requiredRole: 'MEMBER', supporterAccess: true },
      { labelKey: 'orgSidebar.incidents', icon: 'pi pi-exclamation-triangle', path: 'incidents', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.committees', icon: 'pi pi-building', path: 'committees', moduleSlug: 'committee', requiredRole: 'MEMBER' },
    ],
  },
  {
    key: 'market',
    labelKey: 'orgSidebar.category.market',
    icon: 'pi pi-shop',
    items: [
      { labelKey: 'orgSidebar.market', icon: 'pi pi-shop', path: 'market', moduleSlug: null, requiredRole: 'MEMBER' },
    ],
  },
  {
    key: 'facility',
    labelKey: 'orgSidebar.category.facility',
    icon: 'pi pi-building',
    items: [
      { labelKey: 'orgSidebar.facilities', icon: 'pi pi-building', path: 'facilities', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.equipment', icon: 'pi pi-box', path: 'equipment', moduleSlug: 'equipment', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.parking', icon: 'pi pi-car', path: 'parking', moduleSlug: 'parking', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.signage', icon: 'pi pi-desktop', path: 'signage', moduleSlug: null, requiredRole: 'ADMIN' },
      // CMP-260909-1141 Phase 3: 業者マスタ（/admin/vendors）。repair_longterm_plan は ORGANIZATION/TEAM
      // 両レベルで有効化可能（V13.053）。TeamSidebar と同じ根拠で DEPUTY_ADMIN・クエリ付き absolutePath。
      ...adminItems('vendors'),
    ],
  },
  {
    key: 'resident',
    labelKey: 'orgSidebar.category.resident',
    icon: 'pi pi-home',
    items: [
      // 居室の一覧は管理者・副管理者だけが見られる（BE と同じ判定。CMP-261226-0545）。
      { labelKey: 'orgSidebar.residents', icon: 'pi pi-users', path: 'residents', moduleSlug: 'resident_register', requiredRole: 'DEPUTY_ADMIN', access: 'scope-admin-or-deputy' },
    ],
  },
  {
    key: 'data',
    labelKey: 'orgSidebar.category.data',
    icon: 'pi pi-database',
    items: [
      { labelKey: 'orgSidebar.files', icon: 'pi pi-folder', path: 'files', moduleSlug: 'file_sharing', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.kb', icon: 'pi pi-book', path: 'kb', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.analytics', icon: 'pi pi-chart-line', path: 'analytics', moduleSlug: 'analytics', requiredRole: 'ADMIN' },
      { labelKey: 'orgSidebar.budget', icon: 'pi pi-wallet', path: 'budget', moduleSlug: 'budget', requiredRole: 'ADMIN' },
      { labelKey: 'admin.quickLinks.shiftBudget', icon: 'pi pi-wallet', path: '', absolutePath: '/admin/shift-budget/dashboard', moduleSlug: null, requiredRole: 'MEMBER', access: 'shift-budget-view' },
      { labelKey: 'orgSidebar.auditLogs', icon: 'pi pi-list', path: 'audit-logs', moduleSlug: 'audit_log', requiredRole: 'ADMIN' },
    ],
  },
  {
    key: 'other',
    labelKey: 'orgSidebar.category.other',
    icon: 'pi pi-ellipsis-h',
    items: [
      // CMP-260918-0024: ゲーミフィケーションはチーム固有機能（マスター裁可）。BE が
      // /api/v1/teams/{teamId}/gamification/... のチームスコープ専用実装であり、組織スコープの
      // API が存在しないため、ここでは項目そのものを削除した（moduleSlug で弾く方式ではない）。
      // 加えて BE 側でも組織での有効化自体を封じるため、module_level_availability の
      // ORGANIZATION 行を is_available=0 で投入した（Flyway V216）。ModuleService.isLevelAvailable
      // は行が無い場合「制約なし＝利用可」（orElse(true)、ModuleService.java:225-229）として扱う
      // ため、行の追加そのものが必須だった。二段構え（導線を消す＋BEで有効化を封じる）にすることで、
      // 万一サイドバーへ項目が復活しても組織 ADMIN が機能設定画面から有効化できない。
      { labelKey: 'orgSidebar.tournaments', icon: 'pi pi-trophy', path: 'tournaments', moduleSlug: 'tournament', requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.leagueTransfers', icon: 'pi pi-arrow-right-arrow-left', path: 'league-transfers', moduleSlug: null, requiredRole: 'ADMIN' },
      { labelKey: 'orgSidebar.queue', icon: 'pi pi-sort-numeric-up', path: 'queue', moduleSlug: null, requiredRole: 'MEMBER' },
      { labelKey: 'orgSidebar.timelineDigest', icon: 'pi pi-align-left', path: 'timeline-digest', moduleSlug: null, requiredRole: 'MEMBER' },
      // CMP-260917-1351 課題C: 実装（translations.vue は middleware:'auth' のみ・ADMIN限定ではない）に
      // 合わせて MEMBER 可へ訂正（殿の裁可済み）。
      { labelKey: 'orgSidebar.translations', icon: 'pi pi-language', path: 'translations', moduleSlug: null, requiredRole: 'MEMBER' },
    ],
  },
  {
    key: 'revenue',
    labelKey: 'orgSidebar.category.revenue',
    icon: 'pi pi-credit-card',
    items: [
      // 支払い管理の画面（payments.vue）は ADMIN 限定（CMP-261020-1531）。
      { labelKey: 'orgSidebar.payments', icon: 'pi pi-credit-card', path: 'payments', moduleSlug: 'payment', requiredRole: 'ADMIN' },
      // CMP-260907-0851: 領収書の2画面（/admin/receipts・/admin/receipt-settings）はスコープ配下ではなく
      // 横断ルートに置かれており、これまでアプリ内のどこからも辿り着けなかった。
      // 画面自体は現在スコープ（useScopeStore）を見て動くため、組織サイドバーからの遷移で正しく機能する。
      // 領収書は「決済（payment）」モジュールの一部（モジュール説明にも「領収書発行を含む」と明記）なので、
      // 無効な組織では BaseSidebar の moduleSlug 判定により項目自体が出ない（死んだ導線を作らない）。
      // 操作は BE 側で checkAdminOrAbove を要求するため DEPUTY_ADMIN 以上に限る。
      // CMP-261208-1107: 領収書は ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ（発行者設定は従来どおり DEPUTY_ADMIN 以上）。
      ...adminItems('receipts'),
      ...adminItems('receipt-settings'),
      { labelKey: 'orgSidebar.directMail', icon: 'pi pi-envelope', path: 'direct-mail', moduleSlug: 'direct_mail', requiredRole: 'ADMIN' },
      { labelKey: 'orgSidebar.advertiser', icon: 'pi pi-megaphone', path: 'advertiser', moduleSlug: 'ad_display', requiredRole: 'ADMIN' },
      { labelKey: 'orgSidebar.webhooks', icon: 'pi pi-code', path: 'webhooks', moduleSlug: null, requiredRole: 'ADMIN' },
    ],
  },
  {
    key: 'settings',
    labelKey: 'orgSidebar.category.settings',
    icon: 'pi pi-cog',
    items: [
      { labelKey: 'orgSidebar.guide', closedLabelKey: 'orgSidebar.guide_closed', icon: 'pi pi-book', path: 'guide', moduleSlug: null, requiredRole: 'MEMBER' },
      // F10.1.1 P2a: 管理コンソール（L2 ハブ）への入口。DEPUTY_ADMIN 以上に表示。
      { labelKey: 'orgSidebar.adminConsole', icon: 'pi pi-shield', path: 'admin', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN' },
      ...adminItems('member-permissions'),
      { labelKey: 'orgSidebar.settingsModules', icon: 'pi pi-sliders-h', path: 'modules', moduleSlug: null, requiredRole: 'ADMIN' },
      { labelKey: 'orgSidebar.notificationCredits', icon: 'pi pi-bell', path: 'settings/notification-credits', moduleSlug: null, requiredRole: 'ADMIN', access: 'scope-admin' },
      { labelKey: 'orgSidebar.todoStatusLabels', icon: 'pi pi-tags', path: 'settings/todo-status-labels', moduleSlug: null, requiredRole: 'ADMIN' },
      { labelKey: 'orgSidebar.faqSettings', icon: 'pi pi-question-circle', path: 'settings/faq-settings', moduleSlug: null, requiredRole: 'ADMIN' },
      // CMP-261207-0833: ブログ設定（掲載申請の承認不要設定）。ADMIN と MANAGE_CONTENT の DEPUTY_ADMIN だけ（BE と同じ判定）。
      { labelKey: 'orgSidebar.blogSettings', icon: 'pi pi-pen-to-square', path: 'settings/blog', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'content-manage' },

      // F20.1: 課金・プラン管理（閲覧はメンバー可・操作はADMIN限定。ナビはメンバー以上に表示）
      { labelKey: 'orgSidebar.billing', icon: 'pi pi-credit-card', path: 'settings/billing', moduleSlug: null, requiredRole: 'MEMBER' },
      // CMP-260909-1141 Phase 3: TeamSidebar と同じ根拠（LineBotConfigService/SnsFeedConfigService の
      // checkAdminOrAbove → DEPUTY_ADMIN、moduleSlug は該当モジュール無しのため null）。
      ...adminItems('line-settings'),
      ...adminItems('sns-settings'),
      ...adminItems('schedule-settings'),
      // カテゴリ CRUD は requireManageContent を要求する（TeamSidebar と同じ根拠）。
      ...adminItems('bulletin-categories'),
    ],
  },
])

</script>

<template>
  <BaseSidebar
    :key="props.orgId"
    scope-type="organization"
    :scope-id="props.orgId"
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
</template>
