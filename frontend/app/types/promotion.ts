import type { components } from '~/types/generated'

export type PromotionResponse = components['schemas']['PromotionResponse']
export type PromotionStatus = 'DRAFT' | 'PENDING_APPROVAL' | 'APPROVED' | 'SCHEDULED' | 'PUBLISHING' | 'PUBLISHED' | 'FAILED' | 'CANCELLED'
export type CouponStatus = 'ACTIVE' | 'REDEEMED' | 'EXPIRED' | 'CANCELLED'

export interface CouponResponse {
  id: number
  promotionId: number | null
  code: string
  title: string
  description: string | null
  discountType: 'PERCENTAGE' | 'FIXED_AMOUNT'
  discountValue: number
  maxRedemptions: number | null
  currentRedemptions: number
  status: CouponStatus
  validFrom: string
  validUntil: string
  createdAt: string
}

export interface SegmentPreset {
  id: number
  name: string
  conditions: Record<string, unknown>
}
