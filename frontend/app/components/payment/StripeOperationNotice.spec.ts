import { afterEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { mount } from '@vue/test-utils'
import StripeOperationNotice from './StripeOperationNotice.vue'
import { provideStripeOperationNotice, useStripeOperationNotice } from '~/composables/useStripeOperationNotice'

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))

describe('Stripe操作の共通案内', () => {
  afterEach(() => vi.useRealTimers())

  it('既存の確定ボタンに添える案内だけを表示し、別の承諾操作は加えない', () => {
    const wrapper = mount(StripeOperationNotice, { props: { phase: 'before' } })
    expect(wrapper.text()).toBe('payment.stripeOperation.before')
    expect(wrapper.find('button').exists()).toBe(false)
  })

  it('処理が複数重なっても最後の処理まで表示し、結果待ちが長いと照合を案内する', async () => {
    vi.useFakeTimers()
    const runActions: Array<() => Promise<string>> = []
    let firstResolve!: (value: string) => void
    let secondReject!: (reason: Error) => void
    let notice!: ReturnType<typeof provideStripeOperationNotice>
    const Action = defineComponent({
      setup() {
        const { run } = useStripeOperationNotice()
        runActions.push(
          () => run(() => new Promise<string>((resolve) => { firstResolve = resolve })),
          () => run(() => new Promise<string>((_resolve, reject) => { secondReject = reject })),
        )
        return () => h('button')
      },
    })
    const wrapper = mount(defineComponent({
      setup() {
        notice = provideStripeOperationNotice()
        return () => h(Action)
      },
    }))

    expect(notice.pending.value).toBe(false)
    const first = runActions[0]!()
    const second = runActions[1]!()
    const expectedError = expect(second).rejects.toThrow('接続エラー')
    expect(notice.pending.value).toBe(true)
    await vi.advanceTimersByTimeAsync(15_000)
    expect(notice.delayed.value).toBe(true)
    firstResolve('成立')
    await expect(first).resolves.toBe('成立')
    expect(notice.pending.value).toBe(true)
    secondReject(new Error('接続エラー'))
    await expectedError
    expect(notice.pending.value).toBe(false)
    expect(notice.delayed.value).toBe(false)
    expect(vi.getTimerCount()).toBe(0)
    wrapper.unmount()
  })
})
