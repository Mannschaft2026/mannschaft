import { describe, expect, it } from 'vitest'
import { campaignPurchaseErrorKey, campaignPurchaseExpiry } from '~/utils/campaignPurchaseDisplay'

describe('割引購入のエラー表示', () => {
  it('共通APIエラーの043だけを最低決済額の案内にする', () => {
    expect(campaignPurchaseErrorKey({ data: { error: { code: 'ENTITLEMENT_043' } } })).toBe('campaignPurchase.belowMinimum')
    expect(campaignPurchaseErrorKey({ data: { error: { code: 'ENTITLEMENT_042' } } })).toBe('campaignPurchase.failed')
    expect(campaignPurchaseErrorKey(new Error('network'))).toBe('campaignPurchase.failed')
  })
  it('期限をロケールに沿って表示し、不正な値はそのまま返す', () => {
    expect(campaignPurchaseExpiry('2026-04-01T00:00:00Z', 'en-US')).not.toBe('2026-04-01T00:00:00Z')
    expect(campaignPurchaseExpiry('invalid', 'ja-JP')).toBe('invalid')
  })
})
