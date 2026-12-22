import { parseApiError } from './apiError'

export function campaignPurchaseErrorKey(error: unknown): string {
  return parseApiError(error).code === 'ENTITLEMENT_043'
    ? 'campaignPurchase.belowMinimum'
    : 'campaignPurchase.failed'
}

export function campaignPurchaseExpiry(value: string, locale: string): string {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(date)
}
