import { getApiErrorCode, getLoadErrorHttpStatus, classifyLoadError, isScopeNotFound } from '~/utils/loadError'

/** 他の人・他の端末の操作が先に済んでいた、または間隔が足りないという正常な結末。エラー報告は送らない。 */
const OUTCOME_KEYS: Record<string, string> = {
  SAFETY_002: 'safetyCheck.error.closed',
  SAFETY_003: 'safetyCheck.error.already_responded',
  SAFETY_011: 'safetyCheck.error.remind_too_frequent',
}

/** この画面で起こり得る、理由の分かる失敗。 */
const REASON_KEYS: Record<string, string> = {
  SAFETY_001: 'safetyCheck.error.not_found',
  SAFETY_004: 'safetyCheck.error.invalid_status',
  SAFETY_010: 'safetyCheck.error.access_denied',
  COMMON_001: 'error.COMMON_001',
  COMMON_002: 'error.COMMON_002',
  FEATURE_GATE_001: 'error.featureDisabled',
}

/**
 * 安否確認の操作・取得の失敗を利用者へ知らせる。
 *
 * 共通の handleApiError は BE の日本語文言を優先して出すため、ここでは使わず、必ず利用中の言語の文言を出す。
 * 報告の送信・5xx と課金案内（ENTITLEMENT_003）で通知を重ねない扱いは handleApiError と同じにする。
 */
export function useSafetyCheckFailure() {
  const { t } = useI18n()
  const notification = useNotification()
  const { captureQuiet } = useErrorReport()

  /**
   * @param fallbackKey 理由の分からない失敗で出す文言のキー
   * @param alreadyNotified 同じ原因の失敗をすでに知らせたか。true なら報告だけ送り、通知は出さない
   * @returns 他の人・他の端末の操作で状態が変わっていた（409）か。true なら呼び出し側は最新の状態を取り直す
   */
  function notifyFailure(error: unknown, fallbackKey: string, alreadyNotified = false): boolean {
    const code = getApiErrorCode(error) ?? ''
    const status = getLoadErrorHttpStatus(error)
    if (OUTCOME_KEYS[code]) {
      notification.error(t(OUTCOME_KEYS[code]))
      return status === 409
    }
    captureQuiet(error, { context: 'safety-check' })
    const shownElsewhere = (status !== undefined && status >= 500) || code === 'ENTITLEMENT_003'
    if (!shownElsewhere && !alreadyNotified) notification.error(t('dialog.error'), t(REASON_KEYS[code] ?? fallbackKey))
    return status === 409
  }

  return { notifyFailure }
}

/** 一覧と詳細の取得失敗が同じ原因か。拒否は一覧が 403・詳細が 404（存在の秘匿）になるので同じとみなす。 */
export function isSameSafetyLoadFailure(a: unknown, b: unknown): boolean {
  if (!a || !b) return false
  return (isScopeNotFound(a) && isScopeNotFound(b)) || classifyLoadError(a) === classifyLoadError(b)
}
