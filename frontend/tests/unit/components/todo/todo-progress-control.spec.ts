// @vitest-environment happy-dom
// CMP-261230-1248: 進捗の計算方法の切り替えは「内容を直す」操作なので、直せない人には切替ボタンを出さない（押すと BE が 403）。
import { mount } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'
import TodoProgressControl from '~/components/todo/TodoProgressControl.vue'

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))

function mountControl(props: Record<string, unknown>) {
  return mount(TodoProgressControl, { props: { progressRate: '10.00', progressManual: true, ...props } })
}

describe('TodoProgressControl の計算方法の切替', () => {
  it('内容を直せない人には切替を出さず、進捗の入力は残す', () => {
    const wrapper = mountControl({ canSwitchMode: false })
    expect(wrapper.find('[data-testid="todo-progress-mode-switch"]').exists()).toBe(false)
    expect(wrapper.find('input[type="range"]').attributes('disabled')).toBeUndefined()
  })

  it('指定しない画面（個人の TODO）では従来どおり出す', () => {
    expect(mountControl({}).find('[data-testid="todo-progress-mode-switch"]').exists()).toBe(true)
  })
})
