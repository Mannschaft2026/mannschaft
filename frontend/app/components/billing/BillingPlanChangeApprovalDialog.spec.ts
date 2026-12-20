import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import BillingPlanChangeApprovalDialog from './BillingPlanChangeApprovalDialog.vue'

const { post, executePlanChange } = vi.hoisted(() => ({ post: vi.fn(), executePlanChange: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => post }))
vi.mock('~/composables/useBillingApi', () => ({ useBillingApi: () => ({ executePlanChange }) }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key, locale: ref('ja-JP') }) }))
vi.mock('~/components/payment/PurchaseReauthDialog.vue', () => ({ default: defineComponent({
  props: { authenticateEmail: { type: Function, required: true } },
  emits: ['authenticated', 'cancel'],
  setup(props, { emit }) {
    return () => h('div', [
      h('button', {
        'data-test': 'verify',
        onClick: async () => { if (await props.authenticateEmail('123456')) emit('authenticated') },
      }),
      h('button', { 'data-test': 'cancel', onClick: () => emit('cancel') }),
    ])
  },
}) }))

const quote = {
  contractId: 'contract',
  previewId: 'old-preview',
  version: 7,
  fromPlan: 'starter',
  toPlan: 'plus',
  amount: 1200,
  currency: 'jpy',
  expiresAt: '2026-12-15T03:05:00Z',
}
const newQuote = { ...quote, previewId: 'new-preview', amount: 1800 }
let finishVerification: (() => void) | undefined

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-12-15T03:00:00Z'))
  finishVerification = undefined
  post.mockImplementation((url: string, options: { body: { previewId: string } }) => {
    if (url.endsWith('/prepare')) {
      const requested = options.body.previewId === quote.previewId ? quote : newQuote
      return Promise.resolve({ data: {
        ...requested, transactionId: `approval-${requested.previewId}`, currency: 'JPY',
        paymentMethodBrand: 'visa', paymentMethodLast4: '4242',
        nextAmount: 2400, nextAt: '2027-01-01T00:00:00Z',
      } })
    }
    return new Promise<void>(resolve => { finishVerification = resolve })
  })
  executePlanChange.mockResolvedValue({ data: { changeId: 'change' } })
})

afterEach(() => {
  vi.useRealTimers()
  vi.resetAllMocks()
})

async function openDialog() {
  const dialog = mount(BillingPlanChangeApprovalDialog, {
    props: { open: true, quote, planLabel: 'Plus', passkeyAvailable: false, emailAvailable: true },
  })
  await flushPromises()
  return dialog
}

describe('プラン変更の本人確認中に見積りが変わる場合', () => {
  it('中止すると認証中の承認を破棄し、見積りの再取得だけ要求する', async () => {
    const dialog = await openDialog()
    await dialog.get('[data-test="verify"]').trigger('click')
    await dialog.get('[data-test="cancel"]').trigger('click')
    finishVerification?.()
    await flushPromises()

    expect(dialog.emitted('cancel')).toHaveLength(1)
    expect(dialog.emitted('refreshQuote')).toHaveLength(1)
    expect(executePlanChange).not.toHaveBeenCalled()
    dialog.unmount()
  })

  it('金額変更で旧承認を破棄し、確認し直した見積りの承認IDだけ送る', async () => {
    const dialog = await openDialog()
    await dialog.get('[data-test="verify"]').trigger('click')
    await dialog.setProps({ quote: newQuote })
    finishVerification?.()
    await flushPromises()
    expect(executePlanChange).not.toHaveBeenCalled()

    await dialog.get('[data-test="verify"]').trigger('click')
    finishVerification?.()
    await flushPromises()
    expect(executePlanChange).toHaveBeenCalledExactlyOnceWith('contract', {
      previewId: 'new-preview', version: 7, transactionId: 'approval-new-preview',
    })
    expect(JSON.stringify([...post.mock.calls, ...executePlanChange.mock.calls])).not.toMatch(/clientSecret|client_secret|_secret_/)
    dialog.unmount()
  })
})
