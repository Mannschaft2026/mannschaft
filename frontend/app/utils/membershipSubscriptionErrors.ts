/**
 * CMP-261203-1520 会費契約（membership subscription）の適格喪失・期末解約まわりのエラー判定。
 *
 * BE の ErrorCode はワイヤ上 `MEMBERSHIP_BILLING_NNN` 形式。設計書上の名前（`SUBSCRIPTION_NOT_ACTIVE` 等）でも
 * 判定できるよう両方を受け付ける。`SUBSCRIPTION_ENDING_AT_PERIOD_END` は `MEMBERSHIP_BILLING_026`
 * （予約中の subscribe / resume の 409）。期末日はエラーに構造化して載らないため、契約の
 * validUntil（一覧）から取る。
 */

/** 継続課金が ACTIVE でない（409）。 */
export const SUBSCRIPTION_NOT_ACTIVE_CODES: readonly string[] = [
  'MEMBERSHIP_BILLING_016',
  'SUBSCRIPTION_NOT_ACTIVE',
]

/** 期末解約が予約済みのため加入・再開できない（409）。 */
export const ENDING_AT_PERIOD_END_CODES: readonly string[] = [
  'MEMBERSHIP_BILLING_026',
  'SUBSCRIPTION_ENDING_AT_PERIOD_END',
]

/**
 * 利用者の期末解約を処理中（BE で解約の意図が残っている）のため、今月スキップ・再開できない（409）。
 * CMP-261203-2043: 解約 API が DB の確定で失敗（5xx）しても Stripe は解約を受け付けている場合があり、
 * その間のスキップ・再開を BE が拒否する。
 */
export const CANCEL_IN_PROGRESS_CODES: readonly string[] = [
  'MEMBERSHIP_BILLING_027',
  'SUBSCRIPTION_CANCEL_IN_PROGRESS',
]

/** 項目が存在しない・受益者が非適格（404・両者は同一応答）。 */
export const PAYMENT_ITEM_UNAVAILABLE_CODE = 'PAYMENT_001'

interface ApiErrorShape {
  statusCode?: number
  status?: number
  response?: { status?: number }
  data?: { error?: { code?: string } }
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

/** 利用者の期末解約を処理中であることによる 409 か。 */
export function isCancelInProgressError(err: unknown): boolean {
  const code = subscriptionErrorCode(err)
  return !!code && CANCEL_IN_PROGRESS_CODES.includes(code)
}

/**
 * 5xx か（useApi の共通ハンドラが「サーバーエラー」のトーストを既に 1 枚出している・CMP-261125-1951）。
 * 画面側で重ねてトーストを出さない判定に使う。
 */
export function isSubscriptionServerError(err: unknown): boolean {
  const status = subscriptionErrorStatus(err)
  return status !== undefined && status >= 500
}
