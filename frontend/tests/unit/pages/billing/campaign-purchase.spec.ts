import { describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import type { PropType } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import PurchasePage from '~/pages/billing/campaign-purchase/[id].vue'
const request = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => request)
mockNuxtImport('useRoute', () => () => ({ params: { id: 'abc' } }))
const money = { currency: 'JPY', amountIncludingTax: 1100, amountExcludingTax: 1000, taxAmount: 100, taxName: null, taxRateBasisPoints: 1000 }
const data = { id: 'abc', state: 'CONSENT_REQUIRED', initialTotal: money, nextMonthlyTotal: money, expiresAt: '2027-01-01T00:00:00Z', checkoutUrl: null, campaignDiscount: { initialDiscountAmount: 100, nextDiscountAmount: 100, initialRegularTotal: money, nextRegularTotal: money } }
const path = '/api/v1/me/billing/campaign-purchases/abc'
const settle = () => new Promise(resolve => setTimeout(resolve, 0))
const dialog = defineComponent({
  props: {
    sendEmailCode: { type: Function as PropType<() => Promise<void>>, required: true },
    authenticateEmail: { type: Function as PropType<(code: string) => Promise<boolean>>, required: true },
  },
  emits: ['authenticated', 'cancel'],
  setup(props, { emit }) {
    async function verify() {
      await props.sendEmailCode()
      if (await props.authenticateEmail('123456')) emit('authenticated')
    }
    return () => h('button', { 'data-testid': 'challenge', onClick: verify }, 'Verify email')
  },
})

describe('割引購入の支払い復帰', () => {
  it('本人確認後にだけ確定し、通信失敗の再送で同じ承認とキーを使用する', async () => {
    useFeatureFlagStore().closureState = 'open'
    sessionStorage.clear()
    const confirm = vi.fn().mockRejectedValueOnce(new Error('network interrupted'))
      .mockResolvedValue({ data: { ...data, state: 'PAYMENT_REQUIRED', checkoutUrl: 'https://example.test/invoice' } })
    request.mockReset().mockImplementation((url, options) => {
      if (url === path) return Promise.resolve({ data })
      if (url === `${path}/approvals/prepare`) return Promise.resolve({ data: { approvalId: 'approval-id' } })
      if (url === `${path}/confirm`) return confirm(options)
      return Promise.resolve({})
    })
    const wrapper = await mountSuspended(PurchasePage, {
      route: '/billing/campaign-purchase/abc',
      global: { stubs: { PurchaseReauthDialog: dialog } },
    })
    await settle()

    expect(request).toHaveBeenCalledWith(path)
    const button = wrapper.get('[data-testid="campaign-purchase-confirm"]')
    await button.trigger('click')
    await settle()
    expect(request).toHaveBeenCalledWith(`${path}/approvals/prepare`, { method: 'POST', body: {} })
    expect(confirm).not.toHaveBeenCalled()

    await wrapper.get('[data-testid="challenge"]').trigger('click')
    await settle()
    expect(request).toHaveBeenCalledWith(`${path}/approvals/email/verify`, {
      method: 'POST', body: { approvalId: 'approval-id', code: '123456' },
    })
    expect(confirm).toHaveBeenCalledTimes(1)
    await button.trigger('click')
    await settle()

    expect(confirm).toHaveBeenCalledTimes(2)
    expect(confirm.mock.calls[0]).toEqual(confirm.mock.calls[1])
    expect(confirm.mock.calls[0]?.[0]).toMatchObject({
      method: 'POST',
      body: { approvalId: 'approval-id' },
      headers: { 'Idempotency-Key': expect.any(String) },
    })
    const link = wrapper.get('a[href="https://example.test/invoice"]')
    expect(link.attributes('target')).toBe('_blank')
    expect(link.attributes('rel')).toBe('noopener noreferrer')
    expect(JSON.parse(sessionStorage.getItem('campaign-confirmation:abc')!)).toEqual({
      approvalId: 'approval-id', key: confirm.mock.calls[0]?.[0].headers['Idempotency-Key'],
    })
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()
    expect(request.mock.calls.filter(([url]) => url === path).length).toBeGreaterThanOrEqual(2)
    wrapper.unmount()
  }, 30000)

  it('画面の再読込後も処理中の確定を同じ承認と冪等キーで再送する', async () => {
    useFeatureFlagStore().closureState = 'open'
    sessionStorage.setItem('campaign-confirmation:abc', JSON.stringify({ approvalId: 'stored-approval', key: 'stored-key' }))
    request.mockReset().mockImplementation((url) => {
      if (url === path) return Promise.resolve({ data: { ...data, state: 'PENDING' } })
      return Promise.resolve({ data: { ...data, state: 'PAYMENT_REQUIRED', checkoutUrl: 'https://example.test/reopened' } })
    })
    const wrapper = await mountSuspended(PurchasePage, { route: '/billing/campaign-purchase/abc' })
    await settle()
    await wrapper.get('[data-testid="campaign-purchase-confirm"]').trigger('click')
    await settle()

    expect(request).toHaveBeenCalledWith(`${path}/confirm`, {
      method: 'POST', body: { approvalId: 'stored-approval' }, headers: { 'Idempotency-Key': 'stored-key' },
    })
    expect(request.mock.calls.some(([url]) => url === `${path}/approvals/prepare`)).toBe(false)
    expect(wrapper.get('a[href="https://example.test/reopened"]').attributes('target')).toBe('_blank')
    expect(sessionStorage.getItem('campaign-confirmation:abc')).not.toBeNull()
    request.mockImplementation(() => Promise.resolve({ data: { ...data, state: 'APPLIED' } }))
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()
    expect(sessionStorage.getItem('campaign-confirmation:abc')).toBeNull()
    wrapper.unmount()
  }, 30000)
})
