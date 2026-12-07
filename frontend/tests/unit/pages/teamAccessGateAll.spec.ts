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
 * 初回取得を画面自身では行わず、子コンポーネント（API 合成関数を持つ部品）に任せている画面。
 * ここに載せた画面は 200 で「本文の子コンポーネントが描かれる」ことを、それ以外は「初回の本文 API が呼ばれる」ことを検証する。
 */
const CHILD_DRIVEN_BODY = new Set<string>([
  'admin/reservations.vue',
  'admin/settings.vue',
  'advertiser/messaging-campaigns/new.vue',
  'advertiser/operational-campaigns/[campaignId]/edit.vue',
  'advertiser/operational-campaigns/index.vue',
  'advertiser/operational-campaigns/new.vue',
  'advertiser/rate-simulator.vue',
  'advertiser/register.vue',
  'coin-toss.vue',
  'files.vue',
  'homerooms.vue',
  'index.vue',
  'jobs/new.vue',
  'market/index.vue',
  'matching.vue',
  'member-cards.vue',
  'member-fields.vue',
  'parking.vue',
  'settings/confirmable-notifications.vue',
  'settings/faq-settings.vue',
  'signage.vue',
  'webhooks.vue',
  'workflows/[requestId].vue',
])
const REDIRECT_ON_OK = new Set<string>(['friends.vue'])
const GATE_FILES = SYSTEM2_ENTRIES.filter(e => e.handling === 'gate').map(e => e.file)

const mocks = vi.hoisted(() => ({
  getTeam: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  handleApiError: vi.fn(),
  api: vi.fn(),
  rawFetch: vi.fn(),
  route: {
    path: '/teams/a/x',
    query: {},
    hash: '',
    params: new Proxy({} as Record<string, string>, { get: (_t, k) => (k === 'slug' ? 'a' : '1') }),
  },
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, tn: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useErrorReport', () => () => ({ capture: vi.fn() }))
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
mockNuxtImport('useHead', () => () => undefined)
mockNuxtImport('useScopeNotFound', () => () => ({
  notFound: { value: false }, markIfDenied: () => false, markDenied: () => undefined, reset: () => undefined,
}))
mockNuxtImport('useRouter', () => () => ({ push: vi.fn(), replace: vi.fn(), back: vi.fn() }))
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
    team: { value: null }, displayName: { value: '' }, effectiveViewerRole: { value: null },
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

const errors: unknown[] = []

async function mountPage(file: string) {
  const page = (await loaderOf(file)()).default
  errors.length = 0
  const wrapper = mount(page, {
    shallow: true,
    global: { mocks: { $t: (key: string) => key, $route: mocks.route }, plugins: [createPinia()], stubs: { ScopeNotFound: NotFound }, config: { errorHandler: (e: unknown) => { errors.push(e) } } },
  })
  return wrapper
}

function bodyCalls(): number {
  return mocks.api.mock.calls.length + mocks.rawFetch.mock.calls.length
}

beforeEach(() => {
  vi.clearAllMocks()
  setActivePinia(createPinia())
  mocks.api.mockRejectedValue(new Error('本文 API の応答は本試験の対象外'))
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  vi.stubGlobal('$fetch', mocks.rawFetch)
  vi.stubGlobal('fetch', mocks.rawFetch)
})

describe('台帳の系統 2 を取りこぼさない', () => {
  it('系統 2 の行は gate（本 spec が検証する）か、担当 PR を名指しした pending のどちらか', () => {
    const pending = SYSTEM2_ENTRIES.filter(e => e.handling !== 'gate')
    for (const e of pending) expect(e.handling, e.id).toMatch(/^pending:PR-[A-Za-z0-9]+$/)
    expect(GATE_FILES.length + pending.length).toBe(SYSTEM2_ENTRIES.length)
    expect(GATE_FILES.length).toBeGreaterThan(0)
  })
})

describe.each(GATE_FILES)('%s（AC-0159-88）', (file) => {
  it('403: 「見つかりません」を出し、本文 API を呼ばない（404 と同一表示）', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 403 } })
    const wrapper = await mountPage(file)
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(bodyCalls()).toBe(0)
  })

  it('404: 「見つかりません」を出し、本文 API を呼ばない', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 404 } })
    const wrapper = await mountPage(file)
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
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
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
    expect(bodyCalls()).toBe(0)
  })

  it('200: 本文へ進む（判定中・通信失敗の枠に留まらず、onGateOk 経由で初回取得が走る／子の本文を描く）', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 42 } })
    const wrapper = await mountPage(file)
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.getTeam).toHaveBeenCalledWith('a')
    const html = wrapper.html()
    // ゲートの判定中（LoadingBounce）・通信失敗（DashboardErrorState）の枠のままではない
    expect(html).not.toContain('loadingbounce-stub')
    expect(html).not.toContain('dashboarderrorstate-stub')
    if (REDIRECT_ON_OK.has(file)) {
      // 描く本文を持たず、ゲート通過後に別画面へ遷移する旧 URL の救済画面
      expect(mocks.navigate, 'ゲート通過後に遷移していない（onGateOk の登録漏れ）').toHaveBeenCalled()
    }
    else if (CHILD_DRIVEN_BODY.has(file)) {
      // 初回取得を子コンポーネントが持つ画面: 本文（子コンポーネント）が描かれている
      expect(html, '本文の子コンポーネントが描かれていない').toMatch(/-stub/)
    }
    else {
      // 初回取得を画面自身が持つ画面: onGateOk の登録漏れなら本文 API が 1 度も呼ばれない
      expect(bodyCalls(), 'ゲート通過後に初回の本文 API が呼ばれていない（onGateOk の登録漏れ）').toBeGreaterThan(0)
    }
  })
})
