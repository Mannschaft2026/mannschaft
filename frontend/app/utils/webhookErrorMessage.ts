import { getApiErrorCode } from '~/utils/loadError'

/**
 * 利用者が直せる失敗（宛先の誤り・上限の超過・過去の期限など）。
 * これらは BE が利用者の言語で返す理由をそのまま出す。ほかの失敗は画面ごとの汎用の文言にする。
 */
const ACTIONABLE_CODES = new Set([
  'WEBHOOK_001',
  'WEBHOOK_002',
  'WEBHOOK_003',
  'WEBHOOK_004',
  'WEBHOOK_006',
  'WEBHOOK_008',
  'WEBHOOK_015',
  'WEBHOOK_016',
  'WEBHOOK_019',
])

/** Webhook 画面の保存・発行の失敗を知らせる文言。 */
export function webhookErrorMessage(error: unknown, generic: string): string {
  const code = getApiErrorCode(error)
  if (!code || !ACTIONABLE_CODES.has(code)) return generic
  return (error as { data?: { error?: { message?: string } } }).data?.error?.message || generic
}
