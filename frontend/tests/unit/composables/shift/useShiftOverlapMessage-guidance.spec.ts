import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h } from 'vue'
import { useShiftOverlapMessage } from '~/composables/useShiftOverlapMessage'

/** ALZ-2: 重なりの理由に、誰が重なっているか・次の一手（別のメンバー／枠の時間変更／却下／先に割当を外す）を含める。 */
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

function overlapError(conflicts: unknown[]) {
  return { statusCode: 409, data: { error: { code: 'SHIFT_042', message: 'x', fieldErrors: [], details: { conflicts } } } }
}

const conflict = { userId: 9, slotId: 11, slotDate: '2027-03-09', startTime: '12:00:00', endTime: '15:00', endsNextDay: false }
const hanako = { userId: 9, displayName: 'Hanako' }

describe('useShiftOverlapMessage.conflictMessage — 名前と次の一手（ALZ-2）', () => {
  it('メンバー一覧から名前を引けるとき、名前と「別のメンバーを選ぶか、枠の時間を変える」案内を含む', async () => {
    const { conflictMessage } = await setup()
    const message = conflictMessage(overlapError([conflict]), { members: [hanako] })
    expect(message).toContain('Hanako')
    expect(message).toContain('12:00')
    expect(message).toMatch(/different member/i)
    expect(message).toMatch(/change the slot time/i)
  })

  it('名前を引けない（members 無し・該当者無し）ときは名前なしの文言＋次の一手', async () => {
    const { conflictMessage } = await setup()
    for (const options of [undefined, { members: [{ userId: 1, displayName: 'Other' }] }]) {
      const message = conflictMessage(overlapError([conflict]), options)
      expect(message).not.toContain('Other')
      expect(message).toContain('12:00')
      expect(message).toMatch(/different member/i)
    }
  })

  it('詳細なしの SHIFT_042 にも次の一手が付く', async () => {
    const { conflictMessage } = await setup()
    expect(conflictMessage({ data: { error: { code: 'SHIFT_042' } } })).toMatch(/different member/i)
  })

  it('交代の承認・受諾（swap）は「却下するか、重なる枠の割当を先に外す」を案内する', async () => {
    const { conflictMessage } = await setup()
    const named = conflictMessage(overlapError([conflict]), { context: 'swap', members: [hanako] })
    expect(named).toContain('Hanako')
    expect(named).toMatch(/reject/i)
    expect(named).toMatch(/remove the assignment/i)
    expect(conflictMessage(overlapError([conflict]), { context: 'swap' })).toMatch(/reject/i)
    expect(conflictMessage({ data: { error: { code: 'SHIFT_042' } } }, { context: 'swap' })).toMatch(/reject/i)
  })

  it('複数人が重なるときは全員の名前を含み、同じ人は 1 回だけ', async () => {
    const { conflictMessage } = await setup()
    const message = conflictMessage(
      overlapError([conflict, { ...conflict, slotId: 12 }, { ...conflict, userId: 10, slotId: 13 }]),
      { members: [hanako, { userId: 10, displayName: 'Taro' }] },
    )!
    expect(message).toContain('Hanako')
    expect(message).toContain('Taro')
    expect(message.match(/Hanako/g)).toHaveLength(1)
  })
})
