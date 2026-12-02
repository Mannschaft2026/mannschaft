import type { ShiftOverlapConflict, ShiftSlotResponse } from '~/types/shift'

/** 時間が重なる割当の拒否（BE: 409 SHIFT_042 / FE の事前判定）を、重なる枠の日時入りの文言にする。CMP-261125-2115 */
export const SHIFT_OVERLAP_ERROR_CODE = 'SHIFT_042'

function readConflicts(error: unknown): ShiftOverlapConflict[] | null {
  const body = (error as { data?: { error?: { code?: string; details?: { conflicts?: unknown } } } } | null)
    ?.data?.error
  if (body?.code !== SHIFT_OVERLAP_ERROR_CODE) return null
  const conflicts = body.details?.conflicts
  return Array.isArray(conflicts) ? (conflicts as ShiftOverlapConflict[]) : []
}

export interface OverlapMember {
  userId: number
  displayName: string
}

export interface ConflictMessageOptions {
  /** conflicts[].userId を名前に引くためのメンバー一覧（ボード・枠編集が持つもの）。無ければ名前なしの文言。 */
  members?: readonly OverlapMember[]
  /** 'swap': 交代の承認・受諾（次の一手が「却下」寄りになる）。既定は割当・枠の編集。 */
  context?: 'assign' | 'swap'
}

export function useShiftOverlapMessage() {
  const { t } = useI18n()
  const { formatDate, formatTimeRange } = useDatetime()

  function slotLabel(slot: ShiftSlotResponse): string {
    return t('shift.board.overlapSlotLabel', {
      date: formatDate(slot.time.slotDate),
      time: formatTimeRange(slot.time.startTime, slot.time.endTime),
      position: slot.position.positionName ?? t('shift.slot.noPosition'),
    })
  }

  /** ドラッグ先が重なるときの理由（BE を呼ぶ前に出す）。 */
  function dropOverlapMessage(conflicting: ShiftSlotResponse): string {
    return t('shift.board.overlapReason', { slot: slotLabel(conflicting) })
  }

  /**
   * SHIFT_042 の 409 を、重なる相手（名前が引ければ名前）・重なる枠の日時・次の一手つきの文言にする。
   * SHIFT_042 でなければ null。名前を引けない（members が無い・該当者がいない）ときは「同じメンバー」の文言に戻す。
   * 交代の承認・受諾（context 'swap'）は「却下するか、重なる枠の割当を先に外す」を案内する。
   */
  function conflictMessage(error: unknown, options: ConflictMessageOptions = {}): string | null {
    const conflicts = readConflicts(error)
    if (conflicts === null) return null
    const swap = options.context === 'swap'
    if (conflicts.length === 0) {
      return t(swap ? 'shift.board.overlapConflictSwapNoDetail' : 'shift.board.overlapConflictNoDetail')
    }
    const slots = conflicts
      .map((c) => t('shift.board.overlapConflictSlot', {
        date: formatDate(c.slotDate),
        time: formatTimeRange(c.startTime.slice(0, 5), c.endTime.slice(0, 5)),
      }))
      .join(' / ')
    const names = [...new Set(conflicts
      .map((c) => options.members?.find((m) => m.userId === c.userId)?.displayName)
      .filter((n): n is string => !!n))]
    if (names.length === 0) {
      return t(swap ? 'shift.board.overlapConflictSwapMessage' : 'shift.board.overlapConflictMessage', { slots })
    }
    return t(swap ? 'shift.board.overlapConflictSwapMessageNamed' : 'shift.board.overlapConflictMessageNamed', {
      names: names.map((name) => t('shift.board.overlapConflictName', { name })).join(t('shift.board.overlapConflictNameSeparator')),
      slots,
    })
  }

  return { slotLabel, dropOverlapMessage, conflictMessage }
}
