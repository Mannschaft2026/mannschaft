import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, nextTick } from 'vue'
import ShiftDetailIndex from '~/pages/shift/[id]/index.vue'
import ShiftDetailEdit from '~/pages/shift/[id]/edit.vue'
import ShiftDetailRequests from '~/pages/shift/[id]/requests.vue'
import ShiftDetailWorkConstraints from '~/pages/shift/[id]/work-constraints.vue'
import type { ShiftScheduleResponse } from '~/types/shift'
import { useAuthStore } from '~/stores/useAuthStore'

/**
 * CMP-261010-1432 FE-a: /shift/{id} 系4ページの AC。
 *   AC-E1 取得 403 で DashboardErrorState(forbidden)。本体（タブ・フォーム）を描画しない
 *   AC-E2 404 は再試行ボタンを出さない
 *   AC-E3 5xx は再試行ボタンが出て、押すと初回と同じ取得をやり直す
 *   AC-K1 4ページとも共有タブ nav を出す
 *   AC-N1〜N3,N5 勤務制約: 名前でメンバーを選ぶ・既存除外・表示名・全員に到達できる
 */
const mocks = vi.hoisted(() => ({
  getSchedule: vi.fn(),
  listSlots: vi.fn(),
  listPositions: vi.fn(),
  listRequests: vi.fn(),
  getRequestSummary: vi.fn(),
  listConstraints: vi.fn(),
  getTeamDefault: vi.fn(),
  getAllMembers: vi.fn(),
  getMembers: vi.fn(),
  handleApiError: vi.fn(),
}))

vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({ getAllMembers: mocks.getAllMembers }),
}))
// 出し分けの判定本体は useShiftPermission（app/composables/useShiftPermission.spec.ts で真理値表を検証済み）。
// ここでは管理操作ができる利用者（ADMIN 相当）として振る舞わせる。
mockNuxtImport('useShiftPermission', () => () => ({
  canManageShift: computed(() => true),
  canViewShift: computed(() => true),
  canViewHourlyRate: computed(() => true),
  isDeputyWithoutManage: computed(() => false),
  isScopeAdmin: computed(() => true),
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useRoute', () => () => ({ params: { id: '10' }, path: '/shift/10' }))
mockNuxtImport('useTeamStore', () => () => ({
  myTeams: [{ id: 12, slug: 'team-a', name: 'A', role: 'ADMIN' }],
  fetchMyTeams: async () => {},
  fetchMyTeamsShared: async () => ({ ok: true }),
}))
mockNuxtImport('useShiftApi', () => () => ({
  getSchedule: mocks.getSchedule,
  updateSchedule: vi.fn(),
  transitionStatus: vi.fn(),
  deleteSchedule: vi.fn(),
}))
mockNuxtImport('useShiftSlotApi', () => () => ({
  listSlots: mocks.listSlots,
  deleteSlot: vi.fn(),
  bulkCreateSlots: vi.fn(),
}))
mockNuxtImport('useShiftPositionApi', () => () => ({ listPositions: mocks.listPositions }))
mockNuxtImport('useShiftRequestApi', () => () => ({
  listRequests: mocks.listRequests,
  getRequestSummary: mocks.getRequestSummary,
}))
mockNuxtImport('useMemberWorkConstraintApi', () => () => ({
  listConstraints: mocks.listConstraints,
  getTeamDefault: mocks.getTeamDefault,
  upsertConstraint: vi.fn(),
  upsertTeamDefault: vi.fn(),
  deleteConstraint: vi.fn(),
  deleteTeamDefault: vi.fn(),
}))
mockNuxtImport('useTeamApi', () => () => ({
  getAllMembers: mocks.getAllMembers,
  getMembers: mocks.getMembers,
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useShiftPdf', () => () => ({ isDownloading: false, download: vi.fn() }))

const schedule: ShiftScheduleResponse = {
  id: 10,
  teamId: 12,
  content: { title: '10月第1週', periodType: 'WEEKLY', note: null },
  period: { startDate: '2026-10-01', endDate: '2026-10-07', requestDeadline: null },
  status: { status: 'COLLECTING', publishedAt: null, publishedBy: null },
  audit: { createdBy: 1, createdAt: '', updatedAt: '' },
}

const PAGES = [
  // [名前, コンポーネント, 二段目の取得 API（getSchedule の次に呼ばれるもの）]
  ['index', ShiftDetailIndex, mocks.listSlots],
  ['edit', ShiftDetailEdit, mocks.listSlots],
  ['requests', ShiftDetailRequests, mocks.listRequests],
  ['work-constraints', ShiftDetailWorkConstraints, mocks.listConstraints],
] as const

async function mountPage(component: (typeof PAGES)[number][1]) {
  const wrapper = await mountSuspended(component)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  document.body.innerHTML = ''
  Object.values(mocks).forEach(m => m.mockReset())
  mocks.getSchedule.mockResolvedValue(schedule)
  mocks.listSlots.mockResolvedValue([])
  mocks.listPositions.mockResolvedValue([])
  mocks.listRequests.mockResolvedValue([])
  mocks.getRequestSummary.mockResolvedValue({
    totalMembers: 0, submittedCount: 0, pendingCount: 0,
    preferredCount: 0, availableCount: 0, weakRestCount: 0, strongRestCount: 0, absoluteRestCount: 0,
  })
  mocks.listConstraints.mockResolvedValue([])
  mocks.getTeamDefault.mockResolvedValue(null)
  mocks.getAllMembers.mockResolvedValue({ data: [] })
})

it('詳細ではプロフィールTZにかかわらず月末をまたぐ期間と各行が揃う', async () => {
  mocks.getSchedule.mockResolvedValue({
    ...schedule,
    period: { startDate: '2026-09-30', endDate: '2026-10-02', requestDeadline: null },
  })
  const wrapper = await mountPage(ShiftDetailIndex)
  try {
    useAuthStore().user = {
      id: 1, email: 'test@example.com', fullName: 'Test User', profileImageUrl: null, timezone: 'America/Los_Angeles',
    }
    await nextTick()
    expect(wrapper.text()).toContain('09/30/2026 – 10/02/2026')
    const rows = wrapper.get('[data-testid="shift-overview-calendar"]').findAll('tbody tr')
    expect(rows.map(row => row.get('td span').text())).toEqual(['Sep 30', 'Oct 1', 'Oct 2'])
  } finally {
    useAuthStore().user = null
    wrapper.unmount()
  }
})

it.each([
  ['America/Los_Angeles', 0],
  ['America/Santiago', 1],
] as const)('端末TZ %s でも日別行に期間の最終日を含める', async (timezone, midnightHour) => {
  const originalTimezone = process.env.TZ
  process.env.TZ = timezone
  try {
    expect(new Date(2026, 8, 6).getHours()).toBe(midnightHour)
    mocks.getSchedule.mockResolvedValue({
      ...schedule,
      period: { startDate: '2026-09-05', endDate: '2026-09-07', requestDeadline: null },
    })
    const wrapper = await mountPage(ShiftDetailIndex)
    try {
      expect(wrapper.text()).toContain('09/05/2026 – 09/07/2026')
      const rows = wrapper.get('[data-testid="shift-overview-calendar"]').findAll('tbody tr')
      expect(rows.map(row => row.get('td span').text())).toEqual(['Sep 5', 'Sep 6', 'Sep 7'])
    } finally {
      wrapper.unmount()
    }
  } finally {
    if (originalTimezone === undefined) delete process.env.TZ
    else process.env.TZ = originalTimezone
  }
})

it('詳細の日別行は長い期間でも61行まで出す', async () => {
  mocks.getSchedule.mockResolvedValue({
    ...schedule,
    period: { startDate: '2026-09-01', endDate: '2026-12-01', requestDeadline: null },
  })
  const wrapper = await mountPage(ShiftDetailIndex)
  try {
    expect(wrapper.get('[data-testid="shift-overview-calendar"]').findAll('tbody tr')).toHaveLength(61)
  } finally {
    wrapper.unmount()
  }
})

describe.each(PAGES)('/shift/{id} %s の取得失敗（AC-E1〜E3）', (_name, component, secondary) => {
  it('対照: 取得成功のときはエラー状態を出さず、共有タブ nav を出す（AC-K1）', async () => {
    const wrapper = await mountPage(component)
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="shift-tab-overview"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="shift-tab-change-requests"]').exists()).toBe(true)
  })

  it('AC-E1: シフト表取得が 403 なら forbidden を描画し、タブ・本体を描画しない', async () => {
    mocks.getSchedule.mockRejectedValue({ statusCode: 403 })
    const wrapper = await mountPage(component)
    const state = wrapper.find('[data-testid="shift-load-error"]')
    expect(state.exists()).toBe(true)
    expect(state.text()).toContain("This page isn't available for this account")
    expect(wrapper.find('[data-testid="shift-tab-overview"]').exists()).toBe(false)
  })

  it('AC-E1: 二段目の取得（スロット・希望・勤務制約）が 403 でも空状態に倒さず forbidden を描画する', async () => {
    secondary.mockRejectedValue({ statusCode: 403 })
    const wrapper = await mountPage(component)
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('スロットがありません')
  })

  it('AC-E2: 404 は再試行ボタンを出さない', async () => {
    mocks.getSchedule.mockRejectedValue({ statusCode: 404 })
    const wrapper = await mountPage(component)
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="shift-load-error-retry"]').exists()).toBe(false)
  })

  it('AC-E3: 5xx は再試行ボタンが出て、押すと初回と同じ取得（getSchedule）をやり直す', async () => {
    mocks.getSchedule.mockRejectedValueOnce({ statusCode: 500 })
    const wrapper = await mountPage(component)
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(true)

    await wrapper.find('[data-testid="shift-load-error-retry"]').trigger('click')
    await flushPromises()

    expect(mocks.getSchedule).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="shift-tab-overview"]').exists()).toBe(true)
  })
})

function member(userId: number, displayName: string) {
  return { userId, displayName, avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01T00:00:00' }
}

function constraint(userId: number | null) {
  return {
    id: userId ?? 1, teamId: 12, userId,
    maxMonthlyHours: null, maxMonthlyDays: 20, maxConsecutiveDays: null,
    maxNightShiftsPerMonth: null, minRestHoursBetweenShifts: null, note: null,
  }
}

async function openAddDialog() {
  const wrapper = await mountPage(ShiftDetailWorkConstraints)
  await wrapper.find('[data-testid="work-constraint-add-member"]').trigger('click')
  await flushPromises()
  await nextTick()
  return wrapper
}

function option(userId: number): HTMLElement | null {
  return document.body.querySelector<HTMLElement>(`[data-testid="work-constraint-member-option-${userId}"]`)
}

describe('勤務制約ページ メンバー選択（AC-N1〜N3 / AC-N5）', () => {
  it('AC-N1: メンバーを追加はチームのメンバー一覧から名前で選ぶ。ID の手入力欄は無い', async () => {
    mocks.getAllMembers.mockResolvedValue({ data: [member(1, '山田花子'), member(2, '佐藤太郎')] })
    await openAddDialog()

    expect(mocks.getAllMembers).toHaveBeenCalledWith('team-a')
    expect(option(1)?.textContent).toContain('山田花子')
    expect(option(2)?.textContent).toContain('佐藤太郎')
    expect(document.body.querySelector('[role="dialog"] .p-inputnumber')).toBeNull()
    expect(document.body.querySelector('[role="dialog"] input[type="number"]')).toBeNull()
    expect(document.body.textContent).not.toContain('ユーザーID')
  })

  it('AC-N2: 個別制約が既にあるメンバーは選択肢に出ない（重複追加できない）', async () => {
    mocks.getAllMembers.mockResolvedValue({ data: [member(1, '山田花子'), member(2, '佐藤太郎')] })
    mocks.listConstraints.mockResolvedValue([constraint(2)])
    await openAddDialog()

    expect(option(1)).not.toBeNull()
    expect(option(2)).toBeNull()
  })

  it('AC-N3: カードは表示名で出て「ユーザー #5」形式を出さない。名前が引けなければ「不明なユーザー」', async () => {
    mocks.getAllMembers.mockResolvedValue({ data: [member(1, '山田花子')] })
    mocks.listConstraints.mockResolvedValue([constraint(1), constraint(5)])
    const wrapper = await mountPage(ShiftDetailWorkConstraints)

    expect(wrapper.find('[data-testid="work-constraint-card-1"]').text()).toContain('山田花子')
    expect(wrapper.find('[data-testid="work-constraint-card-5"]').text()).toContain('Unknown user')
    expect(wrapper.text()).not.toMatch(/ユーザー\s*#\s*\d/)
  })

  it('AC-N3: メンバー取得失敗は通常画面に失敗表示と再試行を出し、失敗中は編集・削除できず、再試行成功で名前が出る', async () => {
    mocks.getAllMembers.mockRejectedValueOnce({ statusCode: 500 })
    mocks.listConstraints.mockResolvedValue([constraint(1)])
    const wrapper = await mountPage(ShiftDetailWorkConstraints)

    // 通常画面（ダイアログを開かない状態）に失敗表示と再試行がある
    expect(wrapper.find('[data-testid="work-constraint-page-members-error"]').exists()).toBe(true)
    // 誰の制約か分からない状態では編集・削除の入口（カード展開）を塞ぐ
    const toggle = wrapper.find('[data-testid="work-constraint-card-toggle-1"]')
    expect(toggle.attributes('disabled')).toBeDefined()
    await toggle.trigger('click')
    expect(wrapper.find('[data-testid="work-constraint-card-1"] form, [data-testid="work-constraint-card-1"] button[type="submit"]').exists()).toBe(false)

    mocks.getAllMembers.mockResolvedValue({ data: [member(1, '山田花子')] })
    await wrapper.find('[data-testid="work-constraint-page-members-error-retry"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="work-constraint-page-members-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="work-constraint-card-1"]').text()).toContain('山田花子')
    expect(wrapper.find('[data-testid="work-constraint-card-toggle-1"]').attributes('disabled')).toBeUndefined()
  })

  it('AC-N5: メンバー一覧の取得件数上限を超えるチームでも全員に到達できる（全件取得 API を使う）', async () => {
    const many = Array.from({ length: 250 }, (_, i) => member(i + 1, `メンバー${i + 1}`))
    mocks.getAllMembers.mockResolvedValue({ data: many })
    await openAddDialog()

    expect(mocks.getMembers).not.toHaveBeenCalled()
    expect(option(250)?.textContent).toContain('メンバー250')

    // 名前検索で絞り込める
    const search = document.body.querySelector<HTMLInputElement>('[data-testid="work-constraint-member-search"]')!
    search.value = 'メンバー250'
    search.dispatchEvent(new Event('input'))
    await nextTick()
    expect(option(250)).not.toBeNull()
    expect(option(1)).toBeNull()
  })

  it('AC-N1: 選んで確定するとそのメンバーのカードが出る', async () => {
    mocks.getAllMembers.mockResolvedValue({ data: [member(1, '山田花子')] })
    const wrapper = await openAddDialog()

    option(1)!.click()
    await nextTick()
    document.body.querySelector<HTMLButtonElement>('[data-testid="work-constraint-add-confirm"]')!.click()
    await flushPromises()

    expect(wrapper.find('[data-testid="work-constraint-card-1"]').exists()).toBe(true)
  })
})
