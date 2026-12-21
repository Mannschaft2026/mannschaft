import { defineComponent, h } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useShiftScheduleTransitionConfirm } from './useShiftScheduleTransitionConfirm'
import type { ShiftSlotResponse } from '~/types/shift'

/**
 * CMP-261203-1211 / 1212: 公開・アーカイブ・アーカイブ解除の確認ダイアログ。
 * 文言は en 辞書（shift.transitionConfirm.*）で照合する。
 */

interface ConfirmOptions {
  header?: string
  message?: string
  acceptLabel?: string
  accept: () => void
  reject?: () => void
  onHide?: () => void
}

const getStatusImpact = vi.fn()
const listSlots = vi.fn()
const handleApiError = vi.fn()
let lastConfirm: ConfirmOptions | null = null

mockNuxtImport('useShiftApi', () => () => ({ getStatusImpact }))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useConfirm', () => () => ({
  require: (options: ConfirmOptions) => {
    lastConfirm = options
  },
}))

function slot(id: number, required: number, assigned: number[], masked = false): ShiftSlotResponse {
  return {
    version: 0,
    id,
    scheduleId: 5,
    time: { slotDate: '2026-12-10', startTime: '09:00', endTime: '17:00', endsNextDay: false },
    position: { positionId: 1, positionName: 'レジ', requiredCount: required },
    assignedUserIds: assigned,
    assignmentMasked: masked,
    note: null,
  }
}

type Api = ReturnType<typeof useShiftScheduleTransitionConfirm>

async function mountApi(): Promise<Api> {
  let api: Api | null = null
  await mountSuspended(defineComponent({
    setup() {
      api = useShiftScheduleTransitionConfirm()
      return () => h('div')
    },
  }))
  if (!api) throw new Error('composable を初期化できませんでした')
  return api
}

/** 確認ダイアログが開くまで待つ（確認の準備が非同期のため）。 */
async function dialog(): Promise<ConfirmOptions> {
  for (let i = 0; i < 20 && !lastConfirm; i++) await Promise.resolve()
  if (!lastConfirm) throw new Error('確認ダイアログが開いていません')
  return lastConfirm
}

beforeEach(() => {
  getStatusImpact.mockReset()
  listSlots.mockReset()
  handleApiError.mockReset()
  lastConfirm = null
})

describe('confirmPublish（確定公開の確認）', () => {
  it('人員不足の枠が無ければ警告を出さず、承認で true を返す', async () => {
    const { confirmPublish } = await mountApi()
    const result = confirmPublish(5, [slot(1, 2, [10, 11])])
    const d = await dialog()
    expect(d.message).not.toContain('understaffed')
    d.accept()
    await expect(result).resolves.toBe(true)
  })

  it('isSlotUnderStaffed の枠の件数を警告に出す（割当が伏せられた枠は数えない）', async () => {
    const { confirmPublish } = await mountApi()
    const result = confirmPublish(5, [slot(1, 2, [10]), slot(2, 1, []), slot(3, 1, [], true), slot(4, 1, [12])])
    const d = await dialog()
    expect(d.message).toContain('2 slot(s) are understaffed')
    d.reject?.()
    await expect(result).resolves.toBe(false)
    expect(listSlots).not.toHaveBeenCalled()
  })

  it('枠を渡されない（一覧画面）ときは API から取得して判定する', async () => {
    listSlots.mockResolvedValue([slot(1, 3, [10])])
    const { confirmPublish } = await mountApi()
    const result = confirmPublish(5)
    const d = await dialog()
    expect(listSlots).toHaveBeenCalledWith(5)
    expect(d.message).toContain('1 slot(s) are understaffed')
    d.accept()
    await expect(result).resolves.toBe(true)
  })

  it('枠の取得に失敗したらエラーを見せ、確認を出さず false を返す', async () => {
    const error = new Error('boom')
    listSlots.mockRejectedValue(error)
    const { confirmPublish } = await mountApi()
    await expect(confirmPublish(5)).resolves.toBe(false)
    expect(handleApiError).toHaveBeenCalledWith(error, expect.any(String))
    expect(lastConfirm).toBeNull()
  })

  it('× やマスククリックで閉じた（onHide のみ）ときは false', async () => {
    const { confirmPublish } = await mountApi()
    const result = confirmPublish(5, [])
    const d = await dialog()
    d.onHide?.()
    await expect(result).resolves.toBe(false)
  })

  it('承認後に onHide が呼ばれても結果は true のまま', async () => {
    const { confirmPublish } = await mountApi()
    const result = confirmPublish(5, [])
    const d = await dialog()
    d.accept()
    d.onHide?.()
    await expect(result).resolves.toBe(true)
  })
})

describe('confirmArchive（アーカイブの確認）', () => {
  it('ARCHIVE の影響件数を取得し、取り消される ToDo の件数を見せる', async () => {
    getStatusImpact.mockResolvedValue({ action: 'ARCHIVE', todoCancelCount: 4, todoReopenCount: 0 })
    const { confirmArchive } = await mountApi()
    const result = confirmArchive(5)
    const d = await dialog()
    expect(getStatusImpact).toHaveBeenCalledWith(5, 'ARCHIVE')
    expect(d.message).toContain('4 unfinished assignee ToDo(s)')
    expect(getStatusImpact).toHaveBeenCalledTimes(1)
    d.accept()
    await expect(result).resolves.toBe(true)
  })

  it('取消は日付を問わない未完了の ToDo 全件で、期間が終わった枠は解除しても戻らないことを案内する（ALIC-1）', async () => {
    getStatusImpact.mockResolvedValue({ action: 'ARCHIVE', todoCancelCount: 2, todoReopenCount: 0 })
    const { confirmArchive } = await mountApi()
    void confirmArchive(5)
    const d = await dialog()
    expect(d.message).toContain('2 unfinished assignee ToDo(s) will be cancelled')
    expect(d.message).not.toContain('upcoming dates')
    expect(d.message).toContain('will not be reopened')
  })

  it('取り消される ToDo が 0 件なら、その旨を見せる', async () => {
    getStatusImpact.mockResolvedValue({ action: 'ARCHIVE', todoCancelCount: 0, todoReopenCount: 0 })
    const { confirmArchive } = await mountApi()
    const result = confirmArchive(5)
    const d = await dialog()
    expect(d.message).toContain('No ToDos will be cancelled')
    d.reject?.()
    await expect(result).resolves.toBe(false)
  })

  it('影響件数の取得に失敗したらエラーを見せ、確認なしで進めず false を返す', async () => {
    const error = new Error('boom')
    getStatusImpact.mockRejectedValue(error)
    const { confirmArchive } = await mountApi()
    await expect(confirmArchive(5)).resolves.toBe(false)
    expect(handleApiError).toHaveBeenCalledWith(error, expect.any(String))
    expect(lastConfirm).toBeNull()
  })
})

describe('confirmUnarchive（アーカイブ解除の確認）', () => {
  it('UNARCHIVE の影響件数に加え、予算の計上し直しと通知が出ないことを明示する', async () => {
    getStatusImpact.mockResolvedValue({ action: 'UNARCHIVE', todoCancelCount: 0, todoReopenCount: 3 })
    const { confirmUnarchive } = await mountApi()
    const result = confirmUnarchive(5)
    const d = await dialog()
    expect(getStatusImpact).toHaveBeenCalledWith(5, 'UNARCHIVE')
    expect(d.message).toContain('3 assignee ToDo(s)')
    expect(d.message).toContain('budget will be recorded again')
    // ALIC-3: 画面の状態ラベル（shift.status.published = Published）と同じ用語で案内する
    expect(d.message).toContain('"Published" state')
    expect(d.message).not.toContain('published state')
    expect(d.message).toContain('will not be notified')
    d.accept()
    await expect(result).resolves.toBe(true)
  })

  it('再開される ToDo が 0 件ならその旨を見せ、キャンセルで false', async () => {
    getStatusImpact.mockResolvedValue({ action: 'UNARCHIVE', todoCancelCount: 0, todoReopenCount: 0 })
    const { confirmUnarchive } = await mountApi()
    const result = confirmUnarchive(5)
    const d = await dialog()
    expect(d.message).toContain('No ToDos will be reopened')
    d.reject?.()
    await expect(result).resolves.toBe(false)
  })

  it('影響件数の取得に失敗（409 SHIFT_012 等）したらエラーを見せ false を返す', async () => {
    const error = { statusCode: 409, data: { error: { code: 'SHIFT_012' } } }
    getStatusImpact.mockRejectedValue(error)
    const { confirmUnarchive } = await mountApi()
    await expect(confirmUnarchive(5)).resolves.toBe(false)
    expect(handleApiError).toHaveBeenCalledWith(error, expect.any(String))
    expect(lastConfirm).toBeNull()
  })
})
