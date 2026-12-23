import { describe, it, expect, beforeEach, vi } from 'vitest'
import { ref } from 'vue'
import type { TransitionAlertResponse } from '~/types/school'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'

dayjs.extend(utc)
dayjs.extend(timezone)

/**
 * CMP-261001-0630 検分1巡目 P2:
 *   - 権限照会が「照会中 / 拒否 / 取得失敗」のあいだは、学校出欠の教員用4画面から一覧 API を呼ばない
 *   - 取得失敗は「権限がありません」ではなく、再試行可能なエラー状態として区別して出す
 *   - 照会が成功し該当権限が true のときだけ一覧を取得する（対照）
 */
const mockGetPermissions = vi.fn()
const handleApiError = vi.fn()

const loadRecords = vi.fn()
const loadCandidates = vi.fn()
const loadDailyStartCandidates = vi.fn()
const loadPeriodStartCandidates = vi.fn()
const loadMonthlyStatistics = vi.fn()
const loadTermStatistics = vi.fn()
const downloadCsv = vi.fn()
const loadAlerts = vi.fn()
const transitionAlerts = ref<TransitionAlertResponse[]>([])
const dailyFailed = ref(false)
const loadTeamNotices = vi.fn()
const acknowledgeNotice = vi.fn()
const applyNotice = vi.fn()
const submitRollCall = vi.fn()
const submitPeriodAttendance = vi.fn()
const startCandidates = ref<{ items: Array<{ studentUserId: number; displayName: string; record: null }>; total: number; size: number } | null>(null)
const conflict = ref(false)
const rosterLoading = ref(false)
const lastSummary = ref<unknown>(null)

vi.mock('~/composables/useAttendancePermissionsApi', () => ({
  useAttendancePermissionsApi: () => ({ getPermissions: mockGetPermissions }),
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError, handleError: handleApiError }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 't1' } }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useDailyRollCall', () => () => ({
  records: ref([]),
  loadFailed: dailyFailed,
  loading: rosterLoading,
  submitting: ref(false),
  lastSummary,
  forbidden: ref(false),
  loadRecords,
  startCandidates,
  conflict,
  resetForScope: vi.fn(),
  loadStartCandidates: loadDailyStartCandidates,
  submitRollCall,
}))
mockNuxtImport('useFamilyAttendanceNotice', () => () => ({
  noticeList: ref(null), loading: ref(false), processing: ref(false),
  loadTeamNotices, acknowledge: acknowledgeNotice, apply: applyNotice,
}))
mockNuxtImport('usePeriodAttendance', () => () => ({
  candidates: ref([]),
  loading: rosterLoading,
  submitting: ref(false),
  lastSummary,
  forbidden: ref(false),
  loadCandidates,
  startCandidates,
  conflict,
  resetForScope: vi.fn(),
  loadStartCandidates: loadPeriodStartCandidates,
  submitPeriodAttendance,
}))
mockNuxtImport('useAttendanceStatistics', () => () => ({
  monthlyStats: ref(null),
  termStats: ref(null),
  loadingMonthly: ref(false),
  loadingTerm: ref(false),
  exporting: ref(false),
  loadMonthlyStatistics,
  loadTermStatistics,
  downloadCsv,
}))
mockNuxtImport('useTransitionAlert', () => () => ({
  alerts: transitionAlerts,
  loading: ref(false),
  unresolvedCount: ref(0),
  totalCount: ref(0),
  loadAlerts,
}))

const stubs = {
  DailyRollCallSheet: true,
  PeriodAttendanceSheet: true,
  MonthlyAttendanceStatsChart: true,
  TransitionAlertBanner: true,
  BackButton: true,
  PageLoading: true,
}

const ALL_TRUE = { teamId: 1, canView: true, canRecordDaily: true, canRecordPeriod: true }
const ALL_FALSE = { teamId: 1, canView: false, canRecordDaily: false, canRecordPeriod: false }

async function flush(): Promise<void> {
  // チーム判定（useTeamAccessGate）の非同期を含めて流し切る
  await flushPromises()
}

type Wrapper = Awaited<ReturnType<typeof mountSuspended>>
type PageCase = {
  name: string
  load: () => Promise<{ default: object }>
  listMock: ReturnType<typeof vi.fn>
  /** 利用者が一覧取得につながる操作を行う（権限未確定でも発火しうる経路をすべて叩く） */
  act: (w: Wrapper) => Promise<void>
}

const pages: PageCase[] = [
  {
    name: '保護者連絡',
    load: () => import('~/pages/teams/[slug]/school-attendance/notices.vue'),
    listMock: loadTeamNotices,
    act: async (w) => { await (w.vm as unknown as { onDateChange: () => Promise<void> }).onDateChange() },
  },
  {
    name: '日次出欠',
    load: () => import('~/pages/teams/[slug]/school-attendance/daily-roll-call.vue'),
    listMock: loadDailyStartCandidates,
    act: async (w) => {
      ;(w.vm as unknown as { selectedDate: string }).selectedDate = '2026-01-02'
      const input = w.find('[data-testid="daily-roll-call-date"]')
      if (input.exists()) await input.trigger('change')
    },
  },
  {
    name: '時限出欠',
    load: () => import('~/pages/teams/[slug]/school-attendance/period-attendance.vue'),
    listMock: loadPeriodStartCandidates,
    act: async (w) => {
      const vm = w.vm as unknown as { selectedDate: string; selectedPeriod: number }
      vm.selectedDate = '2026-01-02'
      vm.selectedPeriod = 3
    },
  },
  {
    name: '統計',
    load: () => import('~/pages/teams/[slug]/school-attendance/statistics.vue'),
    listMock: loadMonthlyStatistics,
    act: async (w) => {
      const vm = w.vm as unknown as { selectedYear: number; loadMonthly: () => Promise<void> }
      vm.selectedYear = 2025
      await vm.loadMonthly()
    },
  },
  {
    name: 'アラート',
    load: () => import('~/pages/teams/[slug]/school-attendance/transition-alerts.vue'),
    listMock: loadAlerts,
    act: async (w) => {
      const vm = w.vm as unknown as { onFilterChange: () => Promise<void>; onDateChange: () => Promise<void> }
      await vm.onFilterChange()
      await vm.onDateChange()
    },
  },
]

beforeEach(() => {
  mockGetPermissions.mockReset()
  handleApiError.mockReset()
  transitionAlerts.value = []
  dailyFailed.value = false
  acknowledgeNotice.mockReset()
  applyNotice.mockReset()
  startCandidates.value = null
  rosterLoading.value = false
  conflict.value = false
  lastSummary.value = null
  for (const m of [loadRecords, loadCandidates, loadDailyStartCandidates, loadPeriodStartCandidates, loadMonthlyStatistics, loadTermStatistics, downloadCsv, loadAlerts, loadTeamNotices, submitRollCall, submitPeriodAttendance]) {
    m.mockReset()
  }
})

describe.each(pages)('学校出欠 $name 画面の権限ゲート', (p) => {
  it('照会中は操作しても一覧 API を呼ばない', async () => {
    mockGetPermissions.mockReturnValue(new Promise(() => {}))
    const page = (await p.load()).default
    const w = await mountSuspended(page, { global: { stubs } })
    await flush()
    await p.act(w)
    await flush()
    expect(p.listMock).not.toHaveBeenCalled()
  })

  it('拒否（全権限 false）では一覧 API を呼ばず「権限がありません」を出す', async () => {
    mockGetPermissions.mockResolvedValue(ALL_FALSE)
    const page = (await p.load()).default
    const w = await mountSuspended(page, { global: { stubs } })
    await flush()
    await p.act(w)
    await flush()
    expect(p.listMock).not.toHaveBeenCalled()
    expect(w.find('[data-testid="school-attendance-forbidden"]').exists()).toBe(true)
    expect(w.find('[data-testid="school-attendance-permission-error"]').exists()).toBe(false)
  })

  it('取得失敗では一覧 API を呼ばず、拒否と区別した再試行可能なエラーを出す', async () => {
    mockGetPermissions.mockRejectedValue({ statusCode: 500 })
    const page = (await p.load()).default
    const w = await mountSuspended(page, { global: { stubs } })
    await flush()
    await p.act(w)
    await flush()
    expect(p.listMock).not.toHaveBeenCalled()
    expect(w.find('[data-testid="school-attendance-permission-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="school-attendance-forbidden"]').exists()).toBe(false)
    expect(w.find('[data-testid="school-attendance-permission-error-retry"]').exists()).toBe(true)
    expect(handleApiError).toHaveBeenCalledTimes(1)
  })

  it('取得失敗から再試行で復旧すると一覧を取得する', async () => {
    mockGetPermissions.mockRejectedValueOnce({ statusCode: 500 }).mockResolvedValue(ALL_TRUE)
    const page = (await p.load()).default
    const w = await mountSuspended(page, { global: { stubs } })
    await flush()
    expect(p.listMock).not.toHaveBeenCalled()
    await w.find('[data-testid="school-attendance-permission-error-retry"]').trigger('click')
    await flush()
    expect(w.find('[data-testid="school-attendance-permission-error"]').exists()).toBe(false)
    expect(p.listMock).toHaveBeenCalled()
  })

  it('（対照）照会成功かつ権限 true なら一覧を取得する', async () => {
    mockGetPermissions.mockResolvedValue(ALL_TRUE)
    const page = (await p.load()).default
    await mountSuspended(page, { global: { stubs } })
    await flush()
    expect(p.listMock).toHaveBeenCalled()
  })
})

describe.each([
  {
    name: '日次点呼',
    load: () => import('~/pages/teams/[slug]/school-attendance/daily-roll-call.vue'),
    submitTestId: 'daily-roll-call-submit',
  },
  {
    name: '時限点呼',
    load: () => import('~/pages/teams/[slug]/school-attendance/period-attendance.vue'),
    submitTestId: 'period-attendance-submit',
  },
])('$name は権限照会中に名簿・保存UIを描かない', ({ load, submitTestId }) => {
  it('読み込み表示だけを出す', async () => {
    mockGetPermissions.mockReturnValue(new Promise(() => {}))
    const page = (await load()).default
    const w = await mountSuspended(page, { global: { stubs } })
    await flush()
    expect(w.find('[data-testid="school-attendance-forbidden"]').exists()).toBe(false)
    expect(w.find(`[data-testid="${submitTestId}"]`).exists()).toBe(false)
  })
})

describe.each([
  {
    name: '日次点呼',
    load: () => import('~/pages/teams/[slug]/school-attendance/daily-roll-call.vue'),
    submit: submitRollCall,
    viewList: loadRecords,
    submitId: 'daily-roll-call-submit',
    summaryId: 'daily-roll-call-summary',
    loadRoster: loadDailyStartCandidates,
  },
  {
    name: '時限点呼',
    load: () => import('~/pages/teams/[slug]/school-attendance/period-attendance.vue'),
    submit: submitPeriodAttendance,
    viewList: loadCandidates,
    submitId: 'period-attendance-submit',
    summaryId: 'period-attendance-summary',
    loadRoster: loadPeriodStartCandidates,
  },
])('$name の提出直前の権限確認', ({ load, submit, viewList, submitId, summaryId, loadRoster }) => {
  async function mountWithDraft() {
    mockGetPermissions.mockResolvedValueOnce(ALL_TRUE)
    const w = await mountSuspended((await load()).default, { global: { stubs } })
    await flush()
    const vm = w.vm as unknown as {
      changedStudentIds: Set<number>
      entries: Array<{ studentUserId: number; status: string }>
      selectedDate: string
      onSubmit: () => Promise<void>
    }
    vm.changedStudentIds = new Set([8])
    vm.entries = [{ studentUserId: 8, status: 'ATTENDING' }]
    return { w, vm }
  }

  it.each([{ statusCode: 403 }, { statusCode: 500 }])('確認に失敗した場合は提出しない %o', async (error) => {
    const { w, vm } = await mountWithDraft()
    try {
      mockGetPermissions.mockRejectedValueOnce(error)
      await vm.onSubmit()
      expect(mockGetPermissions).toHaveBeenCalledTimes(2)
      expect(submit).not.toHaveBeenCalled()
    } finally {
      w.unmount()
    }
  })

  it('提出直前の確認中に重ねて操作しても一回だけ送信する', async () => {
    const { w, vm } = await mountWithDraft()
    try {
      let confirm: (value: typeof ALL_TRUE) => void = () => {}
      mockGetPermissions.mockReturnValueOnce(new Promise((resolve) => { confirm = resolve }))
      const pending = vm.onSubmit()
      await vm.onSubmit()
      expect(submit).not.toHaveBeenCalled()
      confirm(ALL_TRUE)
      await pending
      expect(mockGetPermissions).toHaveBeenCalledTimes(2)
      expect(submit).toHaveBeenCalledTimes(1)
    } finally {
      w.unmount()
    }
  })

  it('提出の確認中に日付が変わると送信しない', async () => {
    const { w, vm } = await mountWithDraft()
    try {
      let confirm: (value: typeof ALL_TRUE) => void = () => {}
      mockGetPermissions.mockReturnValueOnce(new Promise((resolve) => { confirm = resolve }))
      const pending = vm.onSubmit()
      vm.selectedDate = '2026-04-01'
      confirm(ALL_TRUE)
      await pending
      expect(submit).not.toHaveBeenCalled()
    } finally {
      w.unmount()
    }
  })

  it('タブ復帰時に書込権限を失っていれば、下書きを消して閲覧を維持する', async () => {
    const { w, vm } = await mountWithDraft()
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    try {
      mockGetPermissions.mockResolvedValueOnce({ ...ALL_FALSE, canView: true })
      document.dispatchEvent(new Event('visibilitychange'))
      await flush()
      expect(mockGetPermissions).toHaveBeenCalledTimes(2)
      expect(vm.changedStudentIds.size).toBe(0)
      expect(viewList).toHaveBeenCalledTimes(1)
      expect(w.find('[data-testid="school-attendance-forbidden"]').exists()).toBe(false)
      // 書込できない状態では、提出ボタンは出さない（日次）か、無効のまま（時限）。
      const submitButton = w.find(`[data-testid="${submitId}"]`)
      expect(!submitButton.exists() || submitButton.attributes('disabled') !== undefined).toBe(true)
    } finally {
      visibility.mockRestore()
      w.unmount()
    }
  })

  it('タブ復帰時に権限を維持していれば下書きを保持する', async () => {
    const { w, vm } = await mountWithDraft()
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    try {
      mockGetPermissions.mockResolvedValueOnce(ALL_TRUE)
      document.dispatchEvent(new Event('visibilitychange'))
      await flush()
      expect(mockGetPermissions).toHaveBeenCalledTimes(2)
      expect(vm.changedStudentIds).toEqual(new Set([8]))
      expect(vm.entries).toEqual([{ studentUserId: 8, status: 'ATTENDING' }])
    } finally {
      visibility.mockRestore()
      w.unmount()
    }
  })

  it('提出途中にタブ復帰し、提出が403なら登録を再許可せず閲覧表示へ戻す', async () => {
    const { w, vm } = await mountWithDraft()
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    try {
      mockGetPermissions.mockResolvedValue(ALL_TRUE)
      let finishPost: () => void = () => {}
      submit.mockImplementationOnce((...args: unknown[]) => {
        const rejectWrite = args.at(-1) as () => void
        return new Promise((resolve) => {
          finishPost = () => {
            rejectWrite()
            resolve(null)
          }
        })
      })
      const pending = vm.onSubmit()
      await flush()
      expect(submit).toHaveBeenCalledTimes(1)
      document.dispatchEvent(new Event('visibilitychange'))
      finishPost()
      await pending
      await flush()
      expect(submit).toHaveBeenCalledTimes(1)
      expect(mockGetPermissions).toHaveBeenCalledTimes(3)
      expect(viewList).toHaveBeenCalledTimes(1)
      expect(vm.changedStudentIds.size).toBe(0)
      // 書込できない状態では、提出ボタンは出さない（日次）か、無効のまま（時限）。
      const submitButton = w.find(`[data-testid="${submitId}"]`)
      expect(!submitButton.exists() || submitButton.attributes('disabled') !== undefined).toBe(true)
    } finally {
      visibility.mockRestore()
      w.unmount()
    }
  })

  it.each(['success', 'conflict'] as const)('候補再取得と %s の後処理をタブ復帰より先に完了する', async (outcome) => {
    const { w, vm } = await mountWithDraft()
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    try {
      startCandidates.value = { items: [{ studentUserId: 8, displayName: '試験生徒', record: null }], total: 1, size: 50 }
      loadRoster.mockResolvedValue(true)
      mockGetPermissions.mockResolvedValue(ALL_TRUE)
      let finishPost: (result: unknown) => void = () => {}
      submit.mockReturnValueOnce(new Promise((resolve) => { finishPost = resolve }))
      const pending = vm.onSubmit()
      await flush()
      expect(submit).toHaveBeenCalledTimes(1)

      let finishRefresh: (permissions: typeof ALL_TRUE) => void = () => {}
      mockGetPermissions.mockReturnValueOnce(new Promise((resolve) => { finishRefresh = resolve }))
      document.dispatchEvent(new Event('visibilitychange'))
      if (outcome === 'success') {
        lastSummary.value = { total: 1, attending: 1 }
        finishPost(lastSummary.value)
      } else {
        conflict.value = true
        finishPost(null)
      }
      await flush()
      finishRefresh(ALL_TRUE)
      await pending
      await flush()

      expect(mockGetPermissions).toHaveBeenCalledTimes(3)
      expect(loadRoster).toHaveBeenCalledTimes(2)
      expect(w.find(`[data-testid="${summaryId}"]`).exists()).toBe(outcome === 'success')
      if (outcome === 'conflict') {
        expect(vm.changedStudentIds).toEqual(new Set([8]))
        expect(vm.entries[0]?.status).toBe('ATTENDING')
      }
    } finally {
      visibility.mockRestore()
      w.unmount()
    }
  })

  it('候補取得中のタブ復帰でも候補生徒をシートに反映する', async () => {
    startCandidates.value = { items: [{ studentUserId: 8, displayName: '試験生徒', record: null }], total: 1, size: 50 }
    const pendingRoster = Promise.withResolvers<boolean>()
    loadRoster.mockImplementationOnce(async () => {
      rosterLoading.value = true
      try {
        return await pendingRoster.promise
      } finally {
        rosterLoading.value = false
      }
    })
    mockGetPermissions.mockResolvedValueOnce(ALL_TRUE)
    const w = await mountSuspended((await load()).default, { global: { stubs } })
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    try {
      await flush()
      expect(loadRoster).toHaveBeenCalledTimes(1)
      const pendingRefresh = Promise.withResolvers<typeof ALL_TRUE>()
      mockGetPermissions.mockReturnValueOnce(pendingRefresh.promise)
      document.dispatchEvent(new Event('visibilitychange'))
      pendingRoster.resolve(true)
      await flush()
      pendingRefresh.resolve(ALL_TRUE)
      await flush()
      const vm = w.vm as unknown as { entries: Array<{ studentUserId: number }> }
      expect(mockGetPermissions).toHaveBeenCalledTimes(2)
      expect(vm.entries.map((entry) => entry.studentUserId)).toEqual([8])
    } finally {
      visibility.mockRestore()
      w.unmount()
    }
  })
})


describe('点呼の提出表示', () => {
  it('閲覧のみ（日次R=false）では提出ボタンを表示しない', async () => {
    mockGetPermissions.mockResolvedValue({ ...ALL_TRUE, canRecordDaily: false })
    const page = (await import('~/pages/teams/[slug]/school-attendance/daily-roll-call.vue')).default
    const wrapper = await mountSuspended(page, { global: { stubs } })
    await flush()
    expect(wrapper.find('[data-testid="daily-roll-call-submit"]').exists()).toBe(false)
    expect(submitRollCall).not.toHaveBeenCalled()
  })

  it('閲覧の取得失敗は再試行可能なエラーとして出し、一覧シートと提出を隠す', async () => {
    mockGetPermissions.mockResolvedValue({ ...ALL_TRUE, canRecordDaily: false })
    dailyFailed.value = true
    const page = (await import('~/pages/teams/[slug]/school-attendance/daily-roll-call.vue')).default
    const wrapper = await mountSuspended(page, { global: { stubs } })
    await flush()
    expect(wrapper.find('[data-testid="daily-roll-call-load-error"]').exists()).toBe(true)
    expect(wrapper.find('daily-roll-call-sheet-stub').exists()).toBe(false)
    expect(wrapper.find('[data-testid="daily-roll-call-submit"]').exists()).toBe(false)
  })
})

describe('保護者連絡ページの操作資格伝達と二重ガード', () => {
  it.each([false, true])('閲覧Vあり・日次R=%sをleafへ渡しemit経由の操作も同じ条件で抑止する', async canRecordDaily => {
    mockGetPermissions.mockResolvedValue({ ...ALL_TRUE, canRecordDaily })
    const page = (await import('~/pages/teams/[slug]/school-attendance/notices.vue')).default
    const wrapper = await mountSuspended(page, {
      global: { stubs: { ...stubs, TeacherInboxNoticeList: { name: 'TeacherInboxNoticeList', props: ['canRecord'], template: '<div />' } } },
    })
    await flush()
    const child = wrapper.findComponent({ name: 'TeacherInboxNoticeList' })
    expect(child.props('canRecord')).toBe(canRecordDaily)
    child.vm.$emit('acknowledge', 7)
    child.vm.$emit('apply', 7)
    await flush()
    expect(acknowledgeNotice).toHaveBeenCalledTimes(canRecordDaily ? 1 : 0)
    expect(applyNotice).toHaveBeenCalledTimes(canRecordDaily ? 1 : 0)
  })
})

it.each([false, true])('アラートページは日次R=%sを解決操作へ渡す', async canRecordDaily => {
  transitionAlerts.value = [{ id: 7, teamId: 42, resolved: false } as TransitionAlertResponse]
  mockGetPermissions.mockResolvedValue({ ...ALL_TRUE, canRecordDaily })
  const page = (await import('~/pages/teams/[slug]/school-attendance/transition-alerts.vue')).default
  const wrapper = await mountSuspended(page, {
    global: { stubs: { ...stubs, TransitionAlertBanner: { name: 'TransitionAlertBanner', props: ['canResolve'], template: '<div />' } } },
  })
  await flush()
  expect(wrapper.findComponent({ name: 'TransitionAlertBanner' }).props('canResolve')).toBe(canRecordDaily)
})
