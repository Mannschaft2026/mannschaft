import { afterEach, describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h } from 'vue'

const getPayableDues = vi.fn()
const prepareBatch = vi.fn()
const batchApprovalStep = vi.fn()
const openBatch = vi.fn()
const checkoutBatchLine = vi.fn()
const transactionId = 'batch-approval'
const selection = (itemId: number) => ({ beneficiaryUserId: 10, paymentItemId: itemId })
const getConnectCheckoutStatus = vi.fn()
const retrievePaymentIntent = vi.fn()
const routeState = { path: '/me/guardianship/bulk-payment', query: {} as Record<string, string> }

interface PageVm {
  selected: Set<string>
  handleBulkCheckout: () => void
}

vi.mock('~/composables/usePayableDuesApi', () => ({
  usePayableDuesApi: () => ({ getPayableDues, prepareBatch, batchApprovalStep, openBatch, checkoutBatchLine }),
}))
vi.mock('~/composables/usePaymentApi', () => ({
  usePaymentApi: () => ({ getConnectCheckoutStatus }),
}))
vi.mock('~/composables/useStripeSetup', () => ({
  useStripeSetup: () => ({ retrievePaymentIntent }),
}))
mockNuxtImport('useRoute', () => () => routeState)

const wrappers: Array<{ unmount: () => void }> = []
afterEach(() => { wrappers.splice(0).forEach(wrapper => wrapper.unmount()) })

const Page = (await import('~/pages/me/guardianship/bulk-payment.vue')).default

const dues = [
  { beneficiaryUserId: 10, beneficiaryDisplayName: '子', scopeType: 'team', scopeId: 1, scopeName: 'Team', paymentItemId: 7, itemName: '会費', faceAmount: 1000, payerSurcharge: 0, totalCharge: 1000, dueDate: null, kind: 'ONE_TIME', authorizationVia: 'GUARDIAN', alreadyPaid: false, paidByUserId: null, paidByDisplayName: null, paidAt: null },
  { beneficiaryUserId: 10, beneficiaryDisplayName: '子', scopeType: 'team', scopeId: 1, scopeName: 'Team', paymentItemId: 8, itemName: '登録料', faceAmount: 2000, payerSurcharge: 0, totalCharge: 2000, dueDate: null, kind: 'ONE_TIME', authorizationVia: 'GUARDIAN', alreadyPaid: false, paidByUserId: null, paidByDisplayName: null, paidAt: null },
] as const

beforeEach(() => {
  sessionStorage.clear()
  routeState.query = {}
  getPayableDues.mockReset().mockResolvedValue({ data: { items: [...dues] } })
  prepareBatch.mockReset().mockImplementation(async (items: Array<ReturnType<typeof selection>>) => {
    const chosen = dues.filter(due => items.some(item => item.paymentItemId === due.paymentItemId))
    return { data: {
      transactionId, currency: 'JPY', amount: chosen.reduce((sum, due) => sum + due.totalCharge, 0),
      items: chosen.map(due => ({
        itemId: due.paymentItemId, itemName: due.itemName, beneficiaryUserId: due.beneficiaryUserId,
        beneficiaryName: due.beneficiaryDisplayName, recipient: due.scopeName, faceAmount: due.faceAmount,
        payerFee: due.payerSurcharge, amount: due.totalCharge, currency: 'JPY',
      })),
    } }
  })
  batchApprovalStep.mockReset().mockResolvedValue({ data: {} })
  openBatch.mockReset().mockImplementation(async (items: Array<ReturnType<typeof selection>>) => ({
    data: { transactionId, lines: items.map(item => ({ ...item, lineId: `line-${item.paymentItemId}`, memberPaymentId: null })) },
  }))
  checkoutBatchLine.mockReset().mockResolvedValue({ data: { clientSecret: 'pi_secret', memberPaymentId: 1, escrowTransactionId: 'escrow-1' } })
  getConnectCheckoutStatus.mockReset().mockResolvedValue({ data: { memberPaymentId: 1, status: 'PAID' } })
  retrievePaymentIntent.mockReset().mockResolvedValue({ status: 'ok', paymentIntent: { status: 'succeeded' } })
})

async function mountPage() {
  const DialogStub = defineComponent({
    props: { visible: Boolean },
    setup(_, { slots }) {
      return () => h('div', { 'data-dialog-visible': 'true' }, [slots.header?.(), slots.default?.(), slots.footer?.()])
    },
  })
  const wrapper = await mountSuspended(Page, {
    global: { stubs: {
      StripePaymentForm: true, Dialog: DialogStub, Button: true, Checkbox: true, Tag: true,
      PurchaseReauthDialog: {
        props: ['open', 'organization', 'item', 'amount', 'authenticateEmail'],
        emits: ['authenticated'],
        template: `<section v-if="open">
          <p>{{ organization }} {{ item }} {{ amount }}</p>
          <slot />
          <button data-testid="approve-batch"
            @click="authenticateEmail('123456').then(ok => ok && $emit('authenticated'))">approve</button>
        </section>`,
      },
    } },
  })
  wrappers.push(wrapper)
  return wrapper
}

async function requestApproval(wrapper: Awaited<ReturnType<typeof mountPage>>, keys: string[]) {
  const vm = wrapper.vm as unknown as PageVm
  vm.selected = new Set(keys)
  vm.handleBulkCheckout()
  return vi.waitFor(() => wrapper.get('[data-testid="approve-batch"]'))
}

describe('me/guardianship/bulk-payment', () => {
  it('再認証の成功前には起票せず、承認済みバッチと専用明細IDだけで起票する', async () => {
    const wrapper = await mountPage()
    const approve = await requestApproval(wrapper, ['10:7'])
    expect(prepareBatch).toHaveBeenCalledWith([selection(7)])
    expect(openBatch).not.toHaveBeenCalled()
    expect(checkoutBatchLine).not.toHaveBeenCalled()
    await approve.trigger('click')
    await vi.waitFor(() => expect(checkoutBatchLine).toHaveBeenCalledWith([selection(7)], transactionId, 'line-7'))
    expect(batchApprovalStep).toHaveBeenCalledWith('email/verify', { items: [selection(7)], transactionId, code: '123456' })
    expect(sessionStorage.getItem('cmp261215:payment:approved')).toContain(transactionId)
  })

  it('複数明細の確認文言に件数・受領先・合計・部分成功説明を表示する', async () => {
    const wrapper = await mountPage()
    await requestApproval(wrapper, ['10:7', '10:8'])
    const text = wrapper.text()
    expect(text).toContain('You are about to make 2 payment(s).')
    expect(text).toContain('Payments are processed separately for each recipient.')
    expect(text).toContain('Team')
    expect(text).toContain('3,000 JPY')
  })

  it('起票失敗時に後続明細を自動起票しない', async () => {
    checkoutBatchLine.mockRejectedValueOnce(new Error('failed'))
    const wrapper = await mountPage()
    await (await requestApproval(wrapper, ['10:7', '10:8'])).trigger('click')
    await vi.waitFor(() => expect(wrapper.text()).toContain('failed'))
    expect(checkoutBatchLine).toHaveBeenCalledTimes(1)
  })

  it('バッチ再検証の PAYMENT_001 後は残りを起票せず再認証させる', async () => {
    openBatch.mockRejectedValueOnce({ statusCode: 404, data: { error: { code: 'PAYMENT_001' } } })
    const wrapper = await mountPage()
    await (await requestApproval(wrapper, ['10:7', '10:8'])).trigger('click')
    await vi.waitFor(() => expect(wrapper.text()).toContain('This fee could not be found, or it is not available to you'))
    expect(checkoutBatchLine).not.toHaveBeenCalled()
    expect(sessionStorage.getItem('cmp261215:payment:approved')).toBeNull()
    const freshApproval = await requestApproval(wrapper, ['10:8'])
    expect(freshApproval.exists()).toBe(true)
    expect(prepareBatch).toHaveBeenLastCalledWith([selection(8)])
    expect(checkoutBatchLine).not.toHaveBeenCalled()
  })

  it('明細起票の 404 PAYMENT_001 後は、その明細を対象外とし同じ承認の次の明細だけを起票する', async () => {
    checkoutBatchLine.mockRejectedValueOnce({ statusCode: 404, data: { error: { code: 'PAYMENT_001' } } })
    const wrapper = await mountPage()
    await (await requestApproval(wrapper, ['10:7', '10:8'])).trigger('click')
    const approvedItems = [selection(7), selection(8)]
    await vi.waitFor(() => expect(checkoutBatchLine).toHaveBeenCalledTimes(2))
    expect(checkoutBatchLine).toHaveBeenNthCalledWith(1, approvedItems, transactionId, 'line-7')
    expect(checkoutBatchLine).toHaveBeenNthCalledWith(2, approvedItems, transactionId, 'line-8')
    expect(batchApprovalStep).toHaveBeenCalledTimes(1)
  })

  it('単独明細の 404 PAYMENT_001 は対象外メッセージを表示する', async () => {
    checkoutBatchLine.mockRejectedValueOnce({ statusCode: 404, data: { error: { code: 'PAYMENT_001' } } })
    const wrapper = await mountPage()
    await (await requestApproval(wrapper, ['10:7'])).trigger('click')
    await vi.waitFor(() => expect(wrapper.text()).toContain('This fee could not be found, or it is not available to you'))
    expect(checkoutBatchLine).toHaveBeenCalledTimes(1)
  })

  it('起票が 403 MEMBERSHIP_BILLING_001 → 払い手権原なしメッセージを表示し、後続を起票しない', async () => {
    checkoutBatchLine.mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'MEMBERSHIP_BILLING_001' } } })
    const wrapper = await mountPage()
    await (await requestApproval(wrapper, ['10:7', '10:8'])).trigger('click')
    await vi.waitFor(() => expect(wrapper.text()).toContain('You are not authorized to pay for this member'))
    expect(checkoutBatchLine).toHaveBeenCalledTimes(1)
  })

  it('3DS復帰時はPaymentIntent確認後にWebhook反映確認へ進む', async () => {
    routeState.query = { payment_intent_client_secret: 'pi_secret' }
    sessionStorage.setItem('cmp011:payment:batch', JSON.stringify(['10:7']))
    sessionStorage.setItem('cmp011:payment:current', JSON.stringify({
      selectionKey: '10:7',
      memberPaymentId: 1,
      item: dues[0],
    }))
    const wrapper = await mountPage()
    await vi.waitFor(() => expect(retrievePaymentIntent).toHaveBeenCalledWith('pi_secret'), { timeout: 5000 })
    expect(wrapper.text()).not.toContain('payment.guardianBulkPayment.result.checkedOut')
  })

  it('Webhook先行で未払い一覧から消えた明細も保存済み追跡IDでPAIDへ復元する', async () => {
    getPayableDues.mockResolvedValue({ data: { items: [] } })
    sessionStorage.setItem('cmp011:payment:batch', JSON.stringify(['10:7']))
    sessionStorage.setItem('cmp011:payment:current', JSON.stringify({
      selectionKey: '10:7',
      memberPaymentId: 1,
      item: dues[0],
    }))

    await mountPage()

    await vi.waitFor(() => expect(getConnectCheckoutStatus).toHaveBeenCalledWith(7, 1), { timeout: 5000 })
    expect(checkoutBatchLine).not.toHaveBeenCalled()
  })
})
