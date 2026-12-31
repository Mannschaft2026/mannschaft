/**
 * ログイン履歴の種別の表示名と色。
 *
 * サーバーは AuditEventType のうち AUTH に属する種別をすべて返す。アカウント設定と専用ページで
 * 対応表が分かれると片方だけ訳が欠けるので、ここ1か所で持つ。種別を増やしたらここにも足すこと。
 */
type LoginHistorySeverity = 'success' | 'warn' | 'danger'

export function useLoginHistoryEvent() {
  const { t } = useI18n()

  function eventLabel(eventType: string): string {
    const labels: Record<string, string> = {
      LOGIN_SUCCESS: t('settings.login_history.event_login_success'),
      LOGIN_FAILED: t('settings.login_history.event_login_failure'),
      WEBAUTHN_LOGIN: t('settings_pages.login_history.webauthn_login'),
      WEBAUTHN_LOGIN_FAILED: t('settings_pages.login_history.webauthn_login_failed'),
      WEBAUTHN_CREDENTIAL_REGISTERED: t('settings_pages.login_history.webauthn_registered'),
      WEBAUTHN_CREDENTIAL_REMOVED: t('settings_pages.login_history.webauthn_removed'),
      REAUTH_SUCCEEDED: t('settings_pages.login_history.reauth_succeeded'),
      REAUTH_FAILED: t('settings_pages.login_history.reauth_failed'),
      LOGOUT: t('settings.login_history.event_logout'),
      LOGOUT_SESSION: t('settings_pages.login_history.logout_session'),
      LOGOUT_ALL_SESSIONS: t('settings_pages.login_history.logout_all_sessions'),
      TOKEN_REUSE_DETECTED: t('settings_pages.login_history.token_reuse'),
      TOKEN_REPLAY_RESCUED_SAME_DEVICE: t('settings_pages.login_history.same_device_reconnected'),
      DEVICE_FINGERPRINT_MISMATCH: t('settings_pages.login_history.device_changed'),
      NEW_DEVICE_LOGIN: t('settings_pages.login_history.new_device'),
    }
    return labels[eventType] || eventType
  }

  function eventSeverity(eventType: string): LoginHistorySeverity {
    if (['LOGIN_FAILED', 'WEBAUTHN_LOGIN_FAILED', 'REAUTH_FAILED'].includes(eventType)) return 'danger'
    if (eventType === 'TOKEN_REUSE_DETECTED' || eventType === 'DEVICE_FINGERPRINT_MISMATCH') return 'warn'
    if (eventType.includes('LOGOUT')) return 'warn'
    return 'success'
  }

  return { eventLabel, eventSeverity }
}
