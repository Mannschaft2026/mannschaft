// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, type Component } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import { TEAM_ACCESS_LEDGER } from './teamAccessLedger'

// CMP-261124-0159 PR-F2d / AC-0159-88（系統 2 の全画面）: FE 画面台帳（teamAccessLedger.ts）を入力に、系統 2（各ページが useTeamAccessGate を通す画面）を
// 1 件も漏らさず表駆動で検証する。F2a・F2b・F2c・F2d の各 spec は担当分の細かい検証、本 spec は台帳全体の網羅（台帳に行が増えれば自動で対象が増える）。
// 2026-11-27 マスター裁定（CMP-261125-1108 に統一）: チーム詳細が 403 でも 404 でも同じ中立な「見つかりません」（ScopeNotFound）。理由は出さない。
// 各画面は useTeamAccessGate を先に通し、403/404/判定中/通信失敗の間は本文 API を一切呼ばない。
// 本文 API の観測: useApi()（全 API 合成関数の共通入口）と $fetch / fetch をスパイに差し替え、呼び出し 0 回を確かめる。
// 系統 1（親シェル対応）は teamAccessShellAll.spec.ts、実ブラウザでの URL 直打ちは tests/e2e/team-access-gate/ac-0159-88.spec.ts。
dayjs.extend(utc)
dayjs.extend(timezone)

const SYSTEM2_ENTRIES = TEAM_ACCESS_LEDGER.filter(e => e.system === 2)
/**
 * 画面ごとの「ゲートが 200 を返したあとにだけ現れる」本文の期待値（権限 API・チーム詳細の判定そのものではなく、画面が成立した証拠）。
 *  - api: 呼ばれるべき API（/api/v1 以降のクエリを除いたパスの完全一致。useApi / $fetch / fetch の呼び出しを観測）。onGateOk の登録漏れで消える。
 *    権限 API（/teams/a/me/permissions）は成功させて本文へ進ませるための前提で、それだけでは本文が成立した証拠にしない（本文固有の API・部品・遷移が別に必要）。
 *  - ui: 本文が描かれたときだけ出る部品・属性（shallow マウントのスタブ名と属性。数値 ID を渡す部品はその値まで）。
 *  - navigate: 描く本文を持たず、ゲート通過後に別画面へ遷移する画面。
 *  - noScheduleId: ルートに scheduleId を持たない一覧側を描かせる（既定のモック route は動的セグメントに '1' を返す）。
 * 台帳の gate 行に表が無い画面は 1 件でも赤（下の網羅テスト）。
 */
interface BodyExpectation { api?: string[], ui?: string[], notApi?: string[], notUi?: string[], navigate?: boolean, noScheduleId?: boolean }
const BODY_EXPECTATIONS: Record<string, BodyExpectation> = {
  "effort-records.vue": { api: ["/teams/42/effort-records","/teams/42/effort-records/definitions"] },
  "payment-requests/index.vue": { api: ["/teams/42/payment-requests"] },
  "payment-requests/[id].vue": { api: ["/teams/42/payment-requests/1"] },
  "payments/advances.vue": { api: ["/teams/42/payment-advances"] },
  "payments/index.vue": { ui: ["payment-admin-panel-stub","scopeid=\"a\""] },
  "performance.vue": { api: ["/teams/a/performance/stats"] },
  "presence.vue": { api: ["/teams/a/presence/status"] },
  "queue.vue": { ui: ["queue-ticket-form-stub","teamid=\"a\""] },
  "recruitment-listings/index.vue": { api: ["/teams/a/recruitment-listings"] },
  "recruitment-listings/new.vue": { api: ["/recruitment-categories"], ui: ["market-listing-form-extension-stub"] },
  "repair-plan.vue": { api: ["/teams/42/repair-plan/timeline"] },
  "residents.vue": { api: ["/teams/a/dwelling-units"] },
  "safety.vue": { ui: ["safety-check-panel-stub","slug=\"a\"","scopetype=\"TEAM\""] },
  "schedule-attendance/[scheduleId].vue": { ui: ["attendance-result-detail-stub","scheduleid=\"1\"","scopeid=\"a\""] },
  "schedule-attendance/index.vue": { ui: ["attendance-results-list-stub","scopeid=\"a\""] },
  "schedule-keeps.vue": { api: ["/teams/a/schedule-keeps"] },
  "school-attendance/daily-roll-call.vue": { api: ["/teams/a/attendance/daily/start-candidates"] },
  "school-attendance/disclosed.vue": { api: ["/me/attendance/requirements/disclosed"], ui: ["disclosed-requirement-inbox-stub"] },
  "school-attendance/notices.vue": { api: ["/teams/a/attendance/notices"], ui: ["teacher-inbox-notice-list-stub"] },
  "school-attendance/period-attendance.vue": { api: ["/teams/a/attendance/periods/1/start-candidates"] },
  "school-attendance/requirements.vue": { api: ["/teams/a/attendance/requirements/at-risk"], ui: ["at-risk-student-list-stub"] },
  "school-attendance/statistics.vue": { api: ["/teams/a/attendance/statistics/monthly"] },
  "school-attendance/transition-alerts.vue": { api: ["/teams/a/attendance/transition-alerts"] },
  "service-records.vue": { api: ["/teams/a/service-records"] },
  "activity-stats.vue": { api: ["/teams/a/me/permissions"], ui: ["activity-stats-panel-stub","scopeid=\"42\""] },
  "activity-templates.vue": { api: ["/teams/a/me/permissions","/activity-templates"], ui: ["activity-template-form-stub","scopeid=\"42\""] },
  "admin/index.vue": { api: ["/teams/a/me/permissions","/dashboard/team/a/admin-action-required"] },
  "admin/reservations.vue": { ui: ["team-reservations-panel-stub"] },
  "admin/settings.vue": { ui: ["admin-settings-hub-stub"] },
  "admin/matching.vue": { api: ["/teams/42/matching/requests"], ui: ["team-admin-matching-received"] },
  "admin/person-reports.vue": { ui: ["person-report-admin-stub", 'scope="teams"', 'slug="a"'] },
  "advertiser/campaigns/[campaignId].vue": { api: ["/teams/a/advertiser/campaigns/1/performance","/teams/a/advertiser/campaigns/1/creatives","/teams/a/advertiser/campaigns/1/breakdown"] },
  "advertiser/creatives/index.vue": { api: ["/teams/a/advertiser/ad-campaigns/7/creatives"] },
  "advertiser/credit-limit-requests.vue": { api: ["/teams/a/advertiser/credit-limit-requests"] },
  "advertiser/index.vue": { api: ["/teams/a/advertiser/account"] },
  "advertiser/invoices.vue": { api: ["/teams/a/advertiser/invoices"] },
  "advertiser/messaging-campaigns/[campaignId]/index.vue": { api: ["/teams/a/advertiser/campaigns/messaging/1"] },
  "advertiser/messaging-campaigns/[campaignId]/report.vue": { api: ["/advertiser/campaigns/messaging/1/report"], ui: ["date-picker-stub"] },
  "advertiser/messaging-campaigns/index.vue": { api: ["/teams/a/advertiser/campaigns/messaging"] },
  "advertiser/messaging-campaigns/new.vue": { ui: ["advertising.advertiser_crud.create_step.basic"] },
  "advertiser/operational-campaigns/[campaignId]/edit.vue": { ui: ["operational-campaign-form-view-stub"] },
  "advertiser/operational-campaigns/index.vue": { ui: ["operational-campaign-list-view-stub"] },
  "advertiser/operational-campaigns/new.vue": { ui: ["operational-campaign-form-view-stub"] },
  "advertiser/rate-simulator.vue": { ui: ["section-card-stub","advertising.teams_page.rate_simulator.title"] },
  "advertiser/register.vue": { ui: ["section-card-stub","advertising.teams_page.register.title"] },
  "advertiser/report-schedules.vue": { api: ["/teams/a/advertiser/report-schedules"] },
  "analytics.vue": { api: ["/teams/a/analytics"], ui: ["analytics-guide-modal-stub"] },
  "anniversaries.vue": { api: ["/teams/a/me/permissions","/teams/a/anniversaries","/teams/a/anniversaries/upcoming"] },
  "announcements.vue": { api: ["/teams/a/me/permissions"], ui: ["announcement-detail-modal-stub","data-announcement-list"] },
  "annual-plan.vue": { api: ["/teams/a/schedules/annual"] },
  "audit-logs.vue": { api: ["/teams/a/me/permissions","/teams/a/audit-logs"] },
  "billing/fee-statements.vue": { api: ["/teams/a/me/permissions","/teams/42/fee-statements"] },
  "cancellation-policies.vue": { ui: ["recruitment-management-page-stub","teamnumericid=\"42\"","kind=\"policies\""] },
  "budget.vue": { api: ["/teams/a/budget/fiscal-years"], ui: ["budget-guide-modal-stub"] },
  "charts.vue": { api: ["/teams/a/me/permissions","/teams/a/charts"], ui: ["chart-list-stub"] },
  "coin-toss.vue": { ui: ["section-card-stub","familyTeam.coin_toss.history_title"] },
  "direct-mail.vue": { api: ["/teams/a/direct-mails"] },
  "duties.vue": { api: ["/teams/a/me/permissions","/teams/a/duties","/teams/a/duties/today"] },
  "equipment.vue": { api: ["/teams/a/me/permissions"], ui: ["equipment-list-stub","equipment-trending-stub"] },
  "events/[eventId]/index.vue": { api: ["/teams/a/me/permissions"], ui: ["event-detail-stub"] },
  "events/[eventId]/roll-call.vue": { api: ["/teams/a/events/1/advance-notices","/teams/a/events/1/roll-call/candidates"], ui: ["roll-call-history-drawer-stub"] },
  "events/index.vue": { api: ["/teams/a/me/permissions"], ui: ["event-list-stub","event-form-stub"] },
  "extended-profile.vue": { api: ["/teams/a/me/permissions","/teams/a/profile","/teams/a/officers","/teams/a/custom-fields"], ui: ["textarea-stub"] },
  "facilities.vue": { api: ["/teams/a/me/permissions", "/teams/42/facilities"] },
  "files.vue": { ui: ["file-browser-stub"] },
  "forms/index.vue": { api: ["/teams/a/me/permissions"], ui: ["form-answer-workspace-stub","scopeid=\"42\""] },
  "forms/templates.vue": { api: ["/teams/a/me/permissions"], ui: ["form-template-list-stub","scopeid=\"42\"","form-template-editor-stub"] },
  "forms/submissions/[templateId].vue": { api: ["/teams/a/me/permissions"], ui: ["form-submission-review-stub","scopeid=\"42\""] },
  "friend-feed.vue": { api: ["/teams/a/me/permissions"], ui: ["friend-feed-post-list-stub","friend-forward-modal-stub"] },
  "friend-folders.vue": { api: ["/teams/a/me/permissions"], ui: ["friend-folder-list-stub","friend-folder-form-dialog-stub"] },
  "friend-forward-exports.vue": { api: ["/teams/a/me/permissions"], ui: ["section-card-stub"] },
  "friends.vue": { navigate: true },
  "gamification.vue": { api: ["/teams/a/gamification/points/me","/teams/a/gamification/badges/me","/teams/a/gamification/rankings"] },
  "homerooms.vue": { ui: ["homeroom-assignment-panel-stub"] },
  "incidents.vue": { api: ["/teams/a/me/permissions"], ui: ["incident-list-stub","incident-form-stub"] },
  "index.vue": { ui: ["scope-dashboard-stub"] },
  "jobs/[jobId]/edit.vue": { api: ["/jobs/1"] },
  "jobs/[jobId]/index.vue": { api: ["/jobs/1"] },
  "jobs/index.vue": { api: ["/jobs"] },
  "jobs/new.vue": { ui: ["job-posting-form-stub"] },
  "kb.vue": { api: ["/teams/a/me/permissions"], ui: ["kb-page-tree-stub","kb-page-form-stub"] },
  "league-transfers.vue": { api: ["/teams/a/league-transfers"] },
  "loyalty.vue": { api: ["/teams/a/me/permissions","/teams/42/loyalty/operation-catalog"] },
  "market/index.vue": { ui: ["scope-market-hub-stub"] },
  "matches/[matchId]/live.vue": { api: ["/organizations/7/teams/42/matches/1"] },
  "matches/index.vue": { api: ["/organizations/7/teams/42/matches"], ui: ["match-org-select-stub","orgid=\"7\""] },
  "matches/new.vue": { ui: ["match-org-select-stub","orgid=\"7\""] },
  "matching.vue": { ui: ["match-request-list-stub"] },
  "member-cards.vue": { ui: ["member-card-management-stub"] },
  "member-fields.vue": { ui: ["member-fields-manager-stub"] },
  "onboarding.vue": { api: ["/teams/a/me/permissions","/teams/a/onboarding/templates","/teams/a/onboarding/progresses"] },
  "parking.vue": { ui: ["parking-scope-page-stub"] },
  "recruitment-templates.vue": { ui: ["recruitment-management-page-stub","teamnumericid=\"42\"","kind=\"templates\""] },
  "settings/blog.vue": { ui: ["blog-scope-settings-panel-stub","scopeid=\"a\""] },
  "settings/billing.vue": { api: ["/teams/a/me/permissions"], ui: ["billing-manage-panel-stub","scopeid=\"a\""] },
  "settings/care-overrides.vue": { api: ["/me/care-links/watchers","/me/care-links/recipients"] },
  "settings/confirmable-notifications.vue": { ui: ["confirmable-notification-sender-stub","scopeid=\"42\""] },
  "settings/faq-settings.vue": { ui: ["faq-settings-editor-stub"] },
  "settings/hourly-rate.vue": { api: ["/teams/a/me/permissions","/teams/a/members/all","/shifts/hourly-rates","/shifts/hourly-rates/upcoming"], ui: ["hourly-rate-table"] },
  "settings/loyalty.vue": { api: ["/teams/a/me/permissions","/teams/42/loyalty/settings"] },
  "settings/member-info.vue": { api: ["/teams/a/me/permissions","/teams/a/member-info/fields"] },
  "settings/public-settings.vue": { api: ["/teams/a/me/permissions","/admin/teams/a/public-settings"] },
  "settings/shift.vue": { api: ["/teams/a/me/permissions","/teams/a/shift-settings"], ui: ["shift-manage-notice-stub"] },
  "settings/todo-status-labels.vue": { api: ["/teams/a/me/permissions"], ui: ["todo-status-label-management-stub"] },
  "shifts.vue": { api: ["/teams/a/me/permissions"], ui: ["shift-schedule-list-stub","teamid=\"42\""], noScheduleId: true },
  "shifts/[scheduleId]/board.vue": { api: ["/shifts/schedules/1"], ui: ["shift-auto-assign-modal-stub"] },
  "shifts/[scheduleId]/change-requests.vue": { api: ["/shifts/schedules/1","/shifts/change-requests","/teams/a/me/permissions","/teams/a/members/all"] },
  "shopping-lists.vue": { api: ["/teams/a/me/permissions","/teams/a/shopping-lists"] },
  "signage.vue": { ui: ["signage-scope-page-stub"] },
  "skills.vue": { api: ["/teams/a/me/permissions","/teams/a/skill-categories"], ui: ["skill-form-stub"] },
  "tickets.vue": { api: ["/teams/a/ticket-products","/teams/a/ticket-books"] },
  "timeline-digest.vue": { api: ["/timeline-digest"], ui: ["digest-generate-dialog-stub"] },
  "timetable.vue": { api: ["/teams/a/me/permissions","/teams/a/timetables"], ui: ["timetable-create-dialog-stub","timetable-change-dialog-stub"] },
  "voting.vue": { api: ["/proxy-votes"] },
  "webhooks.vue": { api: ["/teams/a/me/permissions"], ui: ["tabs-stub"] },
  "workflows/[requestId].vue": { ui: ["workflow-request-detail-stub"] },
  "workflows/index.vue": { api: ["/teams/a/me/permissions"], ui: ["workflow-request-list-stub","workflow-request-form-stub"] },
  "workflows/templates.vue": { api: ["/teams/a/me/permissions"], ui: ["workflow-template-list-stub"] },
}
/** 画面が URL のクエリで ID を要求するときの有効な値（空クエリで NaN の API パスを正解にしない）。 */
const QUERY_FOR: Record<string, Record<string, string>> = {
  'advertiser/creatives/index.vue': { campaignId: '7' },
}
const PERMISSIONS_API = '/teams/a/me/permissions'
/** useApi / $fetch / fetch に渡されたパスを、クエリを分離して /api/v1 以降の完全なパスに正規化する。 */
const normalizeCall = (c: unknown) => String(c).split('?')[0]!.replace(/^\/api\/v1/, '')
const GATE_FILES = SYSTEM2_ENTRIES.filter(e => e.handling === 'gate').map(e => e.file)

const mocks = vi.hoisted(() => ({
  getTeam: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  handleApiError: vi.fn(),
  api: vi.fn(),
  rawFetch: vi.fn(),
  noScheduleId: false,
  parentOrg: true,
  route: {
    path: '/teams/a/x',
    query: {},
    hash: '',
    params: new Proxy({} as Record<string, string>, { get: (_t, k) => (k === 'slug' ? 'a' : (mocks.noScheduleId && k === 'scheduleId' ? undefined : '1')) }),
  },
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, tn: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useErrorReport', () => () => ({ capture: vi.fn(), captureQuiet: vi.fn() }))
mockNuxtImport('useAnnouncementFeed', () => () => ({
  feed: { value: [] }, meta: { value: null }, loading: { value: false }, error: { value: null },
  fetchFeed: mocks.api, togglePin: mocks.api, deleteAnnouncement: mocks.api, markAsReadBeforeOpen: mocks.api,
  markAllAsRead: mocks.api, setReadLocally: vi.fn(), removeFromFeedLocally: vi.fn(), runKeepingPinFocus: mocks.api,
}))
vi.mock('~/composables/useAnnouncementPaywallGate', async (importOriginal) => ({
  ...(await importOriginal<typeof import('~/composables/useAnnouncementPaywallGate')>()),
  useAnnouncementPaywallGate: () => ({
    visible: { value: false }, loading: { value: false }, result: { value: null },
    scopeLink: { value: { link: null, kind: null } }, close: vi.fn(), check: vi.fn(),
  }),
}))

mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '', formatRelative: () => '' }))
// ダッシュボードの表示設定はゲート試験の対象外。Nuxt コンテキストを必要とする取得を行わない。
mockNuxtImport('useScopeFeatureVisibility', () => () => ({ isVisible: () => true }))
mockNuxtImport('useHead', () => () => undefined)
mockNuxtImport('useScopeNotFound', () => () => ({
  notFound: { value: false }, markIfDenied: () => false, markDenied: () => undefined, reset: () => undefined,
}))
// currentRoute は管理コンソールの数値スコープ ID の同期（useAlignedScopeNumericId）が読む
mockNuxtImport('useRouter', () => () => ({ push: vi.fn(), replace: vi.fn(), back: vi.fn(), currentRoute: { value: { path: '' } } }))
mockNuxtImport('useRoute', () => () => mocks.route)
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError, getFieldErrors: () => ({}) }))
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('navigateTo', () => mocks.navigate)
vi.mock('primevue/usetoast', () => ({ useToast: () => ({ add: vi.fn() }) }))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: vi.fn() }) }))
mockNuxtImport('useNotification', () => () => ({
  success: vi.fn(), info: vi.fn(), warn: vi.fn(), error: vi.fn(), showSuccess: vi.fn(), showError: vi.fn(), showInfo: vi.fn(), showWarn: vi.fn(),
}))
// index.vue は親シェル（pages/teams/[slug].vue）の provide を inject する。単体では親が無いので空のコンテキストを返す。
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    team: { value: null }, displayName: { value: '' }, roleName: { value: null }, effectiveViewerRole: { value: null },
    roleResolved: { value: false }, roleLoadFailed: { value: false },
    adminLens: { value: false }, isAdminOrDeputy: { value: false }, widgetVisibilitySettings: { value: null },
  }),
}))
mockNuxtImport('useApi', () => () => Object.assign(mocks.api, { raw: mocks.api }))

const pageModules = import.meta.glob<{ default: Component }>('../../../app/pages/teams/*/**/*.vue')
const loaderOf = (file: string) => {
  const key = Object.keys(pageModules).find(k => k.endsWith('/pages/teams/[slug]/' + file))
  if (!key) throw new Error('page not found: ' + file)
  return pageModules[key]!
}

const NotFound = defineComponent({ setup: () => () => h('div', { 'data-testid': 'scope-not-found' }) })
/**
 * CMP-261010-1128 AC-1128-40: 詳細が 403/404 のとき、ページは ScopeNotFound を直接描かず、入口判定の部品 ScopeDeniedEntry を描く
 * （入口・取消・見つかりませんの出し分けは部品側。実描画は app/components/ScopeDeniedEntry.spec.ts）。浅いマウントのままスタブで受け、
 * 渡す props（scopeType='TEAM'・slug・verifyDetail は既定の false＝詳細を取り直さない）を属性に写して確かめる。
 */
const DeniedEntry = defineComponent({
  props: { scopeType: { type: String, default: undefined }, slug: { type: String, default: undefined }, verifyDetail: { type: Boolean, default: false } },
  setup: p => () => h('div', { 'data-testid': 'scope-denied-entry', 'data-scope-type': p.scopeType, 'data-slug': p.slug, 'data-verify-detail': String(p.verifyDetail) }),
})
/** 403/404 の描画: ScopeDeniedEntry（チーム・slug a・詳細の取り直しなし）を描き、ScopeNotFound を直接描かない。 */
function expectDeniedEntry(wrapper: ReturnType<typeof mount>) {
  const entry = wrapper.find('[data-testid="scope-denied-entry"]')
  expect(entry.exists(), '詳細の拒否で ScopeDeniedEntry を描いていない（ScopeNotFound からの置き換え漏れ）').toBe(true)
  expect(entry.attributes('data-scope-type')).toBe('TEAM')
  expect(entry.attributes('data-slug')).toBe('a')
  expect(entry.attributes('data-verify-detail')).toBe('false')
  expect(wrapper.find('[data-testid="scope-not-found"]').exists(), 'ゲート拒否で ScopeNotFound を直接描いている').toBe(false)
}

// shallow マウントでスロットが落ちるタブ部品は素通しにして、タブ内の本文（一覧部品など）を観測できるようにする。
const PassThrough = defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) })

const errors: unknown[] = []

async function mountPage(file: string) {
  const page = (await loaderOf(file)()).default
  errors.length = 0
  mocks.route.query = QUERY_FOR[file] ?? {}
  mocks.noScheduleId = Boolean(BODY_EXPECTATIONS[file]?.noScheduleId)
  const wrapper = mount(page, {
    shallow: true,
    global: {
      mocks: { $t: (key: string) => key, $route: mocks.route },
      plugins: [createPinia()],
      stubs: {
        ScopeNotFound: NotFound,
        ScopeDeniedEntry: DeniedEntry,
        ...(file === 'shifts.vue' ? { Tabs: PassThrough, TabPanels: PassThrough, TabPanel: PassThrough } : {}),
        ...(file === 'facilities.vue' ? { FacilityWorkspace: false } : {}),
        ...(file === 'kb.vue' ? { KbWorkspace: false } : {}),
      },
      config: { errorHandler: (e: unknown) => { errors.push(e) } },
    },
  })
  return wrapper
}

function bodyCalls(): number {
  return mocks.api.mock.calls.length + mocks.rawFetch.mock.calls.length
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.parentOrg = true
  setActivePinia(createPinia())
  // 権限 API（useRoleAccess）は成功させ、権限を得た後に走る本文固有の初回取得・本文フォームの描画まで進ませる。
  // 本文の描画に成功応答が必要な一覧は空の結果を返し、それ以外の本文 API は呼び出しだけを観測する。
  mocks.api.mockImplementation(async (url: unknown) => {
    if (typeof url === 'string' && /\/me\/permissions$/.test(url.split('?')[0]!)) {
      return { data: { roleName: 'ADMIN', permissions: ['MANAGE_RECRUITMENTS'], scopeAdmin: true, scopeAdminOrDeputy: true, canGrantAdminOnlyPermissions: true } }
    }
    if (typeof url === 'string' && url.split('?')[0] === '/api/v1/teams/42/facilities') {
      return { data: [] }
    }
    if (typeof url === 'string' && url.split('?')[0]!.endsWith('/attendance/permissions')) {
      return { data: { canView: true, canRecordDaily: true, canRecordPeriod: true } }
    }
    if (typeof url === 'string' && url.split('?')[0]!.endsWith('/attendance/requirements/at-risk')) {
      return { data: [] }
    }
    // 時給設定は取得に失敗すると一覧を出さないので、一覧の3本は空の結果を返す（CMP-261014-1426）。
    if (typeof url === 'string' && /\/(members\/all|shifts\/hourly-rates(\/upcoming)?)$/.test(url.split('?')[0]!)) {
      return { data: [] }
    }
    // 所属解決（useActivityScopeId・useMatchOrgContext 等）は slug a・数値 ID 42 の所属を返し、画面固有の取得まで進ませる。
    if (typeof url === 'string' && url.split('?')[0] === '/api/v1/me/teams') {
      return { data: [{ id: 42, slug: 'a', name: 'テストチーム', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'GENERAL', memberCount: 1, ...(mocks.parentOrg ? { organizationId: 7, organizations: [{ id: 7, slug: 'org-a', name: '親組織' }] } : { organizationId: null, organizations: [] }) }] }
    }
    throw new Error('本文 API の応答は本試験の対象外')
  })
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  vi.stubGlobal('$fetch', mocks.rawFetch)
  vi.stubGlobal('fetch', mocks.rawFetch)
})

describe('台帳の系統 2 を取りこぼさない', () => {
  it('gate の全画面に本文の期待値（表）がある', () => {
    expect(GATE_FILES.filter(f => !BODY_EXPECTATIONS[f])).toEqual([])
    for (const f of GATE_FILES) {
      const e = BODY_EXPECTATIONS[f]!
      // 権限 API の呼び出しだけは本文が成立した証拠にならない。本文固有の API・部品・遷移のどれかが必須。
      const bodySpecificApi = (e.api ?? []).filter(a => a !== PERMISSIONS_API)
      expect(Boolean(e.navigate) || bodySpecificApi.length > 0 || (e.ui?.length ?? 0) > 0, f).toBe(true)
    }
  })

  it('系統 2 の行は gate（本 spec が検証する）か、担当 PR を名指しした pending のどちらか', () => {
    const pending = SYSTEM2_ENTRIES.filter(e => e.handling !== 'gate')
    for (const e of pending) expect(e.handling, e.id).toMatch(/^pending:PR-[A-Za-z0-9]+$/)
    expect(GATE_FILES.length + pending.length).toBe(SYSTEM2_ENTRIES.length)
    expect(GATE_FILES.length).toBeGreaterThan(0)
  })
})

/** 200（ゲート通過）後の本文を、表の期待値で検証する。 */
async function check200(file: string, expectation: BodyExpectation) {
  mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 42 } })
  const wrapper = await mountPage(file)
  await flushPromises()
  expect(errors).toEqual([])
  expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="scope-denied-entry"]').exists()).toBe(false)
  expect(mocks.getTeam).toHaveBeenCalledWith('a')
  const html = wrapper.html()
  if (expectation.navigate) {
    expect(mocks.navigate, 'ゲート通過後に遷移していない（onGateOk の登録漏れ）').toHaveBeenCalled()
  }
  const calls = [...mocks.api.mock.calls, ...mocks.rawFetch.mock.calls].map(c => normalizeCall(c[0]))
  for (const api of expectation.api ?? []) {
    // パスの完全一致（/duties と /duties/today のように前方が同じ別 API を取り違えない）
    expect(calls, `本文の初回取得 ${api} が呼ばれていない（onGateOk の登録漏れ・数値 ID の未解決）`).toContain(api)
  }
  for (const ui of expectation.ui ?? []) {
    expect(html, `本文の部品 ${ui} が描かれていない`).toContain(ui)
  }
  for (const api of expectation.notApi ?? []) {
    expect(calls, `呼ばれてはならない取得 ${api} が呼ばれている`).not.toContain(api)
  }
  for (const ui of expectation.notUi ?? []) {
    expect(html, `描かれてはならない部品 ${ui} が描かれている`).not.toContain(ui)
  }
}

/**
 * 親組織を持たない（単独の）チームで開く画面。試合系は親組織の有無で本文取得の経路が変わる
 * （親組織あり: /organizations/{orgId}/teams/{teamId}/matches、なし: /teams/{teamId}/matches）ため、両ケースを表に持つ。
 * 親組織あり側は BODY_EXPECTATIONS（既定のフィクスチャ）。
 */
const NO_PARENT_ORG_EXPECTATIONS: Record<string, BodyExpectation> = {
  'matches/[matchId]/live.vue': { api: ['/teams/42/matches/1'], notApi: ['/organizations/7/teams/42/matches/1'] },
  'matches/index.vue': { ui: ['match-org-select-stub', 'organizations=""', 'invalid="false"'], notApi: ['/organizations/7/teams/42/matches', '/teams/42/matches'], notUi: ['orgid='] },
  'matches/new.vue': { ui: ['match-org-select-stub', 'organizations=""', 'invalid="false"', 'match.create.submit'], notUi: ['orgid='] },
}

describe.each(GATE_FILES)('%s（AC-0159-88）', (file) => {
  it('403: 入口判定の部品（ScopeDeniedEntry）を出し、本文 API を呼ばない（404 と同一表示。CMP-261010-1128）', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 403 } })
    const wrapper = await mountPage(file)
    await flushPromises()
    expect(errors).toEqual([])
    expectDeniedEntry(wrapper)
    expect(bodyCalls()).toBe(0)
  })

  it('404: 入口判定の部品（ScopeDeniedEntry）を出し、本文 API を呼ばない（CMP-261010-1128）', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 404 } })
    const wrapper = await mountPage(file)
    await flushPromises()
    expect(errors).toEqual([])
    expectDeniedEntry(wrapper)
    expect(bodyCalls()).toBe(0)
  })

  it('判定中: チーム詳細の応答が返るまで本文 API を呼ばない', async () => {
    mocks.getTeam.mockReturnValue(new Promise(() => {}))
    await mountPage(file)
    await flushPromises()
    expect(mocks.getTeam).toHaveBeenCalledWith('a')
    expect(bodyCalls()).toBe(0)
  })

  it('通信失敗（500）: 「見つかりません」にせず、本文 API も呼ばない', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 500 } })
    const wrapper = await mountPage(file)
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="scope-denied-entry"]').exists()).toBe(false)
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
    expect(bodyCalls()).toBe(0)
  })

  it('200: 本文へ進む（判定中・通信失敗の枠に留まらず、onGateOk 経由で初回取得が走る／子の本文を描く）', async () => {
    await check200(file, BODY_EXPECTATIONS[file]!)
  })
})

describe.each(Object.keys(NO_PARENT_ORG_EXPECTATIONS))('%s（AC-0159-88・親組織なしの単独チーム）', (file) => {
  it('200: 親組織が無いときの本文取得（または orgId を渡さない）を検証する', async () => {
    mocks.parentOrg = false
    await check200(file, NO_PARENT_ORG_EXPECTATIONS[file]!)
  })
})

/**
 * CMP-261010-1128 AC-1128-40（陣立て書 §2.1-9 (c)）: 台帳の gate 117 件のテンプレートを照合し、ゲート拒否の表示を
 * ScopeDeniedEntry へ置き換えたことを確かめる（表示の実行時の検証は上の 403/404 ケース。こちらは置き換え漏れの静的な網羅）。
 * 拒否表示の条件式は変えない（3 種: gateState === 'notFound'・state === 'notFound'・teamAccess === 'notFound'）。
 * ゲートと無関係な ScopeNotFound（例: settings/billing.vue の非所属・権限取得の拒否）は残してよい。
 */
const pageSources = import.meta.glob<string>('../../../app/pages/teams/*/**/*.vue', { query: '?raw', import: 'default', eager: true })
const sourceOf = (file: string): string => {
  const key = Object.keys(pageSources).find(k => k.endsWith('/pages/teams/[slug]/' + file))
  if (!key) throw new Error('page not found: ' + file)
  return pageSources[key]!
}
const GATE_DENIED_CONDITION = /v-(?:else-)?if="(?:gateState|state|teamAccess) === 'notFound'"/
/** テンプレート中の `<Tag ...>`（複数行の属性を含む開始タグ）を抜き出す。 */
const openingTags = (src: string, tag: string): string[] => src.match(new RegExp(`<${tag}\\b[^>]*>`, 'g')) ?? []

describe('台帳 gate 全件のテンプレート照合（CMP-261010-1128 AC-1128-40）', () => {
  it.each(GATE_FILES)('%s: ゲート拒否の表示が ScopeDeniedEntry（scope-type="TEAM"・slug を渡す）で、ScopeNotFound をゲート拒否に使っていない', (file) => {
    // 台帳の gate は 118 件（直下 52・下位ディレクトリ 66。陣立て書 E12 の 117 件 + CMP-261226-0551 の提出の画面）
    expect(GATE_FILES).toHaveLength(118)
    const src = sourceOf(file)
    const denied = openingTags(src, 'ScopeDeniedEntry').filter(t => GATE_DENIED_CONDITION.test(t))
    expect(denied, 'ゲート拒否の条件で描く ScopeDeniedEntry がちょうど 1 つ').toHaveLength(1)
    expect(denied[0]).toMatch(/\bscope-type="TEAM"/)
    expect(denied[0]).toMatch(/:slug="[^"]+"/)
    expect(denied[0], '経路 (c) は詳細の拒否が確定済み。verify-detail を付けない').not.toMatch(/verify-detail/)
    expect(openingTags(src, 'ScopeNotFound').filter(t => GATE_DENIED_CONDITION.test(t)), 'ゲート拒否に ScopeNotFound が残っている').toEqual([])
  })
})
