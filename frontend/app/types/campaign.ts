export type CampaignDuration = 'FIRST_INVOICE' | 'MONTHS'
export interface CampaignProduct { productKind: 'PLAN' | 'ADDON'; productKey: string }
export interface CampaignDraft {
  name: string
  products: CampaignProduct[]
  scopeKinds: ('USER' | 'TEAM' | 'ORG')[]
  startsAt: string
  endsAt: string
  discountBps: number
  duration: CampaignDuration
  months: number | null
  usageLimit: number | null
}
export interface DiscountCampaignResponse extends CampaignDraft {
  id: string
  status: 'DRAFT' | 'PUBLISHED' | 'STOPPED'
  version: number
  revision: number | null
}
