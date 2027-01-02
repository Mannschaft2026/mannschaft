// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { computed, reactive, ref } from 'vue'
import Page from './board.vue'
import ShiftMemberPool from '~/components/shift/ShiftMemberPool.vue'
import ShiftBoardMatrix from '~/components/shift/ShiftBoardMatrix.vue'
import ShiftVisualReviewModal from '~/components/shift/ShiftVisualReviewModal.vue'
import DashboardErrorState from '~/components/DashboardErrorState.vue'
import type { AssignmentRun, ProposedAssignment } from '~/types/shift'

// ページ・メンバー欄・取得失敗表示は実物。シフト表／メンバー取得の通信境界だけ差し替える。
const mocks = vi.hoisted(() => ({
  getAuthoringCandidates: vi.fn(),
  getShiftSchedule: vi.fn(),
  getPositions: vi.fn(),
  getAssignmentRuns: vi.fn(),
  getAssignmentRunDetail: vi.fn(),
  confirmVisualReview: vi.fn(),
  confirmAutoAssign: vi.fn(),
  runAutoAssign: vi.fn(),
  getBreakWarnings: vi.fn(),
  getTeam: vi.fn(),
  getMembers: vi.fn(),
  loadPermissions: vi.fn(),
  loadSlots: vi.fn(),
  captureQuiet: vi.fn(),
  showError: vi.fn(),
  handleApiError: vi.fn(),
  addUser: vi.fn(),
  removeUser: vi.fn(),
  moveUser: vi.fn(),
  findDropConflict: vi.fn(),
  markIfDenied: vi.fn(),
}))
const params = reactive({ slug: 'team-a', scheduleId: '425' })
const autoAssignEnabled = ref(false)
mockNuxtImport('useRoute', () => () => ({ params }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useDatetime', () => () => ({
  formatDate: (date: string) => date,
  formatCalendarDay: (date: string) => date,
  formatTimeRange: (start: string, end: string) => `${start}–${end}`,
}))
mockNuxtImport('useApi', () => () => mocks.getAuthoringCandidates)
mockNuxtImport('useShiftApi', () => () => ({
  getShiftSchedule: mocks.getShiftSchedule,
  getPositions: mocks.getPositions,
  getAssignmentRuns: mocks.getAssignmentRuns,
  getAssignmentRunDetail: mocks.getAssignmentRunDetail,
  confirmVisualReview: mocks.confirmVisualReview,
  confirmAutoAssign: mocks.confirmAutoAssign,
  runAutoAssign: mocks.runAutoAssign,
  getBreakWarnings: mocks.getBreakWarnings,
}))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam, getMembers: mocks.getMembers }))
const roleState = vi.hoisted(() => ({ roleName: 'MEMBER' as string, scopeAdmin: false, permissions: [] as string[] }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: computed(() => roleState.roleName),
  isScopeAdmin: computed(() => roleState.scopeAdmin),
  can: (permission: string) => roleState.permissions.includes(permission),
  permissions: computed(() => roleState.permissions),
  roleResolved: computed(() => true),
  loading: computed(() => false),
  roleLoadFailed: computed(() => false),
  isMember: computed(() => true),
  loadPermissions: mocks.loadPermissions,
}))
mockNuxtImport('useTeamShiftSettingsApi', () => () => ({ getShiftSettings: vi.fn().mockResolvedValue({ deputyShiftViewEnabled: false, deputyHourlyRateViewEnabled: false }) }))
mockNuxtImport('useFeatureFlag', () => () => ({ enabled: autoAssignEnabled }))
mockNuxtImport('useShiftBoard', () => () => ({
  localAssignments: ref({}),
  loadSlots: mocks.loadSlots,
  moveUser: mocks.moveUser,
  findDropConflict: mocks.findDropConflict,
  addUser: mocks.addUser,
  removeUser: mocks.removeUser,
}))
mockNuxtImport('useShiftOverlapMessage', () => () => ({
  conflictMessage: (e: { data?: { error?: { code?: string } } }) => (e?.data?.error?.code === 'SHIFT_042' ? 'overlap-conflict-text' : null),
  dropOverlapMessage: () => 'drop-overlap-text',
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.showError }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: mocks.captureQuiet }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: mocks.markIfDenied }))

function httpError(status: number): Error & { statusCode: number } {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status })
}

let wrapper: VueWrapper | undefined
function renderPage(): VueWrapper {
  wrapper = mount(Page, {
    global: {
      components: { ShiftMemberPool, DashboardErrorState },
      mocks: { $t: (key: string) => key },
      directives: { tooltip: {} },
      stubs: {
        PageLoading: { template: '<div data-testid="page-loading" />' },
        Button: {
          props: ['label'],
          emits: ['click'],
          template: '<button v-bind="$attrs" @click="$emit(\'click\')">{{ label }}</button>',
        },
        NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
        BackButton: { props: ['to'], template: '<a :href="to"><i class="pi pi-arrow-left" /></a>' },
        ShiftBoardMatrix: true,
        ShiftBreakWarningPanel: true,
        ShiftAddMemberDialog: true,
        ShiftPdfExportButton: true,
        ShiftAutoAssignModal: true,
        ShiftAutoAssignRunHistory: true,
        ShiftVisualReviewModal: true,
        Dialog: true,
        Tag: true,
        Avatar: true,
        InputText: true,
        DashboardEmptyState: { props: ['message'], template: '<p>{{ message }}</p>' },
      },
    },
  })
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  params.slug = 'team-a'
  params.scheduleId = '425'
  autoAssignEnabled.value = false
  // 既定は割当権限のあるチーム ADMIN（権限別の出し分けは下の describe で切り替える）
  roleState.roleName = 'ADMIN'
  roleState.scopeAdmin = true
  roleState.permissions = []
  mocks.getShiftSchedule.mockResolvedValue({
    data: { id: 425, teamId: 9, content: { title: '11月シフト' }, period: { startDate: '2026-11-01', endDate: '2026-11-07', requestDeadline: null }, status: { status: 'DRAFT' } },
  })
  mocks.getAuthoringCandidates.mockImplementation((url: string) => Promise.resolve({ data: { date: new URL(url, 'http://localhost').searchParams.get('date'), candidates: [] } }))
  mocks.getPositions.mockResolvedValue({ data: [] })
  mocks.getAssignmentRuns.mockResolvedValue({ data: [] })
  mocks.getAssignmentRunDetail.mockReset()
  mocks.confirmVisualReview.mockReset()
  mocks.confirmAutoAssign.mockReset()
  mocks.getBreakWarnings.mockResolvedValue({ data: [] })
  // URL の slug のチーム（numericId）はシフト表の teamId と同じ（board.vue の所属照合を通る前提のデータ）
  mocks.getTeam.mockResolvedValue({ data: { numericId: 9 } })
  mocks.getMembers.mockResolvedValue({ data: [{ userId: 2, displayName: 'メンバーB', avatarUrl: null }] })
  mocks.loadPermissions.mockResolvedValue({ ok: true })
  mocks.loadSlots.mockResolvedValue(undefined)
  mocks.findDropConflict.mockReturnValue(null)
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('シフトボード: シフト表の取得失敗（所属外の直打ち）', () => {
  it('シフト表取得が 404 のとき、メンバー欄のスピナーが残らず、取得失敗の表示が出る', async () => {
    mocks.getShiftSchedule.mockRejectedValue(httpError(404))
    renderPage()
    await flushPromises()

    // 読み込み中のまま残らない（ページ・メンバー欄どちらのスピナーも無い）
    expect(wrapper!.find('[data-testid="page-loading"]').exists()).toBe(false)
    // ボード本体（メンバー欄）は描画しない
    expect(wrapper!.findComponent(ShiftMemberPool).exists()).toBe(false)
    expect(mocks.getMembers).not.toHaveBeenCalled()
    // 取得失敗の表示と戻る導線が出る。404 は再試行を出さない
    const errorState = wrapper!.get('[data-testid="load-error-state"]')
    expect(errorState.text()).toContain('loadErrorState.states.notFoundOrForbidden.title')
    expect(wrapper!.find('[data-testid="load-error-state-retry"]').exists()).toBe(false)
    // 戻る導線はヘッダーの1つだけ（取得失敗表示内に二重に出さない）
    const backLinks = wrapper!.findAll('a[href="/teams/team-a/shifts"]')
    expect(backLinks).toHaveLength(1)
    expect(wrapper!.find('[data-testid="shift-board-load-error"] a').exists()).toBe(false)
    // 操作群（変更依頼・PDF 等）は出さない
    expect(wrapper!.text()).not.toContain('shift.changeRequest.title')
    // 握りつぶさず記録する
    expect(mocks.captureQuiet).toHaveBeenCalledWith(expect.objectContaining({ statusCode: 404 }), expect.anything())
  })

  it('403 でも 404 と同じ表示にし、シフト表の実在を示唆しない', async () => {
    mocks.getShiftSchedule.mockRejectedValue(httpError(404))
    renderPage()
    await flushPromises()
    const notFoundText = wrapper!.get('[data-testid="shift-board-load-error"]').text()
    wrapper!.unmount()

    mocks.getShiftSchedule.mockRejectedValue(httpError(403))
    renderPage()
    await flushPromises()
    expect(wrapper!.get('[data-testid="shift-board-load-error"]').text()).toBe(notFoundText)
    expect(wrapper!.find('[data-testid="page-loading"]').exists()).toBe(false)
    // 403/404 は親シェルの共通「見つかりません」へも渡す（CMP-261010-1814）
    expect(mocks.markIfDenied).toHaveBeenCalledWith(expect.objectContaining({ statusCode: 403 }))
  })

  it('通信・サーバー障害では再試行を出し、再試行で成功すればボードを描画する', async () => {
    mocks.getShiftSchedule.mockRejectedValueOnce(httpError(500))
    renderPage()
    await flushPromises()
    expect(wrapper!.find('[data-testid="page-loading"]').exists()).toBe(false)

    await wrapper!.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()

    expect(wrapper!.find('[data-testid="shift-board-load-error"]').exists()).toBe(false)
    expect(wrapper!.findComponent(ShiftMemberPool).exists()).toBe(true)
    expect(wrapper!.find('[data-testid="page-loading"]').exists()).toBe(false)
    expect(wrapper!.text()).toContain('メンバーB')
  })
})

describe('シフトボード: シフト表は取れたが枠・ポジション・権限の取得に失敗', () => {
  it('枠の取得が 500 のとき、枠が無いボードに見せず取得失敗の表示と再試行を出す', async () => {
    mocks.loadSlots.mockRejectedValueOnce(httpError(500))
    renderPage()
    await flushPromises()

    expect(wrapper!.find('[data-testid="page-loading"]').exists()).toBe(false)
    expect(wrapper!.find('[data-testid="shift-board-load-error"]').exists()).toBe(true)
    expect(wrapper!.findComponent(ShiftMemberPool).exists()).toBe(false)
    expect(mocks.captureQuiet).toHaveBeenCalledWith(expect.objectContaining({ statusCode: 500 }), expect.anything())

    // 再試行で成功すればボードを描画する
    await wrapper!.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper!.find('[data-testid="shift-board-load-error"]').exists()).toBe(false)
    expect(wrapper!.findComponent(ShiftMemberPool).exists()).toBe(true)
  })

  it('ポジションの取得が通信断のとき、取得失敗の表示を出す', async () => {
    mocks.getPositions.mockRejectedValueOnce(new Error('network'))
    renderPage()
    await flushPromises()

    expect(wrapper!.find('[data-testid="shift-board-load-error"]').exists()).toBe(true)
    expect(wrapper!.findComponent(ShiftMemberPool).exists()).toBe(false)
  })

  it('権限の取得が失敗（例外を投げず ok:false）のとき、権限不明のままボードを出さず取得失敗の表示と再試行を出す', async () => {
    mocks.loadPermissions.mockResolvedValueOnce({ ok: false, error: httpError(500) })
    renderPage()
    await flushPromises()

    expect(wrapper!.find('[data-testid="shift-board-load-error"]').exists()).toBe(true)
    expect(wrapper!.findComponent(ShiftMemberPool).exists()).toBe(false)
    expect(mocks.captureQuiet).toHaveBeenCalledWith(expect.objectContaining({ statusCode: 500 }), expect.anything())

    await wrapper!.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper!.find('[data-testid="shift-board-load-error"]').exists()).toBe(false)
    expect(wrapper!.findComponent(ShiftMemberPool).exists()).toBe(true)
  })
})

describe('シフトボード: 戻る導線', () => {
  it('正常表示でも戻る導線は一覧への1つだけ', async () => {
    renderPage()
    await flushPromises()
    expect(wrapper!.findAll('a[href="/teams/team-a/shifts"]')).toHaveLength(1)
    expect(wrapper!.findAll('.pi-arrow-left')).toHaveLength(1)
  })
})

describe('シフトボード: 割当操作の出し分け（CMP-261125-1336）', () => {
  async function renderAs(role: string, scopeAdmin: boolean, permissions: string[] = []): Promise<VueWrapper> {
    roleState.roleName = role
    roleState.scopeAdmin = scopeAdmin
    roleState.permissions = permissions
    const w = renderPage()
    await flushPromises()
    return w
  }

  it('ADMIN には未割当プール・自動割当・プール開閉ボタンを出す', async () => {
    const w = await renderAs('ADMIN', true)
    expect(w.find('[data-testid="candidate-date"]').exists()).toBe(true)
    expect(mocks.getAuthoringCandidates).toHaveBeenCalledWith('/api/v1/shifts/schedules/425/authoring-candidates?date=2026-11-01')
    expect(w.find('[data-testid="member-pool-aside"]').exists()).toBe(true)
    expect(w.find('[data-testid="auto-assign-button"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-pool-open"]').exists()).toBe(true)
    expect(w.findComponent(ShiftBoardMatrix).props('canAssign')).toBe(true)
  })

  it('MANAGE_SHIFTS を持つ DEPUTY_ADMIN には出す', async () => {
    const w = await renderAs('DEPUTY_ADMIN', false, ['MANAGE_SHIFTS'])
    expect(w.find('[data-testid="candidate-date"]').exists()).toBe(true)
    expect(mocks.getAuthoringCandidates).toHaveBeenCalledWith('/api/v1/shifts/schedules/425/authoring-candidates?date=2026-11-01')
    expect(w.find('[data-testid="member-pool-aside"]').exists()).toBe(true)
    expect(w.find('[data-testid="auto-assign-button"]').exists()).toBe(true)
  })

  it('MANAGE_SHIFTS を持たない DEPUTY_ADMIN には出さず、閲覧のみ', async () => {
    const w = await renderAs('DEPUTY_ADMIN', false, ['MANAGE_TEAM'])
    expect(w.find('[data-testid="candidate-date"]').exists()).toBe(false)
    expect(mocks.getAuthoringCandidates).not.toHaveBeenCalled()
    expect(w.find('[data-testid="member-pool-aside"]').exists()).toBe(false)
    expect(w.find('[data-testid="auto-assign-button"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-pool-open"]').exists()).toBe(false)
    expect(w.findComponent(ShiftBoardMatrix).props('canAssign')).toBe(false)
    // 権限の無い人へ実行履歴 API を呼ばない
    expect(mocks.getAssignmentRuns).not.toHaveBeenCalled()
  })

  it('一般 MEMBER には出さない。MANAGE_SHIFTS 権限があっても DEPUTY_ADMIN 以外には出さない', async () => {
    const w = await renderAs('MEMBER', false, ['MANAGE_SHIFTS'])
    expect(w.find('[data-testid="candidate-date"]').exists()).toBe(false)
    expect(mocks.getAuthoringCandidates).not.toHaveBeenCalled()
    expect(w.find('[data-testid="member-pool-aside"]').exists()).toBe(false)
    expect(w.find('[data-testid="auto-assign-button"]').exists()).toBe(false)
    expect(w.findComponent(ShiftBoardMatrix).props('canAssign')).toBe(false)
  })

  it('SYSTEM_ADMIN は（チーム ADMIN と兼任でなければ）出さない', async () => {
    const w = await renderAs('SYSTEM_ADMIN', false)
    expect(w.find('[data-testid="candidate-date"]').exists()).toBe(false)
    expect(mocks.getAuthoringCandidates).not.toHaveBeenCalled()
    expect(w.find('[data-testid="member-pool-aside"]').exists()).toBe(false)
  })

  it('SYSTEM_ADMIN がチーム ADMIN と兼任（isScopeAdmin=true）なら出す（BE の ShiftManageAccessGate はチーム ADMIN 割当を許す。CMP-261125-2114）', async () => {
    const w = await renderAs('SYSTEM_ADMIN', true, ['MANAGE_SHIFTS'])
    expect(w.find('[data-testid="member-pool-aside"]').exists()).toBe(true)
    expect(w.find('[data-testid="auto-assign-button"]').exists()).toBe(true)
    expect(w.findComponent(ShiftBoardMatrix).props('canAssign')).toBe(true)
  })
})

describe('シフトボード: 自動割当の目視確認と確定（CMP-261202-1610）', () => {
  const run: AssignmentRun = {
    id: 77,
    scheduleId: 425,
    strategy: 'GREEDY_V1',
    status: 'SUCCEEDED',
    triggeredBy: 1,
    slotsTotal: 2,
    slotsFilled: 2,
    startedAt: '2026-11-01T09:00:00Z',
  }
  const assignments: ProposedAssignment[] = [
    { id: 701, slotId: 7, userId: 2, status: 'PROPOSED' },
    { id: 702, slotId: 8, userId: 2, status: 'PROPOSED' },
    { id: 703, slotId: 9, userId: 3, status: 'CONFIRMED' },
    { id: 704, slotId: 10, userId: 4, status: 'REVOKED' },
  ]

  function enableAutoAssign(runSummary = run, version?: number) {
    autoAssignEnabled.value = true
    mocks.getShiftSchedule.mockResolvedValue({
      data: { id: 425, teamId: 9, version, content: { title: '11月シフト' }, period: { startDate: '2026-11-01', endDate: '2026-11-07', requestDeadline: null }, status: { status: 'ADJUSTING' } },
    })
    mocks.getAssignmentRuns.mockResolvedValue({ data: [runSummary] })
  }

  async function openReview(page: VueWrapper) {
    page.getComponent(ShiftBoardMatrix).vm.$emit('reviewAutoAssign')
    await flushPromises()
    return page.getComponent(ShiftVisualReviewModal)
  }

  it('実行一覧に明細がないとき、対象runの提案だけを目視確認して最新の版で確定する', async () => {
    const calls: string[] = []
    const note = '対象の枠と担当者を確認しました'
    const reviewResult = {
      status: 'CONFIRMED',
      visualReviewConfirmedAt: '2026-11-01T09:05:00Z',
      visualReviewNote: note,
    } as const
    let reviewed = false
    let completeVisualReview!: () => void
    const visualReviewResponse = new Promise<void>((resolve) => { completeVisualReview = resolve })

    enableAutoAssign(run, 4)
    mocks.getAssignmentRuns.mockImplementation(async () => ({
      data: [reviewed ? { ...run, ...reviewResult } : run],
    }))
    mocks.getAssignmentRunDetail.mockImplementation(async () => {
      calls.push('detail')
      return { data: { ...run, ...(reviewed ? reviewResult : {}), assignments } }
    })
    mocks.confirmVisualReview.mockImplementationOnce(async () => {
      calls.push('review')
      await visualReviewResponse
      reviewed = true
    })
    mocks.confirmAutoAssign.mockResolvedValue(undefined)

    const page = renderPage()
    await flushPromises()
    expect(mocks.getAssignmentRuns).toHaveBeenCalledWith(425)

    const review = await openReview(page)
    mocks.getShiftSchedule.mockResolvedValue({
      data: { id: 425, teamId: 9, version: 7, content: { title: '11月シフト' }, period: { startDate: '2026-11-01', endDate: '2026-11-07', requestDeadline: null }, status: { status: 'ADJUSTING' } },
    })
    expect(review.props('rows')).toEqual([
      { id: 701, member: 'メンバーB', slot: 'shift.visualReview.slotId' },
      { id: 702, member: 'メンバーB', slot: 'shift.visualReview.slotId' },
    ])
    expect(mocks.confirmVisualReview).not.toHaveBeenCalled()
    review.vm.$emit('submit', note)
    review.vm.$emit('submit', note)
    page.getComponent({ name: 'ShiftAutoAssignModal' }).vm.$emit('run', 'GREEDY_V1', {})
    await flushPromises()
    expect(mocks.runAutoAssign).not.toHaveBeenCalled()

    expect.soft(mocks.getAssignmentRunDetail).toHaveBeenCalledWith(77)
    expect.soft(calls[0]).toBe('detail')
    expect.soft(mocks.confirmVisualReview).toHaveBeenCalledExactlyOnceWith(77, note)
    expect.soft(mocks.confirmAutoAssign).not.toHaveBeenCalled()

    completeVisualReview()
    await flushPromises()

    expect(mocks.confirmAutoAssign).toHaveBeenCalledExactlyOnceWith(425, {
      runId: 77,
      assignmentIds: [701, 702],
      scheduleVersion: 7,
    })
  })

  it('提案0件は目視確認だけで完了し、確定POSTを送らない', async () => {
    enableAutoAssign()
    mocks.getAssignmentRunDetail.mockResolvedValue({ data: { ...run, assignments: [] } })
    mocks.confirmVisualReview.mockImplementationOnce(async () => {
      const reviewed = { ...run, status: 'CONFIRMED' }
      mocks.getAssignmentRuns.mockResolvedValue({ data: [reviewed] })
      mocks.getAssignmentRunDetail.mockResolvedValue({ data: { ...reviewed, assignments: [] } })
    })
    const page = renderPage()
    await flushPromises()

    const review = await openReview(page)
    expect(review.props('rows')).toEqual([])
    review.vm.$emit('submit', undefined)
    await flushPromises()

    expect(mocks.confirmVisualReview).toHaveBeenCalledExactlyOnceWith(77, undefined)
    expect(mocks.confirmAutoAssign).not.toHaveBeenCalled()
    expect(page.getComponent(ShiftBoardMatrix).props('pendingRun')).toBeNull()
    expect(page.findComponent(ShiftVisualReviewModal).exists()).toBe(false)
  })

  it.each(['post', 'detail'] as const)('目視確認後の %s 障害から再開しても目視は再送せず、版0を使う', async (failure) => {
    const reviewed = { ...run, status: 'CONFIRMED' } as const
    enableAutoAssign(run, 0)
    mocks.getAssignmentRunDetail.mockResolvedValue({ data: { ...run, assignments } })
    mocks.confirmVisualReview.mockImplementationOnce(async () => {
      mocks.getAssignmentRuns.mockResolvedValue({ data: [reviewed] })
      mocks.getAssignmentRunDetail.mockResolvedValue({ data: { ...reviewed, assignments: assignments.slice(1) } })
      if (failure === 'post') throw httpError(503)
      mocks.getAssignmentRunDetail.mockRejectedValueOnce(httpError(503))
    })
    const page = renderPage()
    await flushPromises()

    const review = await openReview(page)
    review.vm.$emit('submit', '確認メモ')
    await flushPromises()
    expect(mocks.confirmAutoAssign).not.toHaveBeenCalled()
    expect(mocks.showError).toHaveBeenCalledWith('shift.notification.errorUpdate')

    review.vm.$emit('submit', '再送しないメモ')
    await flushPromises()

    expect(mocks.confirmVisualReview).toHaveBeenCalledExactlyOnceWith(77, '確認メモ')
    expect(mocks.confirmAutoAssign).toHaveBeenCalledExactlyOnceWith(425, {
      runId: 77, assignmentIds: [702], scheduleVersion: 0,
    })
  })

  it('再読込した目視済みrunの版が未取得なら確定を待つ', async () => {
    const reviewed = { ...run, status: 'CONFIRMED' } as const
    enableAutoAssign(reviewed)
    mocks.getAssignmentRunDetail.mockResolvedValue({ data: { ...reviewed, assignments } })
    const page = renderPage()
    await flushPromises()

    const review = await openReview(page)
    expect(review.props('reviewed')).toBe(true)
    review.vm.$emit('submit', undefined)
    await flushPromises()

    expect(mocks.confirmVisualReview).not.toHaveBeenCalled()
    expect(mocks.confirmAutoAssign).not.toHaveBeenCalled()
    expect(mocks.showError).toHaveBeenCalledWith('shift.visualReview.versionUnavailable')
    expect(page.findComponent(ShiftVisualReviewModal).exists()).toBe(true)
  })

  it('最新runがREVOKEDなら以前の提案を復活させない', async () => {
    enableAutoAssign()
    mocks.getAssignmentRuns.mockResolvedValue({
      data: [{ ...run, id: 79, status: 'FAILED' }, { ...run, id: 78, status: 'REVOKED' }, run],
    })
    const page = renderPage()
    await flushPromises()

    expect(page.getComponent(ShiftBoardMatrix).props('pendingRun')).toBeNull()
    expect(mocks.getAssignmentRunDetail).not.toHaveBeenCalled()
  })

  it('目視確認POSTの完了前にチームが変わったら確定POSTを送らない', async () => {
    enableAutoAssign(run, 7)
    mocks.getAssignmentRunDetail.mockResolvedValue({ data: { ...run, assignments } })
    let completeVisualReview!: () => void
    mocks.confirmVisualReview.mockImplementationOnce(() =>
      new Promise<void>((resolve) => { completeVisualReview = resolve }),
    )
    const page = renderPage()
    await flushPromises()

    const review = await openReview(page)
    review.vm.$emit('submit', '元のチームのメモ')
    await flushPromises()
    expect(mocks.confirmVisualReview).toHaveBeenCalledExactlyOnceWith(77, '元のチームのメモ')

    params.slug = 'team-b'
    completeVisualReview()
    await flushPromises()

    expect(mocks.getAssignmentRunDetail).toHaveBeenCalledTimes(2)
    expect(mocks.confirmAutoAssign).not.toHaveBeenCalled()
  })

})

describe('シフトボード: 二度押し防止と失敗後の復帰（CMP-261125-1336）', () => {
  const payload = { slotId: 7, userId: 2 }

  it('処理中の枠への同じ操作は無視され、PATCH は 1 回。完了後は次の操作ができる', async () => {
    let finish!: () => void
    mocks.removeUser.mockImplementationOnce(() => new Promise<void>((resolve) => { finish = resolve }))
    const w = renderPage()
    await flushPromises()
    const matrix = w.findComponent(ShiftBoardMatrix)

    matrix.vm.$emit('removeUser', payload)
    matrix.vm.$emit('removeUser', payload)
    await flushPromises()
    expect(mocks.removeUser).toHaveBeenCalledTimes(1)
    expect(matrix.props('busySlotIds')).toEqual([7])

    finish()
    await flushPromises()
    expect(matrix.props('busySlotIds')).toEqual([])

    mocks.removeUser.mockResolvedValueOnce(undefined)
    matrix.vm.$emit('removeUser', payload)
    await flushPromises()
    expect(mocks.removeUser).toHaveBeenCalledTimes(2)
  })

  it('失敗（409 等）しても枠の処理中表示が残らず、通知され、次の操作が実行できる', async () => {
    mocks.removeUser.mockRejectedValueOnce(Object.assign(new Error('conflict'), { statusCode: 409 }))
    const w = renderPage()
    await flushPromises()
    const matrix = w.findComponent(ShiftBoardMatrix)

    matrix.vm.$emit('removeUser', payload)
    await flushPromises()
    expect(mocks.showError).toHaveBeenCalledTimes(1)
    expect(matrix.props('busySlotIds')).toEqual([])

    mocks.removeUser.mockResolvedValueOnce(undefined)
    matrix.vm.$emit('removeUser', payload)
    await flushPromises()
    expect(mocks.removeUser).toHaveBeenCalledTimes(2)
  })

  it('割当権限が無い人からの操作イベントは実行しない', async () => {
    roleState.roleName = 'MEMBER'
    roleState.scopeAdmin = false
    const w = renderPage()
    await flushPromises()
    w.findComponent(ShiftBoardMatrix).vm.$emit('removeUser', payload)
    await flushPromises()
    expect(mocks.removeUser).not.toHaveBeenCalled()
  })
})

describe('シフトボード: PDF ボタンの出し分け（CMP-261125-2114 D5。BE の ShiftPdfFacade に合わせる）', () => {
  async function pdfVisible(status: { status: string, publishedAt?: string | null }, canView: boolean): Promise<boolean> {
    // 管理者の形（canViewShift）はチーム ADMIN、それ以外は一般 MEMBER で表す
    roleState.roleName = canView ? 'ADMIN' : 'MEMBER'
    roleState.scopeAdmin = canView
    mocks.getShiftSchedule.mockResolvedValue({
      data: { id: 425, teamId: 9, content: { title: '11月シフト' }, period: { startDate: '2026-11-01', endDate: '2026-11-07', requestDeadline: null }, status: { publishedAt: null, ...status } },
    })
    const w = renderPage()
    await flushPromises()
    return w.find('shift-pdf-export-button-stub').exists()
  }

  it('管理者の形（閲覧可）は未公開でも出す', async () => {
    expect(await pdfVisible({ status: 'DRAFT' }, true)).toBe(true)
  })

  it('それ以外の会員は、公開済みなら出す', async () => {
    expect(await pdfVisible({ status: 'PUBLISHED' }, false)).toBe(true)
  })

  it('それ以外の会員は、未公開なら出さない（BE は 404 を返す）', async () => {
    expect(await pdfVisible({ status: 'ADJUSTING' }, false)).toBe(false)
  })
})

describe('シフトボード: 権限なし副管理者への案内（CMP-261125-2114）', () => {
  async function noticeVisible(role: string, scopeAdmin: boolean, permissions: string[] = []): Promise<boolean> {
    roleState.roleName = role
    roleState.scopeAdmin = scopeAdmin
    roleState.permissions = permissions
    const w = renderPage()
    await flushPromises()
    return w.find('[data-testid="shift-manage-notice-deputy"]').exists()
  }

  it('MANAGE_SHIFTS を持たない DEPUTY_ADMIN には案内を出す', async () => {
    expect(await noticeVisible('DEPUTY_ADMIN', false)).toBe(true)
  })

  it('MANAGE_SHIFTS を持つ DEPUTY_ADMIN には出さない', async () => {
    expect(await noticeVisible('DEPUTY_ADMIN', false, ['MANAGE_SHIFTS'])).toBe(false)
  })

  it('ADMIN には出さない', async () => {
    expect(await noticeVisible('ADMIN', true)).toBe(false)
  })

  it('MEMBER には出さない', async () => {
    expect(await noticeVisible('MEMBER', false)).toBe(false)
  })

  it('シフト表の取得に失敗したときは、MANAGE_SHIFTS の無い DEPUTY_ADMIN にも案内を出さない', async () => {
    mocks.getShiftSchedule.mockRejectedValue(httpError(404))
    expect(await noticeVisible('DEPUTY_ADMIN', false)).toBe(false)
  })

  it('シフト表の取得中は案内を出さず、取得が終わると出す', async () => {
    let resolveSchedule: (v: unknown) => void = () => {}
    mocks.getShiftSchedule.mockReturnValue(new Promise((r) => { resolveSchedule = r }))
    roleState.roleName = 'DEPUTY_ADMIN'
    roleState.scopeAdmin = false
    roleState.permissions = []
    const w = renderPage()
    await flushPromises()
    expect(w.find('[data-testid="shift-manage-notice-deputy"]').exists()).toBe(false)
    resolveSchedule({ data: { id: 425, teamId: 9, content: { title: '11月シフト' }, period: { startDate: '2026-11-01', endDate: '2026-11-07', requestDeadline: null }, status: { status: 'DRAFT' } } })
    await flushPromises()
    expect(w.find('[data-testid="shift-manage-notice-deputy"]').exists()).toBe(true)
  })
})

describe('シフトボード: 時間が重なる割当 (CMP-261125-2115)', () => {
  async function drop(payload: { fromSlotId: number | null; toSlotId: number; userId: number }): Promise<void> {
    renderPage()
    await flushPromises()
    wrapper!.findComponent(ShiftBoardMatrix).vm.$emit('dropUser', payload)
    await flushPromises()
  }

  it('AC-27: 重なる枠へのドロップは BE を呼ばず、理由を表示する', async () => {
    mocks.findDropConflict.mockReturnValue({ id: 7 })
    await drop({ fromSlotId: 5, toSlotId: 6, userId: 9 })
    expect(mocks.findDropConflict).toHaveBeenCalledWith(5, 6, 9)
    expect(mocks.moveUser).not.toHaveBeenCalled()
    expect(mocks.addUser).not.toHaveBeenCalled()
    expect(mocks.showError).toHaveBeenCalledWith('drop-overlap-text')
  })

  it('AC-29: SHIFT_042 は汎用のエラー処理ではなく、枠の日時入りの文言で通知する', async () => {
    mocks.moveUser.mockRejectedValueOnce({ statusCode: 409, data: { error: { code: 'SHIFT_042' } } })
    await drop({ fromSlotId: 5, toSlotId: 6, userId: 9 })
    expect(mocks.moveUser).toHaveBeenCalledTimes(1)
    expect(mocks.showError).toHaveBeenCalledWith('overlap-conflict-text')
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })
})

describe('シフトボード: 労基法34条の休憩不足の警告（CMP-260909-2155）', () => {
  const shortage = {
    code: 'BREAK_TIME_SHORTAGE', userId: 2, workDate: '2026-11-02',
    workMinutes: 480, breakMinutes: 30, requiredBreakMinutes: 45, slotIds: [11, 12],
  }

  it('管理者の形で閲覧できる人には、BE の判定結果を警告一覧と盤面（該当メンバーのチップ）の両方へ渡す', async () => {
    mocks.getBreakWarnings.mockResolvedValue({ data: [shortage] })
    const w = renderPage()
    await flushPromises()

    expect(mocks.getBreakWarnings).toHaveBeenCalledWith(425)
    expect(w.find('shift-break-warning-panel-stub').exists()).toBe(true)
    expect(w.findComponent({ name: 'ShiftBreakWarningPanel' }).props('warnings')).toEqual([shortage])
    expect(w.findComponent(ShiftBoardMatrix).props('breakWarnings')).toEqual([shortage])
  })

  it('一般メンバーには出さず、API も呼ばない（BE も管理者の形の閲覧に限る）', async () => {
    roleState.roleName = 'MEMBER'
    roleState.scopeAdmin = false
    mocks.getShiftSchedule.mockResolvedValue({
      data: { id: 425, teamId: 9, content: { title: '11月シフト' }, period: { startDate: '2026-11-01', endDate: '2026-11-07', requestDeadline: null }, status: { status: 'PUBLISHED', publishedAt: '2026-10-01T00:00:00Z' } },
    })
    const w = renderPage()
    await flushPromises()

    expect(mocks.getBreakWarnings).not.toHaveBeenCalled()
    expect(w.find('shift-break-warning-panel-stub').exists()).toBe(false)
  })
})
