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
 */

const getDashboard = vi.fn()
const listModules = vi.fn()
const getFeedbacks = vi.fn()
const apiMock = vi.fn()

vi.mock('~/composables/useAdminDashboardApi', () => ({
  useAdminDashboardApi: () => ({ getDashboard, listModules, toggleModule: vi.fn() }),
}))
vi.mock('~/composables/useAdminReportApi', () => ({
  useAdminReportApi: () => ({
    getFeedbacks,
    respondToFeedback: vi.fn(),
    updateFeedbackStatus: vi.fn(),
  }),
}))
vi.mock('~/composables/useAdminScopeGuard', () => ({ useAdminScopeGuard: () => undefined }))
mockNuxtImport('useApi', () => () => apiMock)

async function settle() {
  await new Promise((resolve) => setTimeout(resolve, 0))
  await new Promise((resolve) => setTimeout(resolve, 0))
}

beforeEach(() => {
  getDashboard.mockReset().mockResolvedValue({})
  listModules.mockReset().mockResolvedValue([])
  getFeedbacks.mockReset().mockResolvedValue({ data: [] })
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
