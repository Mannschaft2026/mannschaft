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

  /** SHIFT_042 の 409 を日時入りの文言にする。SHIFT_042 でなければ null。 */
  function conflictMessage(error: unknown): string | null {
    const conflicts = readConflicts(error)
    if (conflicts === null) return null
    if (conflicts.length === 0) return t('shift.board.overlapConflictNoDetail')
    const slots = conflicts
      .map((c) => t('shift.board.overlapConflictSlot', {
        date: formatDate(c.slotDate),
        time: formatTimeRange(c.startTime.slice(0, 5), c.endTime.slice(0, 5)),
      }))
      .join(' / ')
    return t('shift.board.overlapConflictMessage', { slots })
  }

  return { slotLabel, dropOverlapMessage, conflictMessage }
}
