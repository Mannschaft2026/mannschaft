import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import BillingContractPaymentMethod from './BillingContractPaymentMethod.vue'

const { api, handleApiError } = vi.hoisted(() => ({ api: vi.fn(), handleApiError: vi.fn() }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))

const contractId = '00000000-0000-7000-8000-000000000001'
const path = `/api/v1/me/billing/contracts/${contractId}/payment-method`
const currentCard = { brand: 'visa', last4: '4242' }
const replacementCard = { id: 'a'.repeat(64), brand: 'mastercard', last4: '4444' }
const otherCard = { id: 'b'.repeat(64), brand: 'visa', last4: '5555' }
const preview = {
  contractId,
  scopeKind: 'TEAM',
  scopeId: 42,
  productName: 'Plus',
  status: 'READY',
  currentCard,
  replacementCard: null,
  availableCards: [replacementCard, otherCard],
}
const approval = { transactionId: '00000000-0000-7000-8000-000000000010', approvalContext: 'c'.repeat(64), cardId: replacementCard.id }
const prepared = { ...approval, preview: { ...preview, replacementCard } }
const applied = { ...preview, status: 'ALREADY_APPLIED', currentCard: replacementCard, replacementCard }

function openComponent() {
  return mountSuspended(BillingContractPaymentMethod, {
    props: { contractId, scopeKind: 'TEAM', scopeId: 42 },
    global: {
      stubs: {
        Dialog: { props: ['visible'], template: '<div v-if="visible" role="dialog"><slot /></div>' },
        BillingCardSetupForm: { template: `<button data-testid="test-card-confirm" @click="$emit('confirmed')">Confirm</button>` },
      },
    },
  })
}

async function prepareChange(wrapper: Awaited<ReturnType<typeof openComponent>>) {
  await wrapper.get('[data-testid="billing-contract-card-open"]').trigger('click')
  await flushPromises()
  await wrapper.get('[data-testid="billing-contract-card-select"]').setValue(replacementCard.id)
  await wrapper.get('form').trigger('submit')
  await flushPromises()
}

async function approveByEmail(wrapper: Awaited<ReturnType<typeof openComponent>>) {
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

describe('BillingContractPaymentMethod', () => {
  it('対象契約と選択したカードを表示し、メール認証してから同じ契約だけに適用する', async () => {
    api.mockResolvedValueOnce({ data: preview })
      .mockResolvedValueOnce({ data: prepared })
      .mockResolvedValueOnce({})
      .mockResolvedValueOnce({})
      .mockResolvedValueOnce({ data: applied })
    const wrapper = await openComponent()

    await prepareChange(wrapper)

    const dialog = wrapper.get('[role="dialog"]')
    expect(dialog.text()).toContain(contractId)
    expect(dialog.text()).toContain('Plus')
    expect(dialog.text()).toContain('4444')
    expect(dialog.text()).not.toContain('5555')
    expect(api.mock.calls).toEqual([
      [path],
      [`${path}/approvals/prepare`, { method: 'POST', body: { cardId: replacementCard.id } }],
    ])

    await approveByEmail(wrapper)

    expect(api.mock.calls.slice(2)).toEqual([
      [`${path}/approvals/email/send`, { method: 'POST', body: approval }],
      [`${path}/approvals/email/verify`, { method: 'POST', body: { ...approval, code: '123456' } }],
      [path, { method: 'POST', body: approval }],
    ])
    expect(wrapper.find('[role="status"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('4444')
    expect(wrapper.text()).not.toContain('4242')
  })

  it('専用契約へのカード登録後は候補を取り直し、再認証するまでは適用しない', async () => {
    const registerable = { ...preview, canRegisterCard: true }
    const intent = 'seti_test'
    api.mockResolvedValueOnce({ data: registerable })
      .mockResolvedValueOnce({ data: { setupIntentId: intent, clientSecret: 'test-secret', status: 'requires_payment_method' } })
      .mockResolvedValueOnce({ data: replacementCard })
      .mockResolvedValueOnce({ data: registerable })
    const wrapper = await openComponent()

    await wrapper.get('[data-testid="billing-contract-card-open"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-testid="billing-contract-register-card"]').trigger('click')
    await wrapper.get('[data-testid="billing-contract-register-start"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-testid="test-card-confirm"]').trigger('click')
    await flushPromises()

    const registrationId = api.mock.calls[1]?.[1]?.body.registrationId
    expect(registrationId).toMatch(/^[0-9a-f-]{36}$/i)
    expect(api.mock.calls).toEqual([
      [path],
      [`${path}/setup-intents`, { method: 'POST', body: { registrationId } }],
      [`${path}/setup-intents/confirm`, { method: 'POST', body: { registrationId, setupIntentId: intent } }],
      [path],
    ])
    expect(wrapper.text()).toContain('4242')
    expect(wrapper.find('[data-testid="billing-contract-card-select"]').exists()).toBe(true)
  })

  it('通信断の再試行では同じ契約・カード・承認だけで結果を取得する', async () => {
    api.mockResolvedValueOnce({ data: preview })
      .mockResolvedValueOnce({ data: prepared })
      .mockResolvedValueOnce({})
      .mockResolvedValueOnce({})
      .mockRejectedValueOnce(new Error('network'))
      .mockResolvedValueOnce({ data: applied })
    const wrapper = await openComponent()
    await prepareChange(wrapper)
    await approveByEmail(wrapper)
    const retry = wrapper.get('[data-testid="billing-contract-card-retry"]')
    expect(wrapper.text()).toContain('4242')
    expect(wrapper.find('[role="status"]').exists()).toBe(false)

    await retry.trigger('click')
    await flushPromises()

    expect(api.mock.calls.slice(-2)).toEqual(Array.from({ length: 2 }, () => [path, { method: 'POST', body: approval }]))
    expect(wrapper.find('[role="status"]').exists()).toBe(true)
  })

  it('引継ぎ・凍結などで契約のカード変更が不可なら本人確認へ進めない', async () => {
    api.mockResolvedValueOnce({ data: { ...preview, status: 'UNAVAILABLE', availableCards: [] } })
    const wrapper = await openComponent()

    await wrapper.get('[data-testid="billing-contract-card-open"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="billing-contract-card-prepare"]').exists()).toBe(false)
    expect(api.mock.calls).toEqual([[path]])
  })

  it('本人確認の準備応答が別の契約なら承認画面を開かない', async () => {
    api.mockResolvedValueOnce({ data: preview })
      .mockResolvedValueOnce({ data: { ...prepared, preview: { ...prepared.preview, contractId: 'different-contract' } } })
    const wrapper = await openComponent()

    await prepareChange(wrapper)

    expect(wrapper.find('[role="dialog"]').exists()).toBe(false)
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
  })
})
