// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, onMounted, ref, toRef } from 'vue'
import { useSupporterManagement } from './useSupporterManagement'
import SupporterApplicationList from '~/components/supporter/SupporterApplicationList.vue'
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
  markIfDenied: vi.fn((_e?: unknown) => false),
}))
const markIfDenied = mocks.markIfDenied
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
vi.mock('~/composables/useScopeNotFound', () => ({ useScopeNotFound: () => ({ markIfDenied: (e: unknown) => mocks.markIfDenied(e) }) }))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => api() }))
vi.mock('~/composables/useOrganizationApi', () => ({ useOrganizationApi: () => api() }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: mocks.handleApiError }) }))
vi.mock('~/composables/useDatetime', () => ({ useDatetime: () => ({ formatDate: (d: string) => d }) }))
vi.stubGlobal('useDatetime', () => ({ formatDate: (d: string) => d }))
vi.stubGlobal('useTeamApi', api)
vi.stubGlobal('useOrganizationApi', api)
vi.stubGlobal('useScopeNotFound', () => ({ markIfDenied: (e: unknown) => mocks.markIfDenied(e) }))
vi.stubGlobal('useNotification', () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: mocks.handleApiError }))
vi.mock('vue-i18n', async importOriginal => ({ ...await importOriginal<typeof import('vue-i18n')>(), useI18n: () => ({ t: (k: string) => k }) }))
vi.stubGlobal('useI18n', () => ({ t: (k: string) => k }))
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('toRef', toRef)
vi.stubGlobal('onMounted', onMounted)

const app = (id: number) => ({ id, userId: id, fullName: `u${id}`, avatarUrl: null, message: null, status: 'PENDING' as const, createdAt: '2026-01-01T00:00:00Z' })
const page = (ids: number[], p: number, totalPages: number) => ({ data: ids.map(app), meta: { page: p, size: ids.length, total: 0, totalPages } })
const range = (from: number, n: number) => Array.from({ length: n }, (_, i) => from + i)

function setup(options: { scopeNotFoundOnDenied?: boolean } = {}) {
  let out!: ReturnType<typeof useSupporterManagement>
  mount(defineComponent({
    setup() {
      out = useSupporterManagement(ref<'team' | 'organization'>('team'), ref('s'), options)
      return () => h('div')
    },
  }))
  return out
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.getApps.mockReset()
  mocks.markIfDenied.mockReset()
  mocks.markIfDenied.mockImplementation(() => false)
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
  /** 実件数から totalPages を算出する（50 件/頁）。 */
  const pageOf = (ids: number[], p: number, total: number) =>
    page(ids.slice(p * 50, p * 50 + 50), p, Math.ceil(total / 50))
  const fail = () => Object.assign(new Error('503'), { statusCode: 503 })

  async function loadTwoPagesThenFailAfterReject(total: number) {
    const all = range(1, total)
    mocks.getApps.mockResolvedValueOnce(pageOf(all, 0, total))
    const m = setup()
    await m.init()
    mocks.getApps.mockResolvedValueOnce(pageOf(all, 1, total))
    await m.loadMoreApplications()
    expect(m.pendingApplications.value).toHaveLength(100)
    mocks.getApps.mockResolvedValueOnce(pageOf(all, 0, total))
    mocks.getApps.mockRejectedValueOnce(fail())
    await m.reject(1)
    await flushPromises()
    expect(m.applicationsError.value).toBe(true)
    expect(m.hasMoreApplications.value).toBe(false)
    mocks.getApps.mockClear()
    await m.loadMoreApplications()
    expect(mocks.getApps).not.toHaveBeenCalled()
    return { m, rest: all.slice(1) }
  }

  it('101 件で 1 件却下 → 失敗中は追加取得できず、再試行後は 100 件・hasMore=false・ID 101 が一覧にある', async () => {
    const { m, rest } = await loadTwoPagesThenFailAfterReject(101)
    mocks.getApps.mockResolvedValueOnce(pageOf(rest, 0, rest.length))
    mocks.getApps.mockResolvedValueOnce(pageOf(rest, 1, rest.length))
    await m.retryApplications()
    expect(m.applicationsError.value).toBe(false)
    expect(m.pendingApplications.value).toHaveLength(100)
    expect(m.pendingApplications.value.some(a => a.id === 101)).toBe(true)
    expect(m.hasMoreApplications.value).toBe(false)
  })

  it('102 件で 1 件却下 → 再試行後は 100 件・hasMore=true で、さらに表示で ID 102 に届く', async () => {
    const { m, rest } = await loadTwoPagesThenFailAfterReject(102)
    mocks.getApps.mockResolvedValueOnce(pageOf(rest, 0, rest.length))
    mocks.getApps.mockResolvedValueOnce(pageOf(rest, 1, rest.length))
    await m.retryApplications()
    expect(m.pendingApplications.value).toHaveLength(100)
    expect(m.hasMoreApplications.value).toBe(true)
    mocks.getApps.mockResolvedValueOnce(pageOf(rest, 2, rest.length))
    await m.loadMoreApplications()
    expect(m.pendingApplications.value.some(a => a.id === 102)).toBe(true)
    expect(m.pendingApplications.value).toHaveLength(101)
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
    expect(w.text()).not.toContain('scope_detail.supporters.pending_empty')

    mocks.getApps.mockResolvedValueOnce(page([], 0, 0))
    await w.find('[data-testid="supporter-applications-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(false)
    // 正常な 0 件は従来どおり案内を出す
    expect(w.text()).toContain('scope_detail.supporters.pending_empty')
  })

  it('自動承認 ON で初回の取得が失敗しても、エラーと再試行は残る。再試行で PENDING が取れれば一覧が出る', async () => {
    mocks.getSettings.mockResolvedValue({ data: { autoApprove: true } })
    mocks.getApps.mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    const w = mountPanel()
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(true)
    expect(w.text()).not.toContain('scope_detail.supporters.pending_empty')

    mocks.getApps.mockResolvedValueOnce(page([7], 0, 1))
    await w.find('[data-testid="supporter-applications-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="supporter-applications-error"]').exists()).toBe(false)
    expect(w.text()).toContain('u7')
  })
})

describe('全選択の判定と排他（実際の一覧）', () => {
  const stubs = {
    Checkbox: { props: ['modelValue', 'disabled'], emits: ['change'], template: '<input type="checkbox" :checked="modelValue" :disabled="disabled" @change="$emit(\'change\')" />' },
    Button: { props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
    Avatar: true, Badge: true, LoadingBounce: true,
  }
  const mountList = (over: Record<string, unknown>) => mount(SupporterApplicationList, {
    props: { applications: [app(1), app(2)], loading: false, selectedIds: [], processingIds: [], bulkApproving: false, ...over },
    global: { stubs, mocks: { $t: (k: string) => k } },
  })

  it('処理中 ID を除く全件が選択済みなら、全選択のチェックは true（処理中 1 を除いて [2] 選択）', () => {
    const w = mountList({ processingIds: [1], selectedIds: [2] })
    expect((w.findAll('input[type="checkbox"]')[0]!.element as HTMLInputElement).checked).toBe(true)
  })

  it('却下中の全選択 → 処理中を除いて選択 → 再押下で解除', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    mocks.reject.mockReturnValueOnce(new Promise<void>(() => {}))
    void m.reject(1)
    m.toggleSelectAll()
    expect(m.selectedApplicationIds.value).toEqual([2])
    m.toggleSelectAll()
    expect(m.selectedApplicationIds.value).toEqual([])
  })

  it('一括承認中は全選択チェックが disabled で、toggleSelectAll も拒否する', async () => {
    const w = mountList({ bulkApproving: true })
    expect(w.findAll('input[type="checkbox"]')[0]!.attributes('disabled')).toBeDefined()
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelect(1)
    mocks.bulk.mockReturnValueOnce(new Promise<void>(() => {}))
    void m.bulkApprove()
    m.toggleSelectAll()
    expect(m.selectedApplicationIds.value).toEqual([1])
  })
})

describe('他の管理者が先に処理した申請の失敗（SUPPORTER_004 / 409）', () => {
  const processed = () => Object.assign(new Error('409'), { statusCode: 409, code: 'SUPPORTER_004' })

  it('承認が処理済みエラーなら、一覧を取り直して行が消え、選択からも外れる。再承認の要求は出ない', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2, 3], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelect(1)
    m.toggleSelect(2)
    mocks.approve.mockRejectedValueOnce(processed())
    mocks.getApps.mockResolvedValueOnce(page([2, 3], 0, 1))
    await m.approve(1)
    expect(mocks.handleApiError).toHaveBeenCalled()
    expect(mocks.approve).toHaveBeenCalledTimes(1)
    expect(m.pendingApplications.value.map(a => a.id)).toEqual([2, 3])
    expect(m.selectedApplicationIds.value).toEqual([2])
  })

  it('却下が処理済みエラーでも同様に行が消える', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    mocks.reject.mockRejectedValueOnce(processed())
    mocks.getApps.mockResolvedValueOnce(page([2], 0, 1))
    await m.reject(1)
    expect(mocks.reject).toHaveBeenCalledTimes(1)
    expect(m.pendingApplications.value.map(a => a.id)).toEqual([2])
  })

  it('一括承認が処理済み混在で全体失敗しても、取り直し後に残りだけを再度一括承認できる', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2, 3], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelectAll()
    expect(m.selectedApplicationIds.value).toEqual([1, 2, 3])
    mocks.bulk.mockRejectedValueOnce(processed())
    mocks.getApps.mockResolvedValueOnce(page([2, 3], 0, 1))
    await m.bulkApprove()
    expect(mocks.bulk).toHaveBeenCalledTimes(1)
    expect(m.bulkApproving.value).toBe(false)
    expect(m.selectedApplicationIds.value).toEqual([2, 3])
    expect(m.canBulkApprove.value).toBe(true)
    mocks.getApps.mockResolvedValueOnce(page([], 0, 0))
    await m.bulkApprove()
    expect(mocks.bulk).toHaveBeenCalledTimes(2)
    expect(mocks.bulk).toHaveBeenLastCalledWith('s', [2, 3])
  })

  it('取り直しも失敗したら、一覧・選択を保持し、エラー状態で再試行できる', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    m.toggleSelect(2)
    mocks.approve.mockRejectedValueOnce(processed())
    mocks.getApps.mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    await m.approve(1)
    expect(m.applicationsError.value).toBe(true)
    expect(m.pendingApplications.value.map(a => a.id)).toEqual([1, 2])
    expect(m.selectedApplicationIds.value).toEqual([2])
    mocks.getApps.mockResolvedValueOnce(page([2], 0, 1))
    await m.retryApplications()
    expect(m.applicationsError.value).toBe(false)
    expect(m.pendingApplications.value.map(a => a.id)).toEqual([2])
  })

  it('承認が通信断で失敗し取り直しも失敗しても、同じエラートーストを重ねない（取り直しの失敗は applicationsError で示す）', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    mocks.handleApiError.mockClear()
    const net = () => Object.assign(new Error('network'), { statusCode: 0 })
    mocks.approve.mockRejectedValueOnce(net())
    mocks.getApps.mockRejectedValueOnce(net())
    await m.approve(1)
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
    expect(m.applicationsError.value).toBe(true)
  })

  it('409 の後に取り直しが 503 でも、トーストは処理の失敗 1 件のみ。失敗は applicationsError と再試行で示す', async () => {
    mocks.getApps.mockResolvedValueOnce(page([1, 2], 0, 1))
    const m = setup()
    await m.init()
    mocks.handleApiError.mockClear()
    mocks.approve.mockRejectedValueOnce(processed())
    mocks.getApps.mockRejectedValueOnce(Object.assign(new Error('503'), { statusCode: 503 }))
    await m.approve(1)
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
    expect(mocks.handleApiError.mock.calls[0]![1]).toBe('サポーター承認')
    expect(m.applicationsError.value).toBe(true)
  })

  it('保留中の古い「さらに表示」が 403 で失敗しても、後の取り直しの成功は覆らず、通知もしない', async () => {
    mocks.getApps.mockResolvedValueOnce(page(range(1, 50), 0, 2))
    const m = setup({ scopeNotFoundOnDenied: true })
    await m.init()
    mocks.markIfDenied.mockImplementation(() => true)
    let rejectMore!: (e: unknown) => void
    mocks.getApps.mockReturnValueOnce(new Promise((_, rej) => { rejectMore = rej }))
    const more = m.loadMoreApplications()
    mocks.approve.mockRejectedValueOnce(processed())
    mocks.getApps.mockResolvedValueOnce(page(range(2, 49), 0, 1))
    await m.approve(1)
    expect(m.applicationsError.value).toBe(false)
    mocks.handleApiError.mockClear()
    markIfDenied.mockClear()
    rejectMore(Object.assign(new Error('403'), { statusCode: 403 }))
    await more
    expect(markIfDenied).not.toHaveBeenCalled()
    expect(mocks.handleApiError).not.toHaveBeenCalled()
    expect(m.applicationsError.value).toBe(false)
    expect(m.pendingApplications.value).toHaveLength(49)
  })
})
