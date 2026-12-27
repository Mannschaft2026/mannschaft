import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ScopeGuideContent from '~/components/ScopeGuideContent.vue'
import AdminDashboardPage from '~/pages/admin/dashboard.vue'
import SystemAdminIndexPage from '~/pages/system-admin/index.vue'
import { GATE_ROUTE_MAP, type ClosureState } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

// BE の表示版は閉鎖状態に合わせて返す（setClosure が切り替える）
const guideCatalog = vi.hoisted(() => ({ view: 'CLOSED' as 'OPEN' | 'CLOSED' }))

/**
 * 先行リリース A4-2 T4（CMP-261201-2347）: 管理系の画面にある範囲外（閉鎖先）への導線は、
 * 閉鎖中・閉鎖状態が未取得のときは出さず、閉鎖が開のときだけ従来どおり出す（AC-1/2/4）。
 */
function setClosure(state: ClosureState) {
  const store = useFeatureFlagStore()
  store.closureState = state
  guideCatalog.view = state === 'open' ? 'OPEN' : 'CLOSED'
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
}

// --- ScopeGuideContent（課金プランへの導線）と admin/dashboard（モジュール一覧） ---
mockNuxtImport('useAdminDashboardApi', () => () => ({
  getModuleCatalog: vi.fn().mockResolvedValue({ modules: [], planLimit: 3, enabledCount: 1 }),
  getModuleCatalogWithView: vi.fn(async () => ({
    data: { modules: [], planLimit: 3, enabledCount: 1 },
    view: guideCatalog.view,
  })),
  getDashboard: vi.fn().mockResolvedValue({}),
  toggleModule: vi.fn(),
}))
mockNuxtImport('useStorageUsageApi', () => () => ({ getMyStorageUsage: vi.fn().mockResolvedValue([]) }))

// --- admin/dashboard ---
mockNuxtImport('useAdminScopeGuard', () => () => ({ ready: ref(true) }))
mockNuxtImport('useScopeStore', () => () => ({ current: { type: 'team', id: 't1' }, loadFromStorage: vi.fn() }))

// --- system-admin/index ---
const empty = { data: [] }
mockNuxtImport('useSystemAdminApi', () => () => ({
  getModerationDashboard: vi.fn().mockResolvedValue({ data: null }),
  getErrorReportStats: vi.fn().mockResolvedValue({ data: null }),
  getBatchLogs: vi.fn().mockResolvedValue(empty),
  getWarningReReviews: vi.fn().mockResolvedValue(empty),
  getUnflagRequests: vi.fn().mockResolvedValue(empty),
}))

// 子コンポーネント（SystemAdminSecurityScanCard / SystemAdminBatchSummary）と起動プラグイン
// （extended-scope-closure / feature-flags）が実 API（localhost:8080）へ fetch しないよう、API 層をモックする。
// 未モックだと失敗ログがテストファイル終了後に出て EnvironmentTeardownError の原因になる。
mockNuxtImport('useSecurityScanApi', () => () => ({
  fetchStatus: vi.fn().mockResolvedValue({ data: { conclusion: 'SUCCESS', runUrl: null, runAt: null } }),
}))
mockNuxtImport('useSystemAdminBatchApi', () => () => ({
  listBatches: vi.fn().mockResolvedValue({ data: [] }),
  getStatus: vi.fn().mockResolvedValue({ data: null }),
  getHistory: vi.fn().mockResolvedValue({ data: [], meta: { total: 0, page: 0, size: 10, totalPages: 0 } }),
  trigger: vi.fn(),
}))
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: vi.fn().mockResolvedValue([]),
  getAnonymousFlags: vi.fn().mockResolvedValue([]),
}))

const PLANS = 'a[href^="/billing/plans"]'

describe('ScopeGuideContent（プランを見るリンク）', () => {
  beforeEach(() => setClosure('unknown'))

  async function mountGuide() {
    const wrapper = await mountSuspended(ScopeGuideContent, { props: { scopeType: 'team', slug: 'fc' } })
    await flushPromises()
    return wrapper
  }

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では課金プランへのリンクを描かない', async (state) => {
    setClosure(state)
    const wrapper = await mountGuide()
    expect(wrapper.find('[data-testid="scope-guide"]').exists()).toBe(true)
    expect(wrapper.find(PLANS).exists()).toBe(false)
  })

  it('閉鎖が開なら課金プランへのリンクを出す', async () => {
    setClosure('open')
    const wrapper = await mountGuide()
    expect(wrapper.find(PLANS).exists()).toBe(true)
  })
})

/** 文言を日本語で確かめるため、describe の間だけ表示言語を固定する。 */
function useJapanese() {
  let restoreLocale: () => Promise<void>
  beforeAll(async () => {
    const { $i18n } = useNuxtApp()
    const initialLocale = $i18n.locale.value
    restoreLocale = () => $i18n.setLocale(initialLocale)
    await $i18n.setLocale('ja')
  }, 60_000)
  afterAll(() => restoreLocale())
}

describe('pages/admin/dashboard.vue（通報管理タブ）', () => {
  useJapanese()

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では通報管理タブを出さない', async (state) => {
    setClosure(state)
    const wrapper = await mountSuspended(AdminDashboardPage)
    await flushPromises()
    expect(wrapper.text()).toContain('モジュール管理')
    expect(wrapper.text()).not.toContain('通報管理')
  })

  it('閉鎖が開なら通報管理タブを出す', async () => {
    setClosure('open')
    const wrapper = await mountSuspended(AdminDashboardPage)
    await flushPromises()
    expect(wrapper.text()).toContain('通報管理')
  })
})

describe('pages/system-admin/index.vue（モデレーションの「すべて表示」）', () => {
  const MODERATION = 'a[href="/admin/moderation"]'
  useJapanese()

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s ではモデレーションへのリンクを出さず、パネルは残す', async (state) => {
    setClosure(state)
    const wrapper = await mountSuspended(SystemAdminIndexPage)
    await flushPromises()
    expect(wrapper.text()).toContain('再審査待ち')
    expect(wrapper.find(MODERATION).exists()).toBe(false)
  })

  it('閉鎖が開ならモデレーションへのリンクを出す', async () => {
    setClosure('open')
    const wrapper = await mountSuspended(SystemAdminIndexPage)
    await flushPromises()
    expect(wrapper.find(MODERATION).exists()).toBe(true)
  })
})
