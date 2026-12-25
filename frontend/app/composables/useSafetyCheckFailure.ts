import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'

/** 利用者が理由を知る必要のある業務エラー。BE の日本語文言ではなく、利用中の言語で出す。 */
const REASON_KEYS: Record<string, string> = {
  SAFETY_002: 'safetyCheck.error.closed',
  SAFETY_003: 'safetyCheck.error.already_responded',
  SAFETY_011: 'safetyCheck.error.remind_too_frequent',
}

/** 安否確認の操作・取得の失敗を利用者へ知らせる。 */
export function useSafetyCheckFailure() {
  const { t } = useI18n()
  const notification = useNotification()
  const { handleApiError } = useErrorHandler()

  /**
   * @param fallbackKey 理由の分からない失敗で出す文言のキー
   * @returns 他の人・他の端末の操作で状態が変わっていた（409）か。true なら呼び出し側は最新の状態を取り直す
   */
  function notifyFailure(error: unknown, fallbackKey: string): boolean {
    const reasonKey = REASON_KEYS[getApiErrorCode(error) ?? '']
    if (reasonKey) notification.error(t(reasonKey))
    else handleApiError(error, 'safety-check', t(fallbackKey))
    return getLoadErrorHttpStatus(error) === 409
  }

  return { notifyFailure }
}
