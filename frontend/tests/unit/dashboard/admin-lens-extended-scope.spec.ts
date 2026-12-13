// @vitest-environment nuxt
/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: 管理者レンズの範囲外カード（支払・通報・予約サマリ・予算）は、
 * BE のウィジェット一覧（GET /api/v1/dashboard/widgets。閉鎖中は範囲外キーを載せない）に載ったときだけ描画する。
 * 閉鎖中・一覧の取得失敗・取得中は描画せず、範囲外の単品 API（閉鎖中は 403 FEATURE_GATE_001）も呼ばない。
 *
 * 業務アラートは、BE が閉鎖中に new_reservations を省略したら新規予約の行を出さず、合計にも足さない。
 */
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import DashboardAdminWidgetGrid from '~/components/dashboard/DashboardAdminWidgetGrid.vue'
import DashboardAdminBusinessAlertWidget from '~/components/dashboard/DashboardAdminBusinessAlertWidget.vue'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

vi.setConfig({ testTimeout: 30000 })

const m = vi.hoisted(() => ({
  api: vi.fn(),
  getAdminActionRequired: vi.fn(),
  getAdminPaymentSummary: vi.fn(),
  getAdminBusinessAlert: vi.fn(),
  getAdminReportStats: vi.fn(),
  getAdminMemberStats: vi.fn(),
  getAdminReservationSummary: vi.fn(),
  getAdminBudgetSummary: vi.fn(),
  listModules: vi.fn(),
}))

mockNuxtImport('useApi', () => () => m.api)
mockNuxtImport('useScopeTabApi', () => () => ({
  getAdminActionRequired: m.getAdminActionRequired,
  getAdminPaymentSummary: m.getAdminPaymentSummary,
  getAdminBusinessAlert: m.getAdminBusinessAlert,
  getAdminReportStats: m.getAdminReportStats,
  getAdminMemberStats: m.getAdminMemberStats,
  getAdminReservationSummary: m.getAdminReservationSummary,
  getAdminBudgetSummary: m.getAdminBudgetSummary,
}))
mockNuxtImport('useAdminDashboardApi', () => () => ({ listModules: m.listModules }))

/** 範囲外の単品 API（閉鎖中は BE が 403 FEATURE_GATE_001 を返す）。 */
const EXTENDED_FETCHERS = {
  TEAM: [m.getAdminReportStats, m.getAdminReservationSummary, m.getAdminBudgetSummary],
  ORGANIZATION: [m.getAdminPaymentSummary, m.getAdminReportStats, m.getAdminBudgetSummary],
} as const
/** BE が開いているときに一覧へ載せる範囲外の管理者キー。 */
const EXTENDED_ADMIN_KEYS = {
  TEAM: ['ADMIN_TEAM_REPORTS', 'ADMIN_TEAM_RESERVATIONS', 'ADMIN_TEAM_BUDGET'],
  ORGANIZATION: ['ADMIN_ORG_PAYMENTS', 'ADMIN_ORG_REPORTS', 'ADMIN_ORG_BUDGET'],
} as const
/** 範囲外カードの目印（読み込めば出る data-testid の接頭辞）。 */
const EXTENDED_TESTIDS = {
  TEAM: ['admin-reports-', 'admin-reservations-', 'admin-budget-'],
  ORGANIZATION: ['admin-payments-', 'admin-reports-', 'admin-budget-'],
} as const

/** BE のウィジェット一覧の応答を決める。null は取得失敗。 */
let widgetList: string[] | null = []

class ImmediateIntersectionObserver {
  constructor(private readonly cb: IntersectionObserverCallback) {}
  observe(el: Element) {
    this.cb([{ isIntersecting: true, target: el } as IntersectionObserverEntry], this as unknown as IntersectionObserver)
  }

  disconnect() {}
  unobserve() {}
  takeRecords() { return [] }
}

beforeEach(() => {
  // 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開・機能別キーは全 ON にして従来の導線を検証する（閉鎖中・未取得は下の「閉鎖状態が開でないとき」で検証する）。
  const store = useFeatureFlagStore()
  store.closureState = 'open'
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
  vi.clearAllMocks()
  vi.stubGlobal('IntersectionObserver', ImmediateIntersectionObserver)
  widgetList = []
  m.api.mockImplementation(async (url: string) => {
    if (url === '/api/v1/dashboard/widgets') {
      if (widgetList === null) throw new Error('widgets fetch failed')
      return { data: widgetList.map((widgetKey, i) => ({ widgetKey, visible: true, sortOrder: i })) }
    }
    return { data: [] }
  })
  m.getAdminActionRequired.mockResolvedValue({ domains: [], totalPending: 0 })
  m.getAdminPaymentSummary.mockResolvedValue({ unsettledCount: 1, overdueCount: 0 })
  m.getAdminBusinessAlert.mockResolvedValue({ unreadInquiries: 2 })
  m.getAdminReportStats.mockResolvedValue({ pendingCount: 1, reviewingCount: 0 })
  m.getAdminMemberStats.mockResolvedValue({ totalMembers: 3, activeMembers: 2, newThisMonth: 1 })
  m.getAdminReservationSummary.mockResolvedValue({ pendingCount: 1, todayCount: 0 })
  m.getAdminBudgetSummary.mockResolvedValue({
    hasFiscalYear: true, allocationAmount: 100, actualAmount: 50, remaining: 50, overBudgetCategoryCount: 0,
  })
  m.listModules.mockResolvedValue([])
})

afterEach(() => {
  vi.unstubAllGlobals()
})

async function settle() {
  for (let i = 0; i < 4; i++) {
    await flushPromises()
    await vi.dynamicImportSettled()
  }
  await flushPromises()
}

async function mountGrid(scopeType: 'TEAM' | 'ORGANIZATION') {
  const wrapper = await mountSuspended(DashboardAdminWidgetGrid, { props: { scopeType, slug: 'scope-a', scopeId: 42 } })
  await settle()
  return wrapper
}

function hasTestIdPrefix(html: string, prefix: string) {
  return html.includes(`data-testid="${prefix}`)
}

describe('管理者レンズ: 範囲外カードは BE のウィジェット一覧に従う', () => {
  it.each(['TEAM', 'ORGANIZATION'] as const)('%s 閉鎖中（一覧に範囲外キーが無い）: 範囲外カードを描画せず、範囲外 API を呼ばない', async (scopeType) => {
    widgetList = scopeType === 'TEAM' ? ['ADMIN_TEAM_MEMBERS', 'TEAM_NOTICES'] : ['ADMIN_ORG_MEMBERS', 'ORG_NOTICES']
    const wrapper = await mountGrid(scopeType)
    // 一覧は数値のスコープ ID で引く（slug は渡さない）
    expect(m.api).toHaveBeenCalledWith('/api/v1/dashboard/widgets', expect.objectContaining({
      query: { scopeType: scopeType === 'TEAM' ? 'team' : 'organization', scopeId: 42 },
    }))
    for (const fetcher of EXTENDED_FETCHERS[scopeType]) expect(fetcher).not.toHaveBeenCalled()
    for (const prefix of EXTENDED_TESTIDS[scopeType]) expect(hasTestIdPrefix(wrapper.html(), prefix), prefix).toBe(false)
    // 範囲内のカード（メンバー統計・業務アラート）は残る
    expect(m.getAdminMemberStats).toHaveBeenCalled()
    expect(m.getAdminBusinessAlert).toHaveBeenCalled()
    wrapper.unmount()
  })

  it.each(['TEAM', 'ORGANIZATION'] as const)('%s 開（一覧に範囲外キーがある）: 範囲外カードを描画し、API を呼ぶ', async (scopeType) => {
    widgetList = [...EXTENDED_ADMIN_KEYS[scopeType]]
    const wrapper = await mountGrid(scopeType)
    for (const fetcher of EXTENDED_FETCHERS[scopeType]) expect(fetcher).toHaveBeenCalledWith(...(fetcher === m.getAdminPaymentSummary || fetcher === m.getAdminReservationSummary ? ['scope-a'] : [scopeType, 'scope-a']))
    for (const prefix of EXTENDED_TESTIDS[scopeType]) expect(hasTestIdPrefix(wrapper.html(), prefix), prefix).toBe(true)
    wrapper.unmount()
  })

  it('一覧の取得に失敗したら範囲外カードを出さず（fail-closed）、失敗を画面に出す', async () => {
    widgetList = null
    const wrapper = await mountGrid('ORGANIZATION')
    for (const fetcher of EXTENDED_FETCHERS.ORGANIZATION) expect(fetcher).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="admin-lens-widget-list-failed"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('一覧の取得中は範囲外カードを出さない', async () => {
    let resolve!: (v: unknown) => void
    m.api.mockImplementation((url: string) => url === '/api/v1/dashboard/widgets'
      ? new Promise((r) => { resolve = r })
      : Promise.resolve({ data: [] }))
    const wrapper = await mountGrid('TEAM')
    for (const fetcher of EXTENDED_FETCHERS.TEAM) expect(fetcher).not.toHaveBeenCalled()
    resolve({ data: EXTENDED_ADMIN_KEYS.TEAM.map(widgetKey => ({ widgetKey, visible: true, sortOrder: 0 })) })
    await settle()
    expect(m.getAdminReservationSummary).toHaveBeenCalledWith('scope-a')
    wrapper.unmount()
  })
})

describe('業務アラート: BE が閉鎖中に新規予約を省略したら行ごと隠す', () => {
  it('new_reservations 省略: 新規予約の行を出さず、合計は未読問い合わせだけ', async () => {
    m.getAdminBusinessAlert.mockResolvedValue({ unreadInquiries: 2 })
    const wrapper = await mountSuspended(DashboardAdminBusinessAlertWidget, { props: { scopeType: 'TEAM', slug: 'scope-a' } })
    await settle()
    expect(wrapper.find('[data-testid="admin-alert-reservations-TEAM"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="admin-alert-total-TEAM"]').text()).toBe('2')
    expect(wrapper.get('[data-testid="admin-alert-inquiries-TEAM"]').text()).toBe('2')
    // 予約（範囲外）のページへ誘導しない
    expect(wrapper.get('[data-testid="admin-alert-link-TEAM"]').attributes('href')).toBe('/teams/scope-a/admin')
    wrapper.unmount()
  })

  it('new_reservations あり（開）: 行を出し、合計に足す', async () => {
    m.getAdminBusinessAlert.mockResolvedValue({ newReservations: 3, unreadInquiries: 2 })
    const wrapper = await mountSuspended(DashboardAdminBusinessAlertWidget, { props: { scopeType: 'TEAM', slug: 'scope-a' } })
    await settle()
    expect(wrapper.get('[data-testid="admin-alert-reservations-TEAM"]').text()).toBe('3')
    expect(wrapper.get('[data-testid="admin-alert-total-TEAM"]').text()).toBe('5')
    expect(wrapper.get('[data-testid="admin-alert-link-TEAM"]').attributes('href')).toBe('/teams/scope-a/reservations')
    wrapper.unmount()
  })

  it.each(['closed', 'unknown'] as const)('閉鎖状態 %s では、BE が新規予約を返しても予約ページ（範囲外）へ誘導せず管理コンソールへ向ける', async (state) => {
    useFeatureFlagStore().closureState = state
    m.getAdminBusinessAlert.mockResolvedValue({ newReservations: 3, unreadInquiries: 2 })
    const wrapper = await mountSuspended(DashboardAdminBusinessAlertWidget, { props: { scopeType: 'TEAM', slug: 'scope-a' } })
    await settle()
    expect(wrapper.get('[data-testid="admin-alert-link-TEAM"]').attributes('href')).toBe('/teams/scope-a/admin')
    wrapper.unmount()
  })
})
