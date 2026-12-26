import { describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import PurchasePage from '~/pages/billing/campaign-purchase/[id].vue'
const mocks = vi.hoisted(() => ({ getCampaignPurchase: vi.fn(), confirm: vi.fn() }))
vi.mock('~/composables/useCampaignPurchaseApi', () => ({ useCampaignPurchaseApi: () => mocks }))
const money = { currency: 'JPY', amountIncludingTax: 1100, amountExcludingTax: 1000, taxAmount: 100, taxName: null, taxRateBasisPoints: 1000 }
const data = { id: 'abc', state: 'CONSENT_REQUIRED', initialTotal: money, nextMonthlyTotal: money, expiresAt: '2027-01-01T00:00:00Z', checkoutUrl: null, campaignDiscount: { initialDiscountAmount: 100, nextDiscountAmount: 100, initialRegularTotal: money, nextRegularTotal: money } }
const settle = () => new Promise(resolve => setTimeout(resolve, 0))
describe('割引購入の支払い復帰', () => {
  it('確定後は元画面を残して別タブの決済リンクを示し、復帰時に状態を更新する', async () => {
    useFeatureFlagStore().closureState = 'open'
    mocks.getCampaignPurchase.mockReset().mockResolvedValue({ data })
    mocks.confirm.mockReset().mockResolvedValue({ data: { ...data, state: 'PAYMENT_REQUIRED', checkoutUrl: 'https://example.test/invoice' } })
    const wrapper = await mountSuspended(PurchasePage, { route: '/billing/campaign-purchase/abc' })
    await settle()
    const button = wrapper.findAll('button').find(b => b.text().includes('Confirm'))
    expect(button).toBeDefined()
    await button!.trigger('click')
    await settle()
    const link = wrapper.get('a[href="https://example.test/invoice"]')
    expect(link.attributes('target')).toBe('_blank')
    expect(link.attributes('rel')).toBe('noopener noreferrer')
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()
    expect(mocks.getCampaignPurchase.mock.calls.length).toBeGreaterThanOrEqual(2)
  }, 30000)
})
