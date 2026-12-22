import type { BillingScopeKind } from '~/composables/useBillingApi'

export interface CampaignMoney {
  currency: string
  amountIncludingTax: number
  amountExcludingTax: number
  taxAmount: number
  taxName: string | null
  taxRateBasisPoints: number | null
}
export interface CampaignQuote {
  quoteId: string
  initialTotal: CampaignMoney
  nextMonthlyTotal: CampaignMoney
  expiresAt: string
  campaignDiscount: { initialDiscountAmount: number; nextDiscountAmount: number } | null
}
export interface CampaignPurchase {
  id: string
  state: 'SETUP_REQUIRED' | 'CONSENT_REQUIRED' | 'PAYMENT_REQUIRED' | 'APPLIED' | 'EXPIRED' | 'REVIEW' | 'PENDING'
  initialTotal: CampaignMoney
  nextMonthlyTotal: CampaignMoney
  expiresAt: string
  checkoutUrl: string | null
}
export function useCampaignPurchaseApi() {
  const api = useApi()
  return {
    quote: (body: { scopeKind: BillingScopeKind; scopeId: number; productKind: 'PLAN' | 'ADDON'; productKey: string; couponCode: string }, key: string) =>
      api<{ data: CampaignQuote }>('/api/v1/me/billing/quotes', { method: 'POST', body, headers: { 'Idempotency-Key': key } }),
    checkout: (quoteId: string, key: string) =>
      api<{ data: { campaignPurchaseId: string | null; checkoutUrl: string | null; expiresAt: string } }>('/api/v1/me/billing/checkout-sessions', { method: 'POST', body: { quoteId }, headers: { 'Idempotency-Key': key } }),
    get: (id: string) => api<{ data: CampaignPurchase }>(`/api/v1/me/billing/campaign-purchases/${encodeURIComponent(id)}`),
    confirm: (id: string, key: string) => api<{ data: CampaignPurchase }>(`/api/v1/me/billing/campaign-purchases/${encodeURIComponent(id)}/confirm`, { method: 'POST', headers: { 'Idempotency-Key': key } }),
  }
}
