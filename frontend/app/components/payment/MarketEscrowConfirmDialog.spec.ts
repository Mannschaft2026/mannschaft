import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import MarketEscrowConfirmDialog from './MarketEscrowConfirmDialog.vue'

const getRecruitmentPaymentIntent = vi.fn()
const mountPaymentElement = vi.fn()
const confirmPayment = vi.fn()

mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useMarketPaymentApi', () => () => ({ getRecruitmentPaymentIntent }))
mockNuxtImport('useStripeSetup', () => () => ({ mountPaymentElement, confirmPayment }))
mockNuxtImport('useEscrowPaymentApproval', () => () => ({
  prepared: ref(null), passkeyAvailable: ref(false), prepare: vi.fn(),
  authenticatePasskey: vi.fn(), sendEmailCode: vi.fn(), authenticateEmail: vi.fn(), paymentIntent: vi.fn(),
}))

const stubs = {
  Dialog: {
    props: ['visible'],
    emits: ['update:visible'],
    template: '<section v-if="visible" role="dialog"><slot /><slot name="footer" /></section>',
  },
  Button: {
    props: ['label', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>',
  },
  LoadingBounce: true,
}

function paymentView(status: string, clientSecret: string | null) {
  return {
    data: {
      clientSecret,
      escrowTransactionId: '00000000-0000-0000-0000-000000000001',
      status,
      faceAmount: 1000,
      chargeAmount: 1025,
      applicationFeeAmount: 50,
      currency: 'JPY',
      confirmationRequired: status === 'PENDING_CONFIRMATION',
    },
  }
}

beforeEach(() => {
  getRecruitmentPaymentIntent.mockReset()
  mountPaymentElement.mockReset()
  confirmPayment.mockReset()
  mountPaymentElement.mockResolvedValue({
    stripe: {},
    elements: {},
    unmount: vi.fn(),
  })
})

describe('MarketEscrowConfirmDialog', () => {
  it('未承認の確認待ちでは PaymentElement を表示せず本人確認を促す', async () => {
    getRecruitmentPaymentIntent.mockResolvedValue(paymentView('PENDING_CONFIRMATION', null))
    const wrapper = await mountSuspended(MarketEscrowConfirmDialog, {
      props: { visible: true, listingId: 101, participantId: 202 },
      global: { stubs },
    })
    await flushPromises()
    expect(mountPaymentElement).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('market.payment.confirm.submit')
  })

  it('clientSecret のない AUTHORIZED は確認済みとして再 confirm しない', async () => {
    getRecruitmentPaymentIntent.mockResolvedValue(paymentView('AUTHORIZED', null))

    const wrapper = await mountSuspended(MarketEscrowConfirmDialog, {
      props: { visible: true, listingId: 101, participantId: 202 },
      global: { stubs },
    })
    await flushPromises()

    expect(mountPaymentElement).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('market.payment.confirm.alreadyAuthorized')
  })
})
