import { computed } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import ShiftEditPage from '~/pages/shift/[id]/edit.vue'
import ShiftSlotEditDialog from '~/components/shift/ShiftSlotEditDialog.vue'
import type { ShiftScheduleResponse, ShiftSlotResponse } from '~/types/shift'

/**
 * CMP-261125-2115 検分差し戻し（軽微）— 枠の編集ダイアログが 409 で保存できなかった後、
 * シフト編集画面が枠一覧を取り直す（盤面 useShiftBoard の「失敗後の枠再取得」と同じ作法）。
 */
const getSchedule = vi.fn()
const listSlots = vi.fn()
const listPositions = vi.fn()
const captureQuiet = vi.fn()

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
}))
mockNuxtImport('useShiftApi', () => () => ({ getSchedule }))
mockNuxtImport('useShiftSlotApi', () => () => ({
  listSlots,
  deleteSlot: vi.fn(),
  bulkCreateSlots: vi.fn(),
  updateSlot: vi.fn(),
  createSlot: vi.fn(),
}))
mockNuxtImport('useShiftRequestApi', () => () => ({ listRequests: vi.fn(async () => []) }))
mockNuxtImport('useShiftPositionApi', () => () => ({ listPositions }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), showError: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet }))

const schedule: ShiftScheduleResponse = {
  id: 91,
  teamId: 1,
  content: { title: 'conflict reload', periodType: 'WEEKLY', note: null },
  period: { startDate: '2026-10-10', endDate: '2026-10-11', requestDeadline: null },
  status: { status: 'COLLECTING', publishedAt: null, publishedBy: null },
  audit: { createdBy: 3, createdAt: '2026-09-29T00:00:00', updatedAt: '2026-09-29T00:00:00' },
}
const stale: ShiftSlotResponse = {
  version: 0,
  id: 301,
  scheduleId: 91,
  time: { slotDate: '2026-10-10', startTime: '09:00:00', endTime: '12:00:00', endsNextDay: false },
  position: { positionId: null, positionName: null, requiredCount: 2 },
  assignedUserIds: [7],
  assignmentMasked: false,
  note: null,
}
const fresh: ShiftSlotResponse = { ...stale, version: 3, assignedUserIds: [7, 8] }

beforeEach(() => {
  vi.clearAllMocks()
  getSchedule.mockResolvedValue(schedule)
  listPositions.mockResolvedValue([])
})

describe('シフト編集画面: 枠編集の 409 後の枠再取得', () => {
  it('ダイアログが conflict を出したら枠一覧を取り直す', async () => {
    listSlots.mockResolvedValueOnce([stale]).mockResolvedValueOnce([fresh])
    const wrapper = await mountSuspended(ShiftEditPage)
    await flushPromises()
    expect(listSlots).toHaveBeenCalledTimes(1)

    wrapper.findComponent(ShiftSlotEditDialog).vm.$emit('conflict')
    await flushPromises()

    expect(listSlots).toHaveBeenCalledTimes(2)
    expect(listSlots).toHaveBeenLastCalledWith(91)
    expect(captureQuiet).not.toHaveBeenCalled()
  })

  it('再取得の失敗は握りつぶさず captureQuiet に記録する', async () => {
    const reloadError = new Error('network')
    listSlots.mockResolvedValueOnce([stale]).mockRejectedValueOnce(reloadError)
    const wrapper = await mountSuspended(ShiftEditPage)
    await flushPromises()

    wrapper.findComponent(ShiftSlotEditDialog).vm.$emit('conflict')
    await flushPromises()

    expect(captureQuiet).toHaveBeenCalledWith(reloadError, expect.objectContaining({ context: expect.any(String) }))
  })
})
