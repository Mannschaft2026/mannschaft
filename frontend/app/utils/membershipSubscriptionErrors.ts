/**
 * CMP-261203-1520 会費契約（membership subscription）の適格喪失・期末解約まわりのエラー判定。
 *
 * BE の ErrorCode はワイヤ上 `MEMBERSHIP_BILLING_NNN` 形式。設計書上の名前（`SUBSCRIPTION_NOT_ACTIVE` 等）でも
 * 判定できるよう両方を受け付ける。新コード `SUBSCRIPTION_ENDING_AT_PERIOD_END` の採番が確定したら
 * `ENDING_AT_PERIOD_END_CODES` に追記する。
 */

/** 解約理由（BE: membership_subscriptions.cancel_reason）。 */
export type SubscriptionCancelReason = 'USER' | 'PAYER_WITHDRAWAL' | 'ELIGIBILITY_LOST'

/** 継続課金が ACTIVE でない（409）。 */
export const SUBSCRIPTION_NOT_ACTIVE_CODES: readonly string[] = [
  'MEMBERSHIP_BILLING_016',
  'SUBSCRIPTION_NOT_ACTIVE',
]

/** 期末解約が予約済みのため加入・再開できない（409）。 */
export const ENDING_AT_PERIOD_END_CODES: readonly string[] = ['SUBSCRIPTION_ENDING_AT_PERIOD_END']

/** 項目が存在しない・受益者が非適格（404・両者は同一応答）。 */
export const PAYMENT_ITEM_UNAVAILABLE_CODE = 'PAYMENT_001'

interface ApiErrorShape {
  statusCode?: number
  status?: number
  response?: { status?: number }
  data?: { error?: { code?: string, details?: Record<string, unknown> | null } }
}

/** ofetch 由来のエラーから HTTP ステータスを取り出す。 */
export function subscriptionErrorStatus(err: unknown): number | undefined {
  const e = err as ApiErrorShape | null
  return e?.response?.status ?? e?.statusCode ?? e?.status
}

/** BE 共通エラー形（data.error.code）からエラーコードを取り出す。 */
export function subscriptionErrorCode(err: unknown): string | undefined {
  return (err as ApiErrorShape | null)?.data?.error?.code
}

/** 期末解約予約によるエラーか。 */
export function isEndingAtPeriodEndError(err: unknown): boolean {
  const code = subscriptionErrorCode(err)
  return !!code && ENDING_AT_PERIOD_END_CODES.includes(code)
}

/** ACTIVE でないことによる 409 か。 */
export function isSubscriptionNotActiveError(err: unknown): boolean {
  const code = subscriptionErrorCode(err)
  return !!code && SUBSCRIPTION_NOT_ACTIVE_CODES.includes(code)
}

/**
 * エラー details から期末日（"YYYY-MM-DD" または ISO）を取り出す。無ければ null。
 * BE が details に載せるキーは `currentPeriodEnd`（API 契約）。
 */
export function endingPeriodEndFromError(err: unknown): string | null {
  const details = (err as ApiErrorShape | null)?.data?.error?.details
  const v = details?.currentPeriodEnd
  return typeof v === 'string' && v.length > 0 ? v : null
}
