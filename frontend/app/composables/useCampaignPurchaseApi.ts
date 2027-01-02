import type { BillingScopeKind } from '~/composables/useBillingApi'

export interface CampaignMoney {
  currency: string
  amountIncludingTax: number
  amountExcludingTax: number
  taxAmount: number
  taxName: string | null
  taxRateBasisPoints: number | null
}
export interface CampaignDiscount {
  initialDiscountAmount: number
  nextDiscountAmount: number
  initialRegularTotal: CampaignMoney
  nextRegularTotal: CampaignMoney
}
export interface CampaignQuote {
  quoteId: string
  initialTotal: CampaignMoney
  nextMonthlyTotal: CampaignMoney
  expiresAt: string
  campaignDiscount: CampaignDiscount | null
}
export interface CampaignPurchase {
  id: string
  state: 'SETUP_REQUIRED' | 'CONSENT_REQUIRED' | 'PAYMENT_REQUIRED' | 'APPLIED' | 'EXPIRED' | 'REVIEW' | 'PENDING'
  initialTotal: CampaignMoney
  nextMonthlyTotal: CampaignMoney
  expiresAt: string
  checkoutUrl: string | null
  campaignDiscount: CampaignDiscount | null
}
export function campaignPurchasePath(id: string) {
  return `/api/v1/me/billing/campaign-purchases/${encodeURIComponent(id)}`
}

export function useCampaignPurchaseApi() {
  const api = useApi()
  return {
    quote: (body: { scopeKind: BillingScopeKind; scopeId: number; productKind: 'PLAN' | 'ADDON'; productKey: string; couponCode: string }, key: string) =>
      api<{ data: CampaignQuote }>('/api/v1/me/billing/quotes', { method: 'POST', body, headers: { 'Idempotency-Key': key } }),
    checkout: (quoteId: string, key: string) =>
      api<{ data: { campaignPurchaseId: string | null; checkoutUrl: string | null; expiresAt: string } }>('/api/v1/me/billing/checkout-sessions', { method: 'POST', body: { quoteId }, headers: { 'Idempotency-Key': key } }),
    getCampaignPurchase: (id: string) => api<{ data: CampaignPurchase }>(campaignPurchasePath(id)),
    confirm: (id: string, approvalId: string, key: string) =>
      api<{ data: CampaignPurchase }>(`${campaignPurchasePath(id)}/confirm`, { method: 'POST', body: { approvalId }, headers: { 'Idempotency-Key': key } }),
  }
}
