import { parseApiError } from './apiError'

export function campaignPurchaseErrorKey(error: unknown): string {
  const { code } = parseApiError(error)
  if (code === 'ENTITLEMENT_043') return 'campaignPurchase.belowMinimum'
  if (code === 'ENTITLEMENT_042') return 'campaignPurchase.ineligible'
  return 'campaignPurchase.failed'
}

export function campaignPurchaseExpiry(value: string, locale: string): string {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(date)
}
