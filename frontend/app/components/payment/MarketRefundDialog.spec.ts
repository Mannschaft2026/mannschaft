import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import MarketRefundDialog from './MarketRefundDialog.vue'

const prepare = vi.fn()
const execute = vi.fn()
const prepared = ref<unknown>(null)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useEscrowRefundApproval', () => () => ({
  prepared, passkeyAvailable: ref(false), prepare, execute,
  authenticatePasskey: vi.fn(), sendEmailCode: vi.fn(), authenticateEmail: vi.fn(),
  clear: () => { prepared.value = null },
}))
const stubs = {
  Dialog: { props: ['visible'], emits: ['update:visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' },
  Button: { props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
  RadioButton: true, InputNumber: true, Textarea: true,
  PurchaseReauthDialog: { name: 'PurchaseReauthDialog', props: ['open'], emits: ['authenticated', 'cancel'], template: '<div v-if="open" />' },
}

beforeEach(() => {
  prepare.mockReset()
  execute.mockReset()
  prepared.value = null
})

describe('MarketRefundDialog', () => {
  it('返金ボタンはまず確定内容を準備し本人確認後だけ実行する', async () => {
    prepare.mockImplementation(async () => {
      prepared.value = { transactionId: 'a', escrowId: 'e', operation: 'REFUND', currency: 'JPY', feeBearer: 'PAYER',
        settlementAmount: 975, stripeRefundAmount: 975, residualBefore: 975, payerName: 'payer', payeeName: 'payee',
        sourceKind: 'RECRUITMENT', sourceId: 1, sourceParticipantId: 2 }
    })
    execute.mockResolvedValue({ data: { escrowId: 'e', status: 'REFUNDED', refundedAmount: 975, residualAmount: 0 } })
    const wrapper = await mountSuspended(MarketRefundDialog, {
      props: { visible: true, escrowId: 'e', currency: 'JPY' }, global: { stubs },
    })
    const submit = wrapper.findAll('button').find(button => button.text() === 'market.payment.refund.submit')
    expect(submit).toBeDefined()
    await submit!.trigger('click')
    await flushPromises()
    expect(prepare).toHaveBeenCalledOnce()
    expect(execute).not.toHaveBeenCalled()
    wrapper.findComponent({ name: 'PurchaseReauthDialog' }).vm.$emit('authenticated')
    await flushPromises()
    expect(execute).toHaveBeenCalledOnce()
  })
})
