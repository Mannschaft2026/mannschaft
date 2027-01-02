import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useCampaignPurchaseApi } from '~/composables/useCampaignPurchaseApi'
const request = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => request)
describe('割引購入 API', () => {
  it('見積りと確定に指定した冪等キーを送る', async () => {
    const api = useCampaignPurchaseApi()
    const body = { scopeKind: 'ORG' as const, scopeId: 7, productKind: 'PLAN' as const, productKey: 'P', couponCode: 'CODE' }
    await api.quote(body, 'quote-key')
    expect(request).toHaveBeenCalledWith('/api/v1/me/billing/quotes', { method: 'POST', body, headers: { 'Idempotency-Key': 'quote-key' } })
    await api.confirm('purchase-id', 'approval-id', 'confirm-key')
    expect(request).toHaveBeenCalledWith('/api/v1/me/billing/campaign-purchases/purchase-id/confirm', { method: 'POST', body: { approvalId: 'approval-id' }, headers: { 'Idempotency-Key': 'confirm-key' } })
  })
})
