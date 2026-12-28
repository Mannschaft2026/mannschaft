import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import DashboardPage from '~/pages/admin/dashboard.vue'
import FeedbacksPage from '~/pages/admin/feedbacks.vue'
import PermissionGroupsPage from '~/pages/admin/permission-groups.vue'

/**
 * CMP-261123-2129: 管理画面の admin API は scopeType・scopeId が必須（BE は欠落で 400）。
 *
 * 壊れていたこと:
 *  - feedbacks / permission-groups は scopeType・scopeId を付けずに呼び、権限の有無に関わらず 400 になっていた。
 *  - dashboard は個人スコープ（scopeId なし）だと load() が何もせず、loading が true のまま永久スピナーだった。
 *
 * 契約: スコープが決まる画面だけ scopeType（TEAM / ORGANIZATION）・scopeId を付けて呼ぶ。
 *       個人スコープでは API を呼ばず、スピナーを出さず、対象外の案内を出す。
 *
 * テストケース一覧:
 *  AAP-DASH-001: dashboard 個人スコープ → 案内・スピナー無し・API 呼ばない
 *  AAP-FB-001 / AAP-PG-001: 個人スコープ → 案内・API 呼ばない
 *  AAP-FB-002 / AAP-PG-002: チームスコープ → scopeType=TEAM, scopeId 付きで呼ぶ
 *  AAP-FB-003 / AAP-PG-003: 組織スコープ → scopeType=ORGANIZATION, scopeId 付きで呼ぶ
 *  AAP-DASH-002 / 003: dashboard はチーム／組織スコープで読み込みが完了する（スピナーが残らず本文が出る）
 *  AAP-PG-004: permission-groups の複製は POST /{id}/duplicate（BE はスコープ query を受け取らない）
 *  AAP-PG-005: permission-groups の割り当ては PATCH /{id}/assign/{userId} に scopeType・scopeId を付ける
 */

const getDashboard = vi.fn()
const getModuleCatalog = vi.fn()
const getFeedbacks = vi.fn()
const apiMock = vi.fn()

vi.mock('~/composables/useAdminDashboardApi', () => ({
  useAdminDashboardApi: () => ({ getDashboard, getModuleCatalog, toggleModule: vi.fn() }),
}))
vi.mock('~/composables/useAdminReportApi', () => ({
  useAdminReportApi: () => ({
    getFeedbacks,
    respondToFeedback: vi.fn(),
    updateFeedbackStatus: vi.fn(),
  }),
}))
// 入口ガードは別の番人で検査する。ここでは通した状態（ready=true）にし、読み込みの起動だけ実物を使う。
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const { ref } = await import('vue')
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})
mockNuxtImport('useApi', () => () => apiMock)
// permission-groups の操作はスコープの ADMIN 本人だけ（CMP-261211-1354）。所属の slug を返し、/me/permissions で可否を得る。
mockNuxtImport('useMyAffiliationLookup', () => () => ({
  findMyAffiliation: vi.fn(async () => ({ slug: 'scope-slug', role: 'ADMIN' })),
}))

async function settle() {
  await new Promise((resolve) => setTimeout(resolve, 0))
  await new Promise((resolve) => setTimeout(resolve, 0))
}

beforeEach(() => {
  getDashboard.mockReset().mockResolvedValue({})
  getModuleCatalog.mockReset().mockResolvedValue({ modules: [] })
  getFeedbacks.mockReset().mockResolvedValue({ data: [], meta: { total: 0, page: 0, size: 20, totalPages: 0 } })
  apiMock.mockReset().mockResolvedValue({ data: [] })
})

describe('pages/admin/dashboard — 個人スコープ', () => {
  it('AAP-DASH-001: 案内を出し、スピナーも API 呼び出しも無い', async () => {
    useScopeStore().setPersonalScope()
    const wrapper = await mountSuspended(DashboardPage)
    await settle()
    expect(wrapper.find('[data-testid="personal-scope-unsupported"]').exists()).toBe(true)
    expect(wrapper.findComponent({ name: 'PageLoading' }).exists()).toBe(false)
    expect(getDashboard).not.toHaveBeenCalled()
  })
})

describe.each([
  ['AAP-DASH-002', 'team', '7', (s: ReturnType<typeof useScopeStore>) => s.setTeamScope(7, 'テストチーム')],
  ['AAP-DASH-003', 'organization', '9', (s: ReturnType<typeof useScopeStore>) => s.setOrganizationScope(9, 'テスト組織')],
])('pages/admin/dashboard — %s', (_id, type, id, setScope) => {
  it(`${type}スコープで getDashboard / getModuleCatalog を呼び、読み込みが完了する`, async () => {
    setScope(useScopeStore())
    getDashboard.mockResolvedValue({ totalMembers: 12 })
    const wrapper = await mountSuspended(DashboardPage)
    await settle()
    expect(getDashboard).toHaveBeenCalledWith(type, id)
    expect(getModuleCatalog).toHaveBeenCalledWith(type, id)
    expect(wrapper.findComponent({ name: 'PageLoading' }).exists()).toBe(false)
    expect(wrapper.find('[data-testid="personal-scope-unsupported"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="dashboard-summary-totalMembers"]').text()).toContain('12')
  })
})

const cases = [
  {
    name: 'FB',
    page: FeedbacksPage,
    calls: () => getFeedbacks.mock.calls,
    scoped: (call: unknown[], type: string, id: number) =>
      expect(call[0]).toMatchObject({ scopeType: type, scopeId: id }),
  },
  {
    name: 'PG',
    page: PermissionGroupsPage,
    calls: () => apiMock.mock.calls,
    scoped: (call: unknown[], type: string, id: number) => {
      expect(call[0]).toBe('/api/v1/admin/permission-groups')
      expect((call[1] as { query: unknown }).query).toMatchObject({ scopeType: type, scopeId: id })
    },
  },
]

describe.each(cases)(
  'pages/admin $name — scopeType・scopeId 必須の admin API',
  ({ name, page, calls, scoped }) => {
    it(`AAP-${name}-001: 個人スコープでは案内を出し API を呼ばない`, async () => {
      useScopeStore().setPersonalScope()
      const wrapper = await mountSuspended(page)
      await settle()
      expect(wrapper.find('[data-testid="personal-scope-unsupported"]').exists()).toBe(true)
      expect(wrapper.findComponent({ name: 'PageLoading' }).exists()).toBe(false)
      expect(calls()).toHaveLength(0)
    })

    it(`AAP-${name}-002: チームスコープでは scopeType=TEAM と scopeId を付けて呼ぶ`, async () => {
      useScopeStore().setTeamScope(7, 'テストチーム')
      await mountSuspended(page)
      await settle()
      expect(calls().length).toBeGreaterThan(0)
      scoped(calls()[0]!, 'TEAM', 7)
    })

    it(`AAP-${name}-003: 組織スコープでは scopeType=ORGANIZATION と scopeId を付けて呼ぶ`, async () => {
      useScopeStore().setOrganizationScope(9, 'テスト組織')
      await mountSuspended(page)
      await settle()
      expect(calls().length).toBeGreaterThan(0)
      scoped(calls()[0]!, 'ORGANIZATION', 9)
    })
  },
)

describe('pages/admin permission-groups — 複製・割り当てのパラメータ', () => {
  const group = { id: 3, name: 'G', description: null, targetRole: 'MEMBER', permissions: [], memberCount: 0, createdAt: '2026-01-01T00:00:00' }
  /** 一覧は group を返し、/me/permissions はスコープの ADMIN 本人（canGrantAdminOnlyPermissions=true）として返す。 */
  const asScopeAdmin = (url: string) => Promise.resolve(String(url).includes('/me/permissions')
    ? { data: { roleName: 'ADMIN', permissions: [], canGrantAdminOnlyPermissions: true } }
    : { data: [group] })
  type PageVm = {
    duplicateGroup: (g: { id: number }) => Promise<void>
    openAssign: (g: { id: number }) => void
    assignUserId: number | null
    assignToUser: () => Promise<void>
  }

  it('AAP-PG-004: 複製は POST /api/v1/admin/permission-groups/{id}/duplicate', async () => {
    useScopeStore().setTeamScope(7, 'テストチーム')
    apiMock.mockImplementation(asScopeAdmin)
    const wrapper = await mountSuspended(PermissionGroupsPage)
    await settle()
    apiMock.mockClear()
    await (wrapper.vm as unknown as PageVm).duplicateGroup({ id: 3 })
    // 1 件目は送る直前の照合（一覧の取り直し）。
    expect(String(apiMock.mock.calls[0]![0])).toBe('/api/v1/admin/permission-groups')
    expect(apiMock.mock.calls[1]).toEqual(['/api/v1/admin/permission-groups/3/duplicate', { method: 'POST' }])
  })

  it('AAP-PG-005: 割り当ては PATCH /{id}/assign/{userId} に scopeType・scopeId を付ける', async () => {
    useScopeStore().setOrganizationScope(9, 'テスト組織')
    apiMock.mockImplementation(asScopeAdmin)
    const wrapper = await mountSuspended(PermissionGroupsPage)
    await settle()
    apiMock.mockClear()
    const vm = wrapper.vm as unknown as PageVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 55
    await vm.assignToUser()
    // 1 件目は送る直前の照合（一覧の取り直し）。
    expect(String(apiMock.mock.calls[0]![0])).toBe('/api/v1/admin/permission-groups')
    const call = apiMock.mock.calls[1]!
    expect(call[0]).toBe('/api/v1/admin/permission-groups/3/assign/55')
    expect(call[1]).toMatchObject({ method: 'PATCH', query: { scopeType: 'ORGANIZATION', scopeId: 9 } })
  })
})
