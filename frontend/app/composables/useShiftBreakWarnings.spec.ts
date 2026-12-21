import { beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { ShiftBreakWarning, ShiftSlotResponse } from '~/types/shift'

const { api } = vi.hoisted(() => ({ api: { getBreakWarnings: vi.fn() } }))
mockNuxtImport('useShiftApi', () => () => api)
const { useShiftBreakWarnings } = await import('~/composables/useShiftBreakWarnings')

function warning(userId: number): ShiftBreakWarning {
  return {
    code: 'BREAK_TIME_SHORTAGE', userId, workDate: '2026-03-02',
    workMinutes: 480, breakMinutes: 30, requiredBreakMinutes: 45, slotIds: [1, 2],
  }
}
function slot(id: number): ShiftSlotResponse {
  return {
    id, scheduleId: 1, version: 0,
    time: { slotDate: '2026-03-02', startTime: '09:00', endTime: '13:00', endsNextDay: false },
    position: { positionId: null, positionName: null, requiredCount: 1 },
    assignedUserIds: [], assignmentMasked: false, note: null,
  }
}
function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((done) => { resolve = done })
  return { promise, resolve }
}

beforeEach(() => vi.resetAllMocks())

describe('CMP-260909-2155 休憩不足の警告の取得', () => {
  it('閲覧できるときは枠一覧が置き換わるたびに BE から取り直す（判定は FE で計算しない）', async () => {
    api.getBreakWarnings.mockResolvedValueOnce({ data: [] }).mockResolvedValueOnce({ data: [warning(7)] })
    const slots = ref<ShiftSlotResponse[]>([])
    const state = useShiftBreakWarnings(ref(1), slots, ref(true))

    slots.value = [slot(1)]
    await flushPromises()
    expect(api.getBreakWarnings).toHaveBeenLastCalledWith(1)
    expect(state.warnings.value).toEqual([])

    slots.value = [slot(1), slot(2)]
    await flushPromises()
    expect(api.getBreakWarnings).toHaveBeenCalledTimes(2)
    expect(state.warnings.value).toEqual([warning(7)])
  })

  it('閲覧できない（管理者の形でない）ときは API を呼ばない', async () => {
    const slots = ref<ShiftSlotResponse[]>([])
    const state = useShiftBreakWarnings(ref(1), slots, ref(false))

    slots.value = [slot(1)]
    await flushPromises()
    expect(api.getBreakWarnings).not.toHaveBeenCalled()
    expect(state.warnings.value).toEqual([])
    expect(state.error.value).toBeUndefined()
  })

  it('取得の失敗は握りつぶさず error に持ち、古い警告を残さない。再試行で回復する', async () => {
    api.getBreakWarnings.mockResolvedValueOnce({ data: [warning(7)] })
      .mockRejectedValueOnce(new Error('通信断'))
      .mockResolvedValueOnce({ data: [] })
    const slots = ref<ShiftSlotResponse[]>([])
    const state = useShiftBreakWarnings(ref(1), slots, ref(true))

    await state.reload()
    expect(state.warnings.value).toHaveLength(1)
    await state.reload()
    expect(state.error.value).toBeInstanceOf(Error)
    expect(state.warnings.value).toEqual([])
    await state.reload()
    expect(state.error.value).toBeUndefined()
  })

  it('後から始めた取得より遅れて返った古い応答で上書きしない', async () => {
    const first = deferred<{ data: ShiftBreakWarning[] }>()
    api.getBreakWarnings.mockReturnValueOnce(first.promise).mockResolvedValueOnce({ data: [] })
    const state = useShiftBreakWarnings(ref(1), ref<ShiftSlotResponse[]>([]), ref(true))

    const stale = state.reload()
    await state.reload()
    first.resolve({ data: [warning(7)] })
    await stale
    await nextTick()
    expect(state.warnings.value).toEqual([])
  })
})
