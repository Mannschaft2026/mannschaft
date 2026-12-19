import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import MemberRefundDialog from './MemberRefundDialog.vue'

const prepare = vi.fn()
const execute = vi.fn()
const prepared = ref<unknown>(null)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useMemberRefundApproval', () => () => ({
  prepared, passkeyAvailable: ref(false), prepare, execute,
  authenticatePasskey: vi.fn(), sendEmailCode: vi.fn(), authenticateEmail: vi.fn(),
  clear: () => { prepared.value = null },
}))
const stubs = {
  Dialog: { props: ['visible'], emits: ['update:visible'], template: '<section v-if="visible"><slot /></section>' },
  Button: { props: ['label'], emits: ['click'], template: '<button @click="$emit(\'click\')">{{ label }}</button>' },
  LoadingBounce: true,
  PurchaseReauthDialog: { name: 'PurchaseReauthDialog', props: ['open'], emits: ['authenticated', 'cancel'], template: '<div v-if="open" />' },
}

beforeEach(() => { prepare.mockReset(); execute.mockReset(); prepared.value = null })

describe('MemberRefundDialog', () => {
  it('サーバー確定額を準備し、本人確認後にだけ返金を受け付ける', async () => {
    prepare.mockImplementation(async () => {
      prepared.value = { transactionId: 'a', paymentId: 3, itemName: 'fee', recipientName: 'payer', scopeName: 'team', amountMinor: 1025, currency: 'JPY', feeBearer: 'PLATFORM' }
    })
    execute.mockResolvedValue({ data: { attemptId: 'r', status: 'SUBMITTED' } })
    const wrapper = await mountSuspended(MemberRefundDialog, {
      props: { visible: true, scopeType: 'team', scopeId: '1', itemId: 2, paymentId: 3 }, global: { stubs },
    })
    await flushPromises()
    expect(prepare).toHaveBeenCalledOnce()
    expect(execute).not.toHaveBeenCalled()
    wrapper.findComponent({ name: 'PurchaseReauthDialog' }).vm.$emit('authenticated')
    await flushPromises()
    expect(execute).toHaveBeenCalledOnce()
    expect(wrapper.emitted('submitted')).toHaveLength(1)
  })
  it('既存返金の確認では復旧用の承認を準備する', async () => {
    prepare.mockImplementation(async () => {
      prepared.value = { transactionId: 'b', paymentId: 3, itemName: 'fee', recipientName: 'payer', scopeName: 'team', amountMinor: 1025, currency: 'JPY', feeBearer: 'PLATFORM' }
    })
    await mountSuspended(MemberRefundDialog, {
      props: { visible: true, scopeType: 'team', scopeId: '1', itemId: 2, paymentId: 3, recovery: true }, global: { stubs },
    })
    await flushPromises()
    expect(prepare).toHaveBeenCalledWith('team', '1', 2, 3, true)
    expect(execute).not.toHaveBeenCalled()
  })

})
