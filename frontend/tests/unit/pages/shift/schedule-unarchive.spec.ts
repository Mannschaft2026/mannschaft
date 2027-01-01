import { computed } from 'vue'
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import ShiftDetailPage from '~/pages/shift/[id]/index.vue'
import type { ShiftScheduleResponse, ShiftScheduleStatus } from '~/types/shift'

/**
 * CMP-261203-1211 / 1212: シフト表詳細の「アーカイブ解除」と、公開・アーカイブの確認。
 * 確認ダイアログ本体は useShiftScheduleTransitionConfirm（composable の spec で検証済み）。ここは画面の分岐を見る。
 * テスト環境の表示言語は en。
 */

const getSchedule = vi.fn()
const transitionStatus = vi.fn()
const unarchiveSchedule = vi.fn()
const listSlots = vi.fn()
const notifySuccess = vi.fn()
const notifyError = vi.fn()
const handleApiError = vi.fn()
const confirmPublish = vi.fn()
const confirmArchive = vi.fn()
const confirmUnarchive = vi.fn()

mockNuxtImport('useShiftPermission', () => () => ({
  canManageShift: computed(() => true),
  canViewShift: computed(() => true),
  canViewHourlyRate: computed(() => true),
  isDeputyWithoutManage: computed(() => false),
  isScopeAdmin: computed(() => true),
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useRoute', () => () => ({ params: { id: '91' } }))
mockNuxtImport('useTeamStore', () => () => ({
  myTeams: [{ id: 1, role: 'ADMIN' }],
  fetchMyTeams: vi.fn(async () => {}),
  fetchMyTeamsShared: async () => ({ ok: true }),
}))
mockNuxtImport('useShiftApi', () => () => ({
  getSchedule,
  updateSchedule: vi.fn(),
  transitionStatus,
  unarchiveSchedule,
  deleteSchedule: vi.fn(),
}))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots }))
mockNuxtImport('useShiftScheduleTransitionConfirm', () => () => ({ confirmPublish, confirmArchive, confirmUnarchive }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo'), formatDate: (iso: string) => iso }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useNotification', () => () => ({ success: notifySuccess, error: notifyError }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))

const NOW = new Date('2026-12-10T03:00:00Z') // 2026-12-10 12:00 JST

function scheduleOf(
  status: ShiftScheduleStatus,
  opts: { endDate?: string, publishedAt?: string | null } = {},
): ShiftScheduleResponse {
  const publishedAt = opts.publishedAt === undefined ? '2026-11-01T09:00:00' : opts.publishedAt
  return {
    id: 91,
    teamId: 1,
    content: { title: 'アーカイブ対象', periodType: 'WEEKLY', note: null },
    period: { startDate: '2026-11-25', endDate: opts.endDate ?? '2026-12-08', requestDeadline: null },
    status: { status, publishedAt, publishedBy: publishedAt ? 3 : null },
    audit: { createdBy: 3, createdAt: '2026-09-29T00:00:00', updatedAt: '2026-09-29T00:00:00' },
  }
}

async function mountPage(schedule: ShiftScheduleResponse) {
  getSchedule.mockResolvedValue(schedule)
  listSlots.mockResolvedValue([])
  const wrapper = await mountSuspended(ShiftDetailPage)
  for (let i = 0; i < 5; i++) await Promise.resolve()
  return wrapper
}

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(NOW)
  for (const m of [getSchedule, transitionStatus, unarchiveSchedule, listSlots, notifySuccess, notifyError, handleApiError, confirmPublish, confirmArchive, confirmUnarchive]) m.mockReset()
})

afterEach(() => {
  vi.useRealTimers()
})

describe('アーカイブ解除ボタンの表示・無効化', () => {
  it('ARCHIVED で期限内なら有効なボタンを出し、理由は出さない', async () => {
    const wrapper = await mountPage(scheduleOf('ARCHIVED'))
    const button = wrapper.get('[data-testid="shift-unarchive"]')
    expect(button.attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="shift-unarchive-block-reason"]').exists()).toBe(false)
  })

  it('期間終了のちょうど7日前の日までは有効（境界）', async () => {
    const wrapper = await mountPage(scheduleOf('ARCHIVED', { endDate: '2026-12-03' }))
    expect(wrapper.get('[data-testid="shift-unarchive"]').attributes('disabled')).toBeUndefined()
  })

  it('期間終了から7日を過ぎていたら無効にし、理由を表示する', async () => {
    const wrapper = await mountPage(scheduleOf('ARCHIVED', { endDate: '2026-12-02' }))
    expect(wrapper.get('[data-testid="shift-unarchive"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="shift-unarchive-block-reason"]').text()).toContain('more than 7 days')
  })

  it('一度も公開していない（publishedAt が null）なら無効にし、理由を表示する', async () => {
    const wrapper = await mountPage(scheduleOf('ARCHIVED', { publishedAt: null }))
    expect(wrapper.get('[data-testid="shift-unarchive"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="shift-unarchive-block-reason"]').text()).toContain('never published')
  })

  it.each(['DRAFT', 'COLLECTING', 'ADJUSTING', 'PUBLISHED'] as const)('%s ではボタンも理由も出さない', async (status) => {
    const wrapper = await mountPage(scheduleOf(status))
    expect(wrapper.find('[data-testid="shift-unarchive"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="shift-unarchive-block-reason"]').exists()).toBe(false)
  })

  it('アーカイブボタンは主ボタンではなく危険な操作の見た目（danger・outlined）', async () => {
    const wrapper = await mountPage(scheduleOf('PUBLISHED'))
    const classes = wrapper.get('[data-testid="shift-transition-ARCHIVED"]').classes()
    expect(classes).toContain('p-button-danger')
    expect(classes).toContain('p-button-outlined')
  })
})

describe('アーカイブ解除の実行', () => {
  it('確認で承認すると専用 API を呼び、成功を知らせる（汎用の遷移 API は使わない）', async () => {
    confirmUnarchive.mockResolvedValue(true)
    unarchiveSchedule.mockResolvedValue(scheduleOf('PUBLISHED'))
    const wrapper = await mountPage(scheduleOf('ARCHIVED'))

    await wrapper.get('[data-testid="shift-unarchive"]').trigger('click')
    for (let i = 0; i < 5; i++) await Promise.resolve()

    expect(confirmUnarchive).toHaveBeenCalledWith(91)
    expect(unarchiveSchedule).toHaveBeenCalledWith(91)
    expect(transitionStatus).not.toHaveBeenCalled()
    expect(notifySuccess).toHaveBeenCalled()
  })

  it('確認をキャンセルすると API を呼ばない', async () => {
    confirmUnarchive.mockResolvedValue(false)
    const wrapper = await mountPage(scheduleOf('ARCHIVED'))

    await wrapper.get('[data-testid="shift-unarchive"]').trigger('click')
    for (let i = 0; i < 5; i++) await Promise.resolve()

    expect(unarchiveSchedule).not.toHaveBeenCalled()
    expect(notifySuccess).not.toHaveBeenCalled()
  })

  it.each([
    ['SHIFT_051', 'more than 7 days'],
    ['SHIFT_052', 'never published'],
  ])('API が 409 %s を返したら、その理由を利用者に見せる', async (code, expected) => {
    confirmUnarchive.mockResolvedValue(true)
    unarchiveSchedule.mockRejectedValue({ statusCode: 409, data: { error: { code, message: 'BE message' } } })
    const wrapper = await mountPage(scheduleOf('ARCHIVED'))

    await wrapper.get('[data-testid="shift-unarchive"]').trigger('click')
    for (let i = 0; i < 5; i++) await Promise.resolve()

    expect(notifyError).toHaveBeenCalledTimes(1)
    expect(notifyError.mock.calls[0]![1]).toContain(expected)
    expect(handleApiError).not.toHaveBeenCalled()
    expect(notifySuccess).not.toHaveBeenCalled()
  })

  it('409 SHIFT_012（状態が合わない）などは通常のエラー処理へ回す', async () => {
    confirmUnarchive.mockResolvedValue(true)
    const error = { statusCode: 409, data: { error: { code: 'SHIFT_012' } } }
    unarchiveSchedule.mockRejectedValue(error)
    const wrapper = await mountPage(scheduleOf('ARCHIVED'))

    await wrapper.get('[data-testid="shift-unarchive"]').trigger('click')
    for (let i = 0; i < 5; i++) await Promise.resolve()

    expect(handleApiError).toHaveBeenCalledWith(error)
    expect(notifyError).not.toHaveBeenCalled()
  })
})

describe('公開とアーカイブも共通の確認を通る（CMP-261203-1212）', () => {
  it('確定公開は confirmPublish に取得済みの枠を渡し、承認で遷移する', async () => {
    confirmPublish.mockResolvedValue(true)
    transitionStatus.mockResolvedValue(scheduleOf('PUBLISHED'))
    const wrapper = await mountPage(scheduleOf('ADJUSTING', { publishedAt: null }))

    await wrapper.get('[data-testid="shift-transition-PUBLISHED"]').trigger('click')
    for (let i = 0; i < 5; i++) await Promise.resolve()

    expect(confirmPublish).toHaveBeenCalledWith(91, [])
    expect(transitionStatus).toHaveBeenCalledWith(91, 'PUBLISHED')
  })

  it('確定公開の確認をキャンセルすると遷移しない', async () => {
    confirmPublish.mockResolvedValue(false)
    const wrapper = await mountPage(scheduleOf('ADJUSTING', { publishedAt: null }))

    await wrapper.get('[data-testid="shift-transition-PUBLISHED"]').trigger('click')
    for (let i = 0; i < 5; i++) await Promise.resolve()

    expect(transitionStatus).not.toHaveBeenCalled()
  })

  it('アーカイブは confirmArchive を通り、承認で遷移する', async () => {
    confirmArchive.mockResolvedValue(true)
    transitionStatus.mockResolvedValue(scheduleOf('ARCHIVED'))
    const wrapper = await mountPage(scheduleOf('PUBLISHED'))

    await wrapper.get('[data-testid="shift-transition-ARCHIVED"]').trigger('click')
    for (let i = 0; i < 5; i++) await Promise.resolve()

    expect(confirmArchive).toHaveBeenCalledWith(91)
    expect(transitionStatus).toHaveBeenCalledWith(91, 'ARCHIVED')
  })

  it('アーカイブの確認をキャンセルすると何も変わらない', async () => {
    confirmArchive.mockResolvedValue(false)
    const wrapper = await mountPage(scheduleOf('PUBLISHED'))

    await wrapper.get('[data-testid="shift-transition-ARCHIVED"]').trigger('click')
    for (let i = 0; i < 5; i++) await Promise.resolve()

    expect(transitionStatus).not.toHaveBeenCalled()
    expect(notifySuccess).not.toHaveBeenCalled()
  })
})

describe('状態の競合（409 SHIFT_012）では最新の状態を読み直す（ALIC-2）', () => {
  const conflict = { statusCode: 409, data: { error: { code: 'SHIFT_012' } } }

  it('アーカイブが SHIFT_012 で失敗したら、エラーを見せたうえで詳細を読み直し、表示が最新になる', async () => {
    confirmArchive.mockResolvedValue(true)
    transitionStatus.mockRejectedValue(conflict)
    const wrapper = await mountPage(scheduleOf('PUBLISHED'))
    expect(getSchedule).toHaveBeenCalledTimes(1)
    getSchedule.mockResolvedValue(scheduleOf('ARCHIVED'))

    await wrapper.get('[data-testid="shift-transition-ARCHIVED"]').trigger('click')
    for (let i = 0; i < 8; i++) await Promise.resolve()

    expect(handleApiError).toHaveBeenCalledWith(conflict)
    expect(getSchedule).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="shift-transition-ARCHIVED"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="shift-unarchive"]').exists()).toBe(true)
  })

  it('アーカイブ解除が SHIFT_012 で失敗したら、エラーを見せたうえで詳細を読み直し、表示が最新になる', async () => {
    confirmUnarchive.mockResolvedValue(true)
    unarchiveSchedule.mockRejectedValue(conflict)
    const wrapper = await mountPage(scheduleOf('ARCHIVED'))
    expect(getSchedule).toHaveBeenCalledTimes(1)
    getSchedule.mockResolvedValue(scheduleOf('PUBLISHED'))

    await wrapper.get('[data-testid="shift-unarchive"]').trigger('click')
    for (let i = 0; i < 8; i++) await Promise.resolve()

    expect(handleApiError).toHaveBeenCalledWith(conflict)
    expect(getSchedule).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="shift-unarchive"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="shift-transition-ARCHIVED"]').exists()).toBe(true)
  })

  it('競合以外のエラー（500）では読み直さない', async () => {
    confirmArchive.mockResolvedValue(true)
    transitionStatus.mockRejectedValue({ statusCode: 500 })
    const wrapper = await mountPage(scheduleOf('PUBLISHED'))

    await wrapper.get('[data-testid="shift-transition-ARCHIVED"]').trigger('click')
    for (let i = 0; i < 8; i++) await Promise.resolve()

    expect(handleApiError).toHaveBeenCalled()
    expect(getSchedule).toHaveBeenCalledTimes(1)
  })
})
