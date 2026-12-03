import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h } from 'vue'
import { useShiftOverlapMessage } from '~/composables/useShiftOverlapMessage'

/** useShiftOverlapMessage — CMP-261125-2115 AC-29/AC-30: SHIFT_042 の details.conflicts を日時付きの文言にする。 */
async function setup() {
  let api!: ReturnType<typeof useShiftOverlapMessage>
  await mountSuspended(defineComponent({
    setup() {
      api = useShiftOverlapMessage()
      return () => h('div')
    },
  }))
  return api
}

function overlapError(conflicts: unknown[], code = 'SHIFT_042') {
  return { statusCode: 409, data: { error: { code, message: 'x', fieldErrors: [], details: { conflicts } } } }
}

describe('useShiftOverlapMessage.conflictMessage', () => {
  it('SHIFT_042 は conflicts の枠の日付と時刻（秒付きでも HH:mm）を含む文言にする', async () => {
    const { conflictMessage } = await setup()
    const message = conflictMessage(overlapError([
      { userId: 9, slotId: 11, slotDate: '2027-03-09', startTime: '12:00:00', endTime: '15:00', endsNextDay: false },
      { userId: 9, slotId: 12, slotDate: '2027-03-10', startTime: '18:30', endTime: '21:00', endsNextDay: false },
    ]))
    expect(message).not.toBeNull()
    expect(message).toMatch(/2027/)
    expect(message).toContain('12:00')
    expect(message).toContain('15:00')
    expect(message).toContain('18:30')
    expect(message).not.toContain('12:00:00')
  })

  it('details が無い SHIFT_042 でも、詳細なしの文言を返す', async () => {
    const { conflictMessage } = await setup()
    const message = conflictMessage({ data: { error: { code: 'SHIFT_042' } } })
    expect(message).toBeTruthy()
    expect(message).not.toContain('{slots}')
  })

  it('SHIFT_042 以外・エラー形でないものは null', async () => {
    const { conflictMessage } = await setup()
    expect(conflictMessage(overlapError([], 'SHIFT_018'))).toBeNull()
    expect(conflictMessage(new Error('boom'))).toBeNull()
    expect(conflictMessage(null)).toBeNull()
  })
})
