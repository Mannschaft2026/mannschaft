import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ShiftSlotEditDialog from '~/components/shift/ShiftSlotEditDialog.vue'
import type { ShiftSlotResponse } from '~/types/shift'

/** ShiftSlotEditDialog — CMP-261125-2115 AC-30: 時刻変更が 409 SHIFT_042 のとき、重なる枠の日時を示す。 */
const mocks = vi.hoisted(() => ({
  updateSlot: vi.fn(),
  createSlot: vi.fn(),
  handleApiError: vi.fn(),
  showError: vi.fn(),
  success: vi.fn(),
}))
mockNuxtImport('useShiftSlotApi', () => () => ({ updateSlot: mocks.updateSlot, createSlot: mocks.createSlot }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.showError, success: mocks.success }))

const slotData: ShiftSlotResponse = {
  version: 1,
  id: 5,
  scheduleId: 1,
  time: { slotDate: '2027-03-09', startTime: '09:00:00', endTime: '12:00:00', endsNextDay: false },
  position: { positionId: null, positionName: null, requiredCount: 1 },
  assignedUserIds: [9],
  assignmentMasked: false,
  note: null,
}

async function mountDialog() {
  return mountSuspended(ShiftSlotEditDialog, {
    props: { visible: true, scheduleId: 1, slotData, positions: [] },
    global: { stubs: { Dialog: { template: '<div><slot /><slot name="footer" /></div>' } } },
  })
}

async function clickSave(w: Awaited<ReturnType<typeof mountDialog>>) {
  const save = w.findAll('button').find((b) => b.html().includes('pi-check'))
  expect(save).toBeDefined()
  await save!.trigger('click')
  await flushPromises()
}

beforeEach(() => vi.clearAllMocks())

describe('ShiftSlotEditDialog 409 SHIFT_042', () => {
  it('conflicts の日時を含む理由を表示し、汎用のエラー処理には流さず、ダイアログは閉じない', async () => {
    mocks.updateSlot.mockRejectedValueOnce({
      statusCode: 409,
      data: { error: { code: 'SHIFT_042', details: { conflicts: [
        { userId: 9, slotId: 11, slotDate: '2027-03-09', startTime: '11:00:00', endTime: '14:00', endsNextDay: false },
      ] } } },
    })
    const w = await mountDialog()
    await clickSave(w)

    expect(mocks.updateSlot).toHaveBeenCalledTimes(1)
    expect(mocks.showError).toHaveBeenCalledTimes(1)
    const message = String(mocks.showError.mock.calls[0]![0])
    expect(message).toContain('11:00')
    expect(message).toContain('14:00')
    expect(mocks.handleApiError).not.toHaveBeenCalled()
    expect(w.emitted('saved')).toBeUndefined()
    expect(w.emitted('update:visible')).toBeUndefined()
  })

  it('SHIFT_042 以外の失敗は従来どおり handleApiError に任せる', async () => {
    const err = { statusCode: 409, data: { error: { code: 'SHIFT_018' } } }
    mocks.updateSlot.mockRejectedValueOnce(err)
    const w = await mountDialog()
    await clickSave(w)
    expect(mocks.handleApiError).toHaveBeenCalledWith(err)
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('409 SHIFT_042 のあとは conflict を発火し、親に枠一覧を取り直させる', async () => {
    mocks.updateSlot.mockRejectedValueOnce({
      statusCode: 409,
      data: { error: { code: 'SHIFT_042', details: { conflicts: [
        { userId: 9, slotId: 11, slotDate: '2027-03-09', startTime: '11:00:00', endTime: '14:00', endsNextDay: false },
      ] } } },
    })
    const w = await mountDialog()
    await clickSave(w)
    expect(w.emitted('conflict')).toHaveLength(1)
  })

  it('ほかの 409（版競合 SHIFT_018）でも conflict を発火する', async () => {
    mocks.updateSlot.mockRejectedValueOnce({ statusCode: 409, data: { error: { code: 'SHIFT_018' } } })
    const w = await mountDialog()
    await clickSave(w)
    expect(w.emitted('conflict')).toHaveLength(1)
  })

  it('409 以外（500）では conflict を発火しない', async () => {
    mocks.updateSlot.mockRejectedValueOnce({ statusCode: 500, data: { error: { code: 'COMMON_500' } } })
    const w = await mountDialog()
    await clickSave(w)
    expect(w.emitted('conflict')).toBeUndefined()
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
  })
})
