import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import BillingPayerHandoverAcceptance from './BillingPayerHandoverAcceptance.vue'

const { api, handleApiError } = vi.hoisted(() => ({ api: vi.fn(), handleApiError: vi.fn() }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))

const requestId = '00000000-0000-7000-8000-000000000001'
const id = '00000000-0000-7000-8000-000000000002'
const base = `/api/v1/teams/42/billing/payer-handover-requests/${requestId}`
const acceptance = `${base}/acceptance`
const approvals = `${acceptance}/approvals`
const cardSetup = `${base}/card-setup`
const saved = { registrationId: id, brand: 'visa', last4: '4242' }
const quote = {
  transactionId: id, scopeKind: 'TEAM', scopeId: 42, handoverRequestId: requestId, productName: 'PLUS',
  amountNow: 1100, initialTaxAmount: 100, monthlyAmount: 2200, currency: 'JPY',
  firstChargeAt: '2027-01-01T00:00:00Z', nextPeriodStart: '2027-02-01T00:00:00Z',
  paymentMethodRegistered: true, cardBrand: 'visa', cardLast4: '4242',
}

async function mountHandover() {
  const wrapper = await mountSuspended(BillingPayerHandoverAcceptance, {
    props: { scopeKind: 'TEAM', scopeId: 42, requestId },
    global: {
      stubs: {
        Dialog: { props: ['visible'], template: '<div v-if="visible" role="dialog"><slot /></div>' },
        BillingCardSetupForm: { template: '<button data-testid="test-card-confirm" @click="$emit(\'confirmed\')">Confirm</button>' },
      },
    },
  })
  await flushPromises()
  return wrapper
}

async function approveByEmail(wrapper: Awaited<ReturnType<typeof mountHandover>>) {
  await wrapper.get('[data-testid="email"]').trigger('click')
  await flushPromises()
  await wrapper.get('#purchase-reauth-code').setValue('123456')
  await wrapper.get('[role="dialog"] form').trigger('submit')
  await flushPromises()
}

beforeEach(() => {
  api.mockReset()
  handleApiError.mockReset()
  vi.stubGlobal('PublicKeyCredential', undefined)
})
afterEach(() => vi.unstubAllGlobals())

describe('BillingPayerHandoverAcceptance', () => {
  it('専用カードを登録する再認証は引継ぎ承認と別で、登録だけでは請求しない', async () => {
    api.mockResolvedValueOnce({ data: { paymentPhase: 'READY' } }).mockResolvedValueOnce({ data: null })
      .mockResolvedValueOnce({ data: { approvalId: id } }).mockResolvedValueOnce({}).mockResolvedValueOnce({})
      .mockResolvedValueOnce({ data: { registrationId: id, clientSecret: 'test-secret', status: 'requires_payment_method' } })
      .mockResolvedValueOnce({ data: saved })
      .mockResolvedValueOnce({ data: { paymentPhase: 'READY' } }).mockResolvedValueOnce({ data: saved })
    const wrapper = await mountHandover()

    await wrapper.get('[data-testid="billing-handover-register-card"]').trigger('click')
    await flushPromises()
    await approveByEmail(wrapper)
    await wrapper.get('[data-testid="test-card-confirm"]').trigger('click')
    await flushPromises()

    expect(api).toHaveBeenCalledWith(`${cardSetup}/setup-intent`, { method: 'POST', headers: { 'Payment-Approval-Id': id } })
    expect(api).toHaveBeenCalledWith(`${cardSetup}/${id}/confirm`, { method: 'POST' })
    expect(api.mock.calls.some(([url]) => url === acceptance)).toBe(false)
    expect(wrapper.text()).toContain('4242')
  })

  it('再試行ではカードと初回税込額を出して新しく再認証し、サーバー照会で確定を表示する', async () => {
    api.mockResolvedValueOnce({ data: { paymentPhase: 'REAPPROVAL_REQUIRED', graceExpiresAt: '2027-01-08T00:00:00Z' } })
      .mockResolvedValueOnce({ data: quote }).mockResolvedValueOnce({}).mockResolvedValueOnce({})
      .mockResolvedValueOnce({ data: { handoverRequestId: requestId, paymentPhase: 'COLLECTING' } })
      .mockResolvedValueOnce({ data: { paymentPhase: 'PAID' } })
    const wrapper = await mountHandover()

    await wrapper.get('[data-testid="billing-handover-approve"]').trigger('click')
    await flushPromises()
    const dialog = wrapper.get('[role="dialog"]')
    expect(dialog.text()).toContain('4242')
    expect(dialog.text()).toContain('1,100')
    await approveByEmail(wrapper)

    expect(api.mock.calls).toEqual([
      [approvals], [`${approvals}/prepare`, { method: 'POST', body: {} }],
      [`${approvals}/email/send`, { method: 'POST', body: { transactionId: id } }],
      [`${approvals}/email/verify`, { method: 'POST', body: { transactionId: id, code: '123456' } }],
      [acceptance, { method: 'POST', headers: { 'X-Payment-Approval': id } }],
      [approvals],
    ])
    expect(wrapper.find('[role="status"]').exists()).toBe(true)
  })

  it('登録済みカードと初回承認の表示カードが違うと確認を開かない', async () => {
    api.mockResolvedValueOnce({ data: { paymentPhase: 'READY' } }).mockResolvedValueOnce({ data: saved })
      .mockResolvedValueOnce({ data: { ...quote, cardLast4: '5555' } })
    const wrapper = await mountHandover()

    await wrapper.get('[data-testid="billing-handover-approve"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[role="dialog"]').exists()).toBe(false)
    expect(handleApiError).toHaveBeenCalledOnce()
    expect(api.mock.calls.some(([url]) => url === acceptance)).toBe(false)
  })
})
