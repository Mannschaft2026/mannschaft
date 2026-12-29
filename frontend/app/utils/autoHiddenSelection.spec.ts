import { describe, expect, it } from 'vitest'
import { createAutoHiddenSelection } from './autoHiddenSelection'

/** 陣 A4-7 T3b＋T11（CMP-261217-2355）: 自動で外れた ID だけを戻し、利用者が外した ID は戻さない。 */
describe('createAutoHiddenSelection', () => {
  const set = (...ids: number[]) => new Set(ids)
  const only = (...ids: number[]) => (id: number) => ids.includes(id)

  it.each([
    {
      label: '選べなくなって外れた ID を記録し、選べるようになったら戻す',
      steps: [[set(2, 5, 6), set(2), only(2), set(2), []], [set(2, 4), set(2, 4), only(2, 4, 5, 6), set(2, 4, 5, 6), [5, 6]]],
    },
    {
      label: '選べないままの間は何度調整しても記録を保つ',
      steps: [[set(2, 6), set(2), only(2), set(2), []], [set(2, 4), set(2, 4), only(2, 4), set(2, 4), []], [set(4), set(4), only(4, 6), set(4, 6), [6]]],
    },
    {
      label: '選べるまま外された（利用者の操作）ID は記録しない',
      steps: [[set(2, 5), set(2), only(2, 5), set(2), []]],
    },
  ] as const)('$label', ({ steps }) => {
    const retention = createAutoHiddenSelection()
    for (const [before, after, choosable, expected, restored] of steps) {
      const result = retention.reconcile(before, after, choosable)
      expect([...result.ids].sort()).toEqual([...expected].sort())
      expect(result.restored.sort()).toEqual([...restored])
    }
  })

  it('利用者が付け外しした ID と、clear の後は戻さない', () => {
    const retention = createAutoHiddenSelection()
    retention.reconcile(set(5, 6), set(), only())
    retention.userChanged(5)
    expect(retention.reconcile(set(), set(), only(5, 6)).restored).toEqual([6])
    retention.reconcile(set(7), set(), only())
    retention.clear()
    expect(retention.reconcile(set(), set(), only(7)).restored).toEqual([])
  })

  it('退避した記録を戻すと、退避の前と後に自動で外れた分の両方が戻せる', () => {
    const retention = createAutoHiddenSelection()
    retention.reconcile(set(8), set(), only())
    const saved = retention.hidden
    // 退避の後の自動調整で 8 が選び直され、記録から消えた。
    retention.reconcile(set(), set(8), only(8))
    retention.reconcile(set(6), set(), only())
    retention.restore(saved)
    expect(retention.reconcile(set(), set(), only(6, 8)).restored.sort()).toEqual([6, 8])
  })
})
