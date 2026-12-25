import { computed, hasInjectionContext, inject, provide, ref } from 'vue'
import type { InjectionKey } from 'vue'

type RunStripeOperation = <T>(action: () => Promise<T>) => Promise<T>

const operationNoticeKey: InjectionKey<RunStripeOperation> = Symbol('stripe-operation-notice')
const SLOW_OPERATION_MS = 15_000

/** アプリ共通の案内。処理の取消・再送・Stripeの画面遷移には介入しない。 */
export function provideStripeOperationNotice() {
  const active = ref(0)
  const delayed = ref(0)

  async function run<T>(action: () => Promise<T>): Promise<T> {
    active.value++
    let slow = false
    const timer = setTimeout(() => {
      slow = true
      delayed.value++
    }, SLOW_OPERATION_MS)
    try {
      return await action()
    } finally {
      clearTimeout(timer)
      if (slow) delayed.value--
      active.value--
    }
  }

  provide(operationNoticeKey, run)
  return { pending: computed(() => active.value > 0), delayed: computed(() => delayed.value > 0) }
}

/** 利用者の操作で Stripe に送る処理だけを案内の対象にする。 */
export function useStripeOperationNotice() {
  const runImmediately: RunStripeOperation = action => action()
  return { run: hasInjectionContext() ? inject(operationNoticeKey, runImmediately) : runImmediately }
}
