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
  bulk: vi.fn(),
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
    bulkApproveSupporterApplications: mocks.bulk,
  }
}
vi.mock('~/composables/useScopeNotFound', () => ({ useScopeNotFound: () => ({ markIfDenied: () => false }) }))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => api() }))
vi.mock('~/composables/useOrganizationApi', () => ({ useOrganizationApi: () => api() }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: mocks.handleApiError }) }))
vi.mock('~/composables/useDatetime', () => ({ useDatetime: () => ({ formatDate: (d: string) => d }) }))
vi.stubGlobal('useDatetime', () => ({ formatDate: (d: string) => d }))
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
  mocks.bulk.mockResolvedValue({})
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
    // 却下に成功した 1 は外れ、未処理の申請と選択は残る
    expect(m.pendingApplications.value).toHaveLength(99)
    expect(m.selectedApplicationIds.value).toEqual([60])
    // 再取得の失敗中は「さらに表示」を出さない（再試行の成功後に再開）
    expect(m.hasMoreApplications.value).toBe(false)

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

describe('処理済みの申請は再取得が失敗しても旧一覧と選択から外れる（AC-31）', () => {
  const fail503 = () => Object.assign(new Error('503'), { statusCode: 503 })

  it('選択 [1,2] → 1 を却下 → 再取得失敗 → 一覧と選択は [2] のみで、一括承認の送信も [2]', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelect(1)
    m.toggleSelect(2)
    mocks.getApps.mockRejectedValueOnce(fail503())
    await m.reject(1)
    await flushPromises()
    expect(m.applicationsError.value).toBe(true)
    expect(m.pendingApplications.value.map(a => a.id)).toEqual([2])
    expect(m.selectedApplicationIds.value).toEqual([2])
    expect(m.canBulkApprove.value).toBe(true)
    mocks.getApps.mockRejectedValue(fail503())
    await m.bulkApprove()
    expect(mocks.bulk).toHaveBeenCalledWith('s', [2])
  })

  it('承認でも同じ（承認した ID は再取得の失敗後も一覧・選択に残らない）', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelect(1)
    m.toggleSelect(2)
    mocks.getApps.mockRejectedValueOnce(fail503())
    await m.approve(1)
    await flushPromises()
    expect(m.pendingApplications.value.map(a => a.id)).toEqual([2])
    expect(m.selectedApplicationIds.value).toEqual([2])
  })

  it('一括承認した ID も、再取得の失敗後に旧一覧へ残らない', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2, 3], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelect(1)
    m.toggleSelect(2)
    mocks.getApps.mockRejectedValueOnce(fail503())
    await m.bulkApprove()
    await flushPromises()
    expect(mocks.bulk).toHaveBeenCalledWith('s', [1, 2])
    expect(m.pendingApplications.value.map(a => a.id)).toEqual([3])
    expect(m.selectedApplicationIds.value).toEqual([])
  })
})

describe('処理中の申請と一括承認の排他（AC-31）', () => {
  it('個別却下の処理中の ID は、チェック・全選択・一括承認の対象にならない', async () => {
    mocks.getApps.mockResolvedValue(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    let resolveReject!: () => void
    mocks.reject.mockReturnValueOnce(new Promise<void>((res) => { resolveReject = res }))
    const pending = m.reject(1)
    expect(m.processingIds.value).toEqual([1])
    m.toggleSelect(1)
    expect(m.selectedApplicationIds.value).toEqual([])
    m.toggleSelectAll()
    expect(m.selectedApplicationIds.value).toEqual([2])
    // 処理中の ID が選択に混じっていれば一括承認は押せない
    m.selectedApplicationIds.value = [1, 2]
    expect(m.canBulkApprove.value).toBe(false)
    await m.bulkApprove()
    expect(mocks.bulk).not.toHaveBeenCalled()
    // 同じ申請への二重の個別操作も受け付けない
    await m.approve(1)
    expect(mocks.approve).not.toHaveBeenCalled()
    resolveReject()
    await pending
  })

  it('個別処理を始めると、その ID は選択から外れる。残りの一括承認は [2] だけ送る', async () => {
    mocks.getApps.mockResolvedValue(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelect(1)
    m.toggleSelect(2)
    mocks.reject.mockReturnValueOnce(new Promise<void>(() => {}))
    void m.reject(1)
    expect(m.selectedApplicationIds.value).toEqual([2])
    await m.bulkApprove()
    expect(mocks.bulk).toHaveBeenCalledWith('s', [2])
  })

  it('一括承認中は個別の承認・却下・チェックを受け付けない', async () => {
    mocks.getApps.mockResolvedValue(page([1, 2, 3], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelect(1)
    m.toggleSelect(2)
    let resolveBulk!: () => void
    mocks.bulk.mockReturnValueOnce(new Promise<void>((res) => { resolveBulk = res }))
    const pending = m.bulkApprove()
    expect(m.bulkApproving.value).toBe(true)
    await m.approve(1)
    await m.reject(2)
    m.toggleSelect(3)
    expect(mocks.approve).not.toHaveBeenCalled()
    expect(mocks.reject).not.toHaveBeenCalled()
    expect(m.selectedApplicationIds.value).toEqual([1, 2])
    resolveBulk()
    await pending
  })
})

describe('再取得の失敗中は「さらに表示」を抑止する', () => {
  it('101 件で 1 件却下 → 再取得失敗の間は追加取得できず、再試行の成功後に再開して ID 101 が抜けない', async () => {
    mocks.getApps.mockResolvedValueOnce(page(range(1, 50), 0, 3))
    const m = setup()
    await m.init()
    mocks.getApps.mockResolvedValueOnce(page(range(51, 50), 1, 3))
    await m.loadMoreApplications()
    expect(m.pendingApplications.value).toHaveLength(100)
    mocks.getApps.mockResolvedValueOnce(page(range(1, 50), 0, 3))
    mocks.getApps.mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    await m.reject(1)
    await flushPromises()
    expect(m.applicationsError.value).toBe(true)
    expect(m.hasMoreApplications.value).toBe(false)
    mocks.getApps.mockClear()
    await m.loadMoreApplications()
    expect(mocks.getApps).not.toHaveBeenCalled()
    // 再試行（読み込み済み範囲の再取得）が成功すると、繰り上がった ID 101 も入り、さらに表示が再開できる
    mocks.getApps.mockResolvedValueOnce(page(range(2, 50), 0, 3))
    mocks.getApps.mockResolvedValueOnce(page(range(52, 50), 1, 3))
    await m.retryApplications()
    expect(m.applicationsError.value).toBe(false)
    expect(m.pendingApplications.value).toHaveLength(100)
    expect(m.hasMoreApplications.value).toBe(true)
  })
})

describe('パネル', () => {
  const mountPanel = () => mount(SupporterManagementPanel, {
    props: { scopeType: 'team', scopeId: 's' },
    global: {
      mocks: { $t: (k: string) => k },
      stubs: {
        ToggleSwitch: true,
        SupporterListGrid: true,
        Badge: true,
        Checkbox: true,
        Avatar: true,
        LoadingBounce: true,
        Button: { props: ['label'], emits: ['click'], template: '<button @click="$emit(\'click\')">{{ label }}</button>' },
      },
    },
  })

  it('初回の取得が失敗したら、エラーと再試行だけを出し、「承認待ちの申請はありません」は出さない（実際の一覧を通す）', async () => {
    mocks.getSettings.mockResolvedValue({ data: { autoApprove: false } })
    mocks.getApps.mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    const w = mountPanel()
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(true)
    expect(w.text()).not.toContain('承認待ちの申請はありません')

    mocks.getApps.mockResolvedValueOnce(page([], 0, 0))
    await w.find('[data-testid="supporter-applications-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(false)
    // 正常な 0 件は従来どおり案内を出す
    expect(w.text()).toContain('承認待ちの申請はありません')
  })

  it('自動承認 ON で初回の取得が失敗しても、エラーと再試行は残る。再試行で PENDING が取れれば一覧が出る', async () => {
    mocks.getSettings.mockResolvedValue({ data: { autoApprove: true } })
    mocks.getApps.mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    const w = mountPanel()
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(true)
    expect(w.text()).not.toContain('承認待ちの申請はありません')

    mocks.getApps.mockResolvedValueOnce(page([7], 0, 1))
    await w.find('[data-testid="supporter-applications-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(false)
    expect(w.text()).toContain('u7')
  })
})
