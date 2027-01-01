// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, onMounted, ref, toRef } from 'vue'
import { useSupporterManagement } from './useSupporterManagement'
import SupporterManagementPanel from '~/components/SupporterManagementPanel.vue'

/**
 * CMP-261010-1127 AC-1127-31: サポーター管理パネルの申請一覧。
 *
 * 試練が定める契約:
 * - 申請一覧は `getSupporterApplications(scopeId, { page, size, status: 'PENDING' })` で取得する（BE の AC-1127-22 の絞り込み）。
 * - `loadMoreApplications()` で次のページを読み、`hasMoreApplications` は meta.totalPages で決める。
 * - `toggleSelectAll()` は読み込み済みの PENDING の先頭 100 件まで（BulkApproveRequest の上限）。
 * - `canBulkApprove` は選択が 1〜100 件のときだけ true。
 * - 承認・却下・取り直しの後は、残っている PENDING に無い ID を選択から外す。
 * - パネルは自動承認の設定に関係なく PENDING があれば申請一覧を出す。
 */
const mocks = vi.hoisted(() => ({
  getApps: vi.fn(),
  getSupporters: vi.fn(),
  getSettings: vi.fn(),
  approve: vi.fn(),
  reject: vi.fn(),
  bulk: vi.fn(),
}))
function api() {
  return {
  getSupporterApplications: mocks.getApps,
  getSupporters: mocks.getSupporters,
  getSupporterSettings: mocks.getSettings,
  updateSupporterSettings: vi.fn(),
  approveSupporterApplication: mocks.approve,
  rejectSupporterApplication: mocks.reject,
  bulkApproveSupporterApplications: mocks.bulk,
  }
}
vi.mock('~/composables/useScopeNotFound', () => ({ useScopeNotFound: () => ({ markIfDenied: () => false }) }))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => api() }))
vi.mock('~/composables/useOrganizationApi', () => ({ useOrganizationApi: () => api() }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: vi.fn() }) }))
vi.stubGlobal('useTeamApi', api)
vi.stubGlobal('useOrganizationApi', api)
vi.stubGlobal('useScopeNotFound', () => ({ markIfDenied: () => false }))
vi.stubGlobal('useNotification', () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: vi.fn() }))
vi.mock('vue-i18n', async importOriginal => ({ ...await importOriginal<typeof import('vue-i18n')>(), useI18n: () => ({ t: (k: string) => k }) }))
vi.stubGlobal('useI18n', () => ({ t: (k: string) => k }))
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('toRef', toRef)
vi.stubGlobal('onMounted', onMounted)

interface App { id: number, userId: number, fullName: string, avatarUrl: null, message: null, status: 'PENDING', createdAt: string }
const app = (id: number): App => ({ id, userId: id, fullName: `u${id}`, avatarUrl: null, message: null, status: 'PENDING', createdAt: '2026-01-01T00:00:00Z' })
const page = (ids: number[], p: number, totalPages: number) => ({ data: ids.map(app), meta: { page: p, size: ids.length, total: 0, totalPages } })
const range = (from: number, n: number) => Array.from({ length: n }, (_, i) => from + i)

type Api = ReturnType<typeof useSupporterManagement> & {
  loadMoreApplications?: () => Promise<void>
  hasMoreApplications?: { value: boolean }
  canBulkApprove?: { value: boolean }
}
function setup(scope: 'team' | 'organization' = 'team'): Api {
  let out!: Api
  mount(defineComponent({
    setup() {
      out = useSupporterManagement(ref(scope), ref('s')) as Api
      return () => h('div')
    },
  }))
  return out
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.getApps.mockReset()
  mocks.getSupporters.mockResolvedValue({ data: [] })
  mocks.getSettings.mockResolvedValue({ data: { autoApprove: false } })
  mocks.approve.mockResolvedValue({})
  mocks.reject.mockResolvedValue({})
  mocks.bulk.mockResolvedValue({})
})

describe('AC-1127-31: 申請一覧の取得', () => {
  it.each(['team', 'organization'] as const)('%s: status=PENDING で取得し、さらに表示で次のページを足す', async (scope) => {
    mocks.getApps.mockResolvedValueOnce(page(range(1, 50), 0, 2)).mockResolvedValueOnce(page([99], 1, 2))
    const m = setup(scope)
    await m.init()
    expect(mocks.getApps.mock.calls[0]![1]).toMatchObject({ page: 0, status: 'PENDING' })
    expect(m.hasMoreApplications?.value).toBe(true)
    await m.loadMoreApplications!()
    expect(mocks.getApps.mock.calls[1]![1]).toMatchObject({ page: 1, status: 'PENDING' })
    expect(m.pendingApplications.value.map(a => a.id)).toContain(99)
    expect(m.pendingApplications.value).toHaveLength(51)
    expect(m.hasMoreApplications?.value).toBe(false)
  })
})

describe('AC-1127-31: 一括承認の上限 100 件', () => {
  it('全選択は先頭 100 件まで。100 件は送れる', async () => {
    mocks.getApps.mockResolvedValueOnce(page(range(1, 101), 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelectAll()
    expect(m.selectedApplicationIds.value).toEqual(range(1, 100))
    expect(m.canBulkApprove?.value).toBe(true)
  })

  it('101 件選ぶと一括承認を押せない', async () => {
    mocks.getApps.mockResolvedValueOnce(page(range(1, 101), 0, 1))
    const m = setup()
    await m.init()
    for (const id of range(1, 101)) m.toggleSelect(id)
    expect(m.selectedApplicationIds.value).toHaveLength(101)
    expect(m.canBulkApprove?.value).toBe(false)
  })
})

describe('AC-1127-31: 処理後の選択の整理', () => {
  it('承認の後、残っている PENDING に無い ID を選択から外す', async () => {
    mocks.getApps
      .mockResolvedValueOnce(page([1, 2, 3], 0, 1))
      .mockResolvedValueOnce(page([3], 0, 1)) // 承認後の取り直し（2 は別の管理者が処理済み）
    const m = setup()
    await m.init()
    m.toggleSelect(2)
    m.toggleSelect(3)
    await m.approve(1)
    await flushPromises()
    expect(m.selectedApplicationIds.value).toEqual([3])
  })

  it('却下の後も同じ', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1)).mockResolvedValueOnce(page([], 0, 0))
    const m = setup()
    await m.init()
    m.toggleSelect(2)
    await m.reject(1)
    await flushPromises()
    expect(m.selectedApplicationIds.value).toEqual([])
  })
})

describe('AC-1127-31: パネルは自動承認 ON でも PENDING を出す', () => {
  it('autoApprove=true でも残った PENDING の一覧を出す', async () => {
    mocks.getSettings.mockResolvedValue({ data: { autoApprove: true } })
    mocks.getApps.mockResolvedValue(page([7], 0, 1))
    const w = mount(SupporterManagementPanel, {
      props: { scopeType: 'team', scopeId: 's' },
      global: {
        mocks: { $t: (k: string) => k },
        stubs: {
          ToggleSwitch: true,
          SupporterListGrid: true,
          SupporterApplicationList: { props: ['applications'], template: '<div data-testid="app-list">{{ applications.length }}</div>' },
        },
      },
    })
    await flushPromises()
    expect(w.find('[data-testid="app-list"]').exists()).toBe(true)
    expect(w.get('[data-testid="app-list"]').text()).toBe('1')
  })
})
