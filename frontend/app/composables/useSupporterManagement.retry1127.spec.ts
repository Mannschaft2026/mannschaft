// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, onMounted, ref, toRef } from 'vue'
import { useSupporterManagement } from './useSupporterManagement'
import SupporterManagementPanel from '~/components/SupporterManagementPanel.vue'

/**
 * CMP-261010-1127 検分 中④: PENDING の再取得が途中で失敗しても、一覧を無通知で消さない。
 * 失敗と正常な 0 件を区別し、エラー通知と再試行導線を出す。自動承認 ON でもパネルが消えない。
 */
const mocks = vi.hoisted(() => ({
  getApps: vi.fn(),
  getSupporters: vi.fn(),
  getSettings: vi.fn(),
  approve: vi.fn(),
  reject: vi.fn(),
  handleApiError: vi.fn(),
}))
function api() {
  return {
    getSupporterApplications: mocks.getApps,
    getSupporters: mocks.getSupporters,
    getSupporterSettings: mocks.getSettings,
    updateSupporterSettings: vi.fn(),
    approveSupporterApplication: mocks.approve,
    rejectSupporterApplication: mocks.reject,
    bulkApproveSupporterApplications: vi.fn(),
  }
}
vi.mock('~/composables/useScopeNotFound', () => ({ useScopeNotFound: () => ({ markIfDenied: () => false }) }))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => api() }))
vi.mock('~/composables/useOrganizationApi', () => ({ useOrganizationApi: () => api() }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: mocks.handleApiError }) }))
vi.stubGlobal('useTeamApi', api)
vi.stubGlobal('useOrganizationApi', api)
vi.stubGlobal('useScopeNotFound', () => ({ markIfDenied: () => false }))
vi.stubGlobal('useNotification', () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: mocks.handleApiError }))
vi.stubGlobal('useI18n', () => ({ t: (k: string) => k }))
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('toRef', toRef)
vi.stubGlobal('onMounted', onMounted)

const app = (id: number) => ({ id, userId: id, fullName: `u${id}`, avatarUrl: null, message: null, status: 'PENDING' as const, createdAt: '2026-01-01T00:00:00Z' })
const page = (ids: number[], p: number, totalPages: number) => ({ data: ids.map(app), meta: { page: p, size: ids.length, total: 0, totalPages } })
const range = (from: number, n: number) => Array.from({ length: n }, (_, i) => from + i)

function setup() {
  let out!: ReturnType<typeof useSupporterManagement>
  mount(defineComponent({
    setup() {
      out = useSupporterManagement(ref<'team' | 'organization'>('team'), ref('s'))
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
})

describe('再取得の途中失敗', () => {
  it('101 件（2 ページ）を読んだ後に 1 件却下し、再取得の 2 ページ目が失敗しても、一覧・選択を消さずに通知し、再試行で戻せる', async () => {
    mocks.getApps
      .mockResolvedValueOnce(page(range(1, 50), 0, 3))
      .mockResolvedValueOnce(page(range(51, 50), 1, 3))
    const m = setup()
    await m.init()
    await m.loadMoreApplications()
    expect(m.pendingApplications.value).toHaveLength(100)
    m.toggleSelect(60)

    // 却下後の再取得: 1 ページ目は成功・2 ページ目が失敗
    mocks.getApps
      .mockResolvedValueOnce(page(range(2, 50), 0, 3))
      .mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    await m.reject(1)
    await flushPromises()
    expect(m.applicationsError.value).toBe(true)
    expect(mocks.handleApiError).toHaveBeenCalled()
    expect(m.pendingApplications.value).toHaveLength(100)
    expect(m.selectedApplicationIds.value).toEqual([60])
    expect(m.hasMoreApplications.value).toBe(true)

    // 再試行（読み込み済みのページまで取り直す）
    mocks.getApps
      .mockResolvedValueOnce(page(range(2, 50), 0, 3))
      .mockResolvedValueOnce(page(range(52, 49), 1, 3))
    await m.retryApplications()
    expect(m.applicationsError.value).toBe(false)
    expect(m.pendingApplications.value).toHaveLength(99)
  })

  it('最初の取得の失敗も 0 件とは区別する（エラー状態になり、再試行で戻る）', async () => {
    mocks.getApps.mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    const m = setup()
    await m.init()
    expect(m.applicationsError.value).toBe(true)
    expect(m.pendingApplications.value).toHaveLength(0)
    mocks.getApps.mockResolvedValueOnce(page([5], 0, 1))
    await m.retryApplications()
    expect(m.applicationsError.value).toBe(false)
    expect(m.pendingApplications.value.map(a => a.id)).toEqual([5])
  })
})

describe('パネル', () => {
  it('自動承認 ON でも、取得に失敗したらエラーと再試行を出し、一覧の枠を消さない', async () => {
    mocks.getSettings.mockResolvedValue({ data: { autoApprove: true } })
    mocks.getApps.mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    const w = mount(SupporterManagementPanel, {
      props: { scopeType: 'team', scopeId: 's' },
      global: {
        mocks: { $t: (k: string) => k },
        stubs: {
          ToggleSwitch: true,
          SupporterListGrid: true,
          Button: { props: ['label'], emits: ['click'], template: '<button @click="$emit(\'click\')">{{ label }}</button>' },
          SupporterApplicationList: { template: '<div data-testid="app-list" />' },
        },
      },
    })
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="app-list"]').exists()).toBe(true)

    mocks.getApps.mockResolvedValueOnce(page([7], 0, 1))
    await w.find('[data-testid="supporter-applications-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(false)
  })
})
