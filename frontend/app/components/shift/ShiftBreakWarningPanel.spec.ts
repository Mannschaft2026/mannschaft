import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ShiftBreakWarningPanel from './ShiftBreakWarningPanel.vue'
import type { ShiftBreakWarning } from '~/types/shift'

/**
 * CMP-260909-2155: シフトボードの休憩不足の警告。
 *   - 該当メンバー・勤務日ごとに、実労働・休憩・必要な休憩を一覧で出す（警告のみで保存・公開は止めない旨も示す）
 *   - 不足が無ければ何も出さない
 *   - 取得の失敗は「不足が無い」と区別し、再試行を出す
 */
const stubs = {
  Message: { props: ['severity'], template: '<div :data-severity="severity"><slot /></div>' },
  Button: { props: ['label'], emits: ['click'], template: '<button v-bind="$attrs" @click="$emit(\'click\')">{{ label }}</button>' },
}

function warning(overrides: Partial<ShiftBreakWarning> = {}): ShiftBreakWarning {
  return {
    code: 'BREAK_TIME_SHORTAGE', userId: 7, workDate: '2026-03-02',
    workMinutes: 495, breakMinutes: 45, requiredBreakMinutes: 60, slotIds: [1, 2],
    ...overrides,
  }
}

async function mountPanel(props: { warnings: ShiftBreakWarning[], error?: unknown }) {
  const w = await mountSuspended(ShiftBreakWarningPanel, {
    props: { memberMap: { 7: { displayName: '山田 花子' } }, ...props },
    global: { stubs },
  })
  await flushPromises()
  return w
}

describe('ShiftBreakWarningPanel', () => {
  it('不足のメンバー・日ごとに、名前と実労働・休憩・必要な休憩を出す', async () => {
    const w = await mountPanel({ warnings: [warning(), warning({ userId: 99, workMinutes: 420, breakMinutes: 0, requiredBreakMinutes: 45 })] })

    const items = w.findAll('[data-testid="shift-break-warning-item"]')
    expect(items).toHaveLength(2)
    expect(items[0]!.text()).toContain('山田 花子')
    // テスト環境の表示言語は en（文言は 6 言語のロケールにある）
    expect(items[0]!.text()).toContain('worked 8 h 15 min')
    expect(items[0]!.text()).toContain('break 45 min')
    expect(items[0]!.text()).toContain('at least 1 h required')
    // 名簿に無いメンバーは ID で示す（黙って落とさない）
    expect(items[1]!.text()).toContain('99')
    expect(items[1]!.text()).toContain('worked 7 h, break 0 min')
    expect(w.get('[data-testid="shift-break-warning-panel"]').text()).toContain('you can still save and publish')
  })

  it('不足が無ければ何も出さない', async () => {
    const w = await mountPanel({ warnings: [] })
    expect(w.find('[data-testid="shift-break-warning-panel"]').exists()).toBe(false)
    expect(w.find('[data-testid="shift-break-warning-error"]').exists()).toBe(false)
  })

  it('取得に失敗したときは再試行を出し、押すと retry を送る', async () => {
    const w = await mountPanel({ warnings: [], error: new Error('通信断') })
    expect(w.find('[data-testid="shift-break-warning-error"]').exists()).toBe(true)
    await w.get('[data-testid="shift-break-warning-retry"]').trigger('click')
    expect(w.emitted('retry')).toHaveLength(1)
  })
})
