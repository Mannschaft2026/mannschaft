import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ShiftBoardMatrix from './ShiftBoardMatrix.vue'
import ShiftBoardCell from './ShiftBoardCell.vue'
import type { AssignmentRun, ShiftBreakWarning, ShiftSlotResponse } from '~/types/shift'

/**
 * CMP-260909-2155: 休憩不足の警告を、該当する勤務日の枠に入っているメンバーのチップへ出す。
 * 自動割当の提案の警告と同じメンバーに重なっても、どちらも落とさず 1 つの文にまとめる。
 */
function slot(id: number, start: string, end: string, users: number[]): ShiftSlotResponse {
  return {
    id, scheduleId: 1, version: 0,
    time: { slotDate: '2026-03-02', startTime: start, endTime: end, endsNextDay: false },
    position: { positionId: null, positionName: null, requiredCount: 3 },
    assignedUserIds: users, assignmentMasked: false, note: null,
  }
}

const shortage: ShiftBreakWarning = {
  code: 'BREAK_TIME_SHORTAGE', userId: 7, workDate: '2026-03-02',
  workMinutes: 480, breakMinutes: 30, requiredBreakMinutes: 45, slotIds: [1, 2],
}

async function mountMatrix(pendingRun: AssignmentRun | null = null) {
  const slots = [slot(1, '09:00', '13:00', [7, 8]), slot(2, '13:30', '17:30', [7]), slot(3, '18:00', '20:00', [8])]
  const w = await mountSuspended(ShiftBoardMatrix, {
    props: {
      slots, positions: [], localAssignments: {}, memberMap: {}, pendingRun, breakWarnings: [shortage],
    },
    global: { stubs: { ShiftAutoAssignResultBanner: true, ShiftBoardCell: true } },
  })
  await flushPromises()
  return w
}

function warningsOf(w: Awaited<ReturnType<typeof mountMatrix>>, slotId: number) {
  const cell = w.findAllComponents(ShiftBoardCell).find((c) => c.props('slotId') === slotId)
  return cell!.props('warnings') as Array<{ userId: number; message: string }>
}

describe('ShiftBoardMatrix: 休憩不足の警告', () => {
  it('該当する勤務日の枠に入っているメンバーだけに警告を渡す（別メンバー・該当外の枠には渡さない）', async () => {
    const w = await mountMatrix()

    expect(warningsOf(w, 1).map((x) => x.userId)).toEqual([7])
    expect(warningsOf(w, 1)[0]!.message).toContain('worked 8 h, break 30 min')
    expect(warningsOf(w, 2).map((x) => x.userId)).toEqual([7])
    expect(warningsOf(w, 3)).toEqual([])
  })

  it('自動割当の提案の警告と同じメンバーに重なっても、どちらも 1 つの文に残す', async () => {
    const run = {
      id: 1, status: 'SUCCEEDED', assignments: [],
      warnings: [{ slotId: 1, userId: 7, message: '提案の警告' }],
    } as unknown as AssignmentRun
    const w = await mountMatrix(run)

    const warnings = warningsOf(w, 1)
    expect(warnings).toHaveLength(1)
    expect(warnings[0]!.message).toContain('提案の警告')
    expect(warnings[0]!.message).toContain('worked 8 h, break 30 min')
  })
})
