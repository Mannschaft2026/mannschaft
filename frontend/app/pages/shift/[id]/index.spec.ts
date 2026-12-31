import { computed, ref } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import DashboardErrorState from '~/components/DashboardErrorState.vue'
import type { ShiftScheduleResponse } from '~/types/shift'
import Page from './index.vue'

// #3674 から移設。取得失敗を空状態へ倒さず DashboardErrorState で出し、再試行で全取得をやり直すことを固定する。
const getSchedule = vi.fn()
const listSlots = vi.fn()
const loadPermissions = vi.fn()
const fetchMyTeamsShared = vi.fn()
let role = 'ADMIN'
let hasTeam = true

mockNuxtImport('useRoute', () => () => ({ params: { id: '4' } }))
mockNuxtImport('useTeamStore', () => () => ({
  get myTeams() {
    return hasTeam ? [{ id: 12, slug: 'owned-team', role }] : []
  },
  fetchMyTeamsShared,
}))
mockNuxtImport('useShiftApi', () => () => ({
  getSchedule,
  updateSchedule: vi.fn(),
  transitionStatus: vi.fn(),
  deleteSchedule: vi.fn(),
}))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots }))
mockNuxtImport('useShiftPermission', () => () => {
  const canManage = computed(() => hasTeam && role === 'ADMIN')
  return {
    canManageShift: canManage,
    canViewShift: canManage,
    canViewHourlyRate: canManage,
    isDeputyWithoutManage: computed(() => false),
    isScopeAdmin: computed(() => hasTeam && role === 'ADMIN'),
    loadPermissions,
  }
})
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo'), formatDate: (iso: string) => iso }))

const schedule: ShiftScheduleResponse = {
  id: 4,
  teamId: 12,
  content: { title: '当番予定', periodType: 'WEEKLY', note: null },
  period: { startDate: '2026-10-12', endDate: '2026-10-12', requestDeadline: null },
  status: { status: 'COLLECTING', publishedAt: null, publishedBy: null },
  audit: { createdBy: 1, createdAt: '2026-10-01T03:00:00Z', updatedAt: '2026-10-01T03:00:00Z' },
}

async function mountPage() {
  const wrapper = await mountSuspended(Page)
  await flushPromises()
  return wrapper
}

async function retry(wrapper: Awaited<ReturnType<typeof mountPage>>) {
  await wrapper.get('[data-testid="shift-load-error-retry"]').trigger('click')
  await flushPromises()
}

beforeEach(() => {
  role = 'ADMIN'
  hasTeam = true
  getSchedule.mockReset().mockResolvedValue(schedule)
  listSlots.mockReset().mockResolvedValue([])
  loadPermissions.mockReset().mockResolvedValue({ ok: true })
  fetchMyTeamsShared.mockReset().mockResolvedValue({ ok: true })
})

describe('シフト詳細の取得失敗と再試行', () => {
  it.each([
    ['403', { statusCode: 403 }],
    ['404', { statusCode: 404 }],
  ])('%sは持続エラーを表示し、再試行ボタンは出さない（再試行しても直らない種別）', async (_, error) => {
    getSchedule.mockRejectedValueOnce(error)
    const wrapper = await mountPage()
    expect(wrapper.getComponent(DashboardErrorState).props('error')).toEqual(error)
    expect(wrapper.get('[data-testid="shift-load-error"]').text()).not.toBe('')
    expect(wrapper.find('[data-testid="shift-load-error-retry"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="shift-schedule-delete"]').exists()).toBe(false)
  })

  it.each([
    ['通信断', new TypeError('Failed to fetch')],
    ['API失敗', { statusCode: 500 }],
    ['値なしの失敗', undefined],
  ])('%sでも持続エラーを表示し、再試行で全取得をやり直す', async (_, error) => {
    getSchedule.mockRejectedValueOnce(error)
    const wrapper = await mountPage()
    expect(wrapper.getComponent(DashboardErrorState).props('error')).toEqual(error)
    expect(wrapper.get('[data-testid="shift-load-error"]').text()).not.toBe('')
    expect(wrapper.find('[data-testid="shift-schedule-delete"]').exists()).toBe(false)
    expect(getSchedule).toHaveBeenCalledTimes(1)
    expect(listSlots).toHaveBeenCalledTimes(1)

    await retry(wrapper)
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain(schedule.content.title)
    expect(wrapper.find('[data-testid="shift-schedule-delete"]').exists()).toBe(true)
    expect(getSchedule).toHaveBeenCalledTimes(2)
    expect(listSlots).toHaveBeenCalledTimes(2)
  })

  it('所属一覧の失敗を表示し、再試行で所属一覧から全取得をやり直す', async () => {
    const error = { statusCode: 500 }
    fetchMyTeamsShared.mockResolvedValueOnce({ ok: false, error })
    const wrapper = await mountPage()
    expect(wrapper.getComponent(DashboardErrorState).props('error')).toEqual(error)
    expect(wrapper.text()).not.toContain(schedule.content.title)
    expect(wrapper.find('[data-testid="shift-schedule-delete"]').exists()).toBe(false)
    expect(getSchedule).not.toHaveBeenCalled()
    expect(listSlots).not.toHaveBeenCalled()

    await retry(wrapper)
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain(schedule.content.title)
    expect(wrapper.find('[data-testid="shift-schedule-delete"]').exists()).toBe(true)
    expect(fetchMyTeamsShared).toHaveBeenCalledTimes(2)
    expect(getSchedule).toHaveBeenCalledTimes(1)
    expect(listSlots).toHaveBeenCalledTimes(1)
    expect(loadPermissions).toHaveBeenCalledTimes(1)
  })

  it('slotsだけ失敗しても正常な本文を装わず、再試行で詳細とslotsを再取得する', async () => {
    listSlots.mockRejectedValueOnce({ statusCode: 500 })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain(schedule.content.title)

    await retry(wrapper)
    expect(wrapper.text()).toContain(schedule.content.title)
    expect(getSchedule).toHaveBeenCalledTimes(2)
    expect(listSlots).toHaveBeenCalledTimes(2)
  })

  it('権限取得の失敗を権限なしに倒さずエラー表示し、再試行で権限を取り直す', async () => {
    loadPermissions.mockResolvedValueOnce({ ok: false, error: { statusCode: 500 } })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain(schedule.content.title)

    await retry(wrapper)
    expect(wrapper.text()).toContain(schedule.content.title)
    expect(loadPermissions).toHaveBeenCalledTimes(2)
  })

  it('所属なしの正常応答はエラーにせず本文を表示する', async () => {
    hasTeam = false
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain(schedule.content.title)
    expect(wrapper.find('[data-testid="shift-schedule-delete"]').exists()).toBe(false)
  })

  it.each(['ADMIN', 'MEMBER'])('正常取得時の%s管理CTA境界を維持する', async (actorRole) => {
    role = actorRole
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain(schedule.content.title)
    expect(wrapper.find('[data-testid="shift-load-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="shift-schedule-delete"]').exists()).toBe(actorRole === 'ADMIN')
  })
})
