import { useApi } from './useApi'
import type {
  TotpSetupResponse,
  BackupCodesResponse,
  TokenResponse,
  OAuthLoginResponse,
  AuthSessionResponse,
  WebAuthnCredentialResponse,
  WebAuthnRegisterBeginResponse,
  WebAuthnRegisterCompleteRequest,
  WebAuthnLoginBeginResponse,
  WebAuthnLoginCompleteRequest,
  WebAuthnReauthenticateBeginResponse,
  WebAuthnReauthenticateCompleteRequest,
  WebAuthnReauthenticateCompleteResponse,
  UpdateWebAuthnCredentialRequest,
  MessageResponse,
} from '~/types/auth'
import type { components } from '~/types/generated'

type Schemas = components['schemas']

/** 2FA 要素。BE の MfaVerificationMethod に対応する。 */
export type MfaVerificationMethod = NonNullable<Schemas['ValidateTotpLoginRequest']['method']>
export type MfaLoginTokenResponse = Schemas['MfaLoginTokenResponse']
export type MfaEmailSendResponse = Schemas['MfaEmailSendResponse']

/** パスキー再認証の用途。BE の ReauthPurpose に対応し、challenge に束ねられる（用途違いの再認証は使えない）。 */
export type ReauthPurpose = Schemas['WebAuthnReauthenticateBeginRequest']['purpose']
/** パスキー登録・削除前の再認証手段（GET /reauthenticate-method）。 */
export type PasskeyManageReauthMethod = NonNullable<Schemas['PasskeyManageReauthMethodResponse']['method']>
/** パスワード／2FA 要素／メールOTP による再認証の本文（POST /reauthenticate-factor）。 */
export type PasskeyManageReauthRequest = Schemas['PasskeyManageReauthRequest']

export interface MfaValidateRequest {
  mfaSessionToken: string
  method: MfaVerificationMethod
  code: string
}

export function useAuthApi() {
  const api = useApi()

  // === 2FA ===
  async function setup2fa() {
    return api<{ data: TotpSetupResponse }>('/api/v1/auth/2fa/setup', {
      method: 'POST',
    })
  }

  // 再生成は本人確認（パスワード＋有効要素）が必須（AC-44）。body を省略すると BE は 400 を返す。
  async function regenerateBackupCodes(body: {
    method: 'TOTP' | 'BACKUP_CODE' | 'EMAIL'
    code: string
    currentPassword?: string
  }) {
    return api<{ data: BackupCodesResponse }>('/api/v1/auth/2fa/backup-codes/regenerate', {
      method: 'POST',
      body,
    })
  }

  /** リカバリーメール送信。mfaSessionToken は本文で送る（URL・アクセスログに残さない）。 */
  async function requestMfaRecovery(mfaSessionToken: string) {
    return api<{ data: MessageResponse }>('/api/v1/auth/2fa/recovery/request', {
      method: 'POST',
      body: { mfaSessionToken },
    })
  }

  /** リカバリー確認。メールのリンクで届いたトークンを本文で送る。 */
  async function confirmMfaRecovery(token: string) {
    return api<{ data: TokenResponse }>('/api/v1/auth/2fa/recovery/confirm', {
      method: 'POST',
      body: { token },
    })
  }

  /**
   * ログイン時の 2FA 検証（TOTP / メールOTP / バックアップコード）。
   * 形式違反（桁数・数字以外）は BE が 400 で返し、試行回数には計上されない。
   */
  async function validateMfaLogin(body: MfaValidateRequest) {
    return api<{ data: MfaLoginTokenResponse }>('/api/v1/auth/2fa/validate', {
      method: 'POST',
      body,
    })
  }

  /** ログイン用メールOTPの送信。再送待ちは 429 AUTH_076 + Retry-After。 */
  async function sendLoginEmailOtp(mfaSessionToken: string) {
    return api<{ data: MfaEmailSendResponse }>('/api/v1/auth/2fa/email/send', {
      method: 'POST',
      body: { mfaSessionToken },
    })
  }

  // === Sessions ===
  async function getSessions() {
    return api<{ data: AuthSessionResponse[] }>('/api/v1/auth/sessions')
  }

  async function revokeSession(id: number) {
    return api(`/api/v1/auth/sessions/${id}`, { method: 'DELETE' })
  }

  async function revokeAllSessions() {
    return api('/api/v1/auth/sessions', { method: 'DELETE' })
  }

  // === WebAuthn ===
  async function getWebAuthnCredentials() {
    return api<{ data: WebAuthnCredentialResponse[] }>('/api/v1/auth/webauthn/credentials')
  }

  async function deleteWebAuthnCredential(id: number) {
    return api(`/api/v1/auth/webauthn/credentials/${id}`, { method: 'DELETE' })
  }

  async function updateWebAuthnCredential(id: number, body: UpdateWebAuthnCredentialRequest) {
    return api<{ data: WebAuthnCredentialResponse }>(`/api/v1/auth/webauthn/credentials/${id}`, {
      method: 'PATCH',
      body,
    })
  }

  async function beginWebAuthnRegister() {
    return api<{ data: WebAuthnRegisterBeginResponse }>('/api/v1/auth/webauthn/register/begin', {
      method: 'POST',
    })
  }

  async function completeWebAuthnRegister(body: WebAuthnRegisterCompleteRequest) {
    return api<{ data: MessageResponse }>('/api/v1/auth/webauthn/register/complete', {
      method: 'POST',
      body,
    })
  }

  async function beginWebAuthnLogin(email?: string, options?: { userInitiated?: boolean }) {
    return api<{ data: WebAuthnLoginBeginResponse }>('/api/v1/auth/webauthn/login/begin', {
      method: 'POST',
      query: email ? { email } : undefined,
      ...options,
    })
  }

  async function completeWebAuthnLogin(body: WebAuthnLoginCompleteRequest) {
    return api<{ data: TokenResponse }>('/api/v1/auth/webauthn/login/complete', {
      method: 'POST',
      body,
    })
  }

  /**
   * F18 提示モード追加保護: WebAuthn 再認証開始（設計書 §9.6 / POINT_CARD_009）。
   *
   * <p>認証済みユーザーが提示モード起動前に行う本人確認。サーバー側で 5 分 TTL の
   * チャレンジを記録し、完了 API で「再認証済みフラグ」を立てる。
   * email パラメータは取らず、認証済みセッションを対象にする。
   */
  async function beginWebAuthnReauthenticate(purpose: ReauthPurpose) {
    return api<{ data: WebAuthnReauthenticateBeginResponse }>(
      '/api/v1/auth/webauthn/reauthenticate-begin',
      { method: 'POST', body: { purpose } },
    )
  }

  /** パスキー登録・削除前の再認証手段を取得する（パスキー保有→PASSKEY / パスワード→PASSWORD 系 / いずれも無し→EMAIL_OTP）。 */
  async function getPasskeyManageReauthMethod(forRegistration = false) {
    return api<{ data: { method?: PasskeyManageReauthMethod } }>(
      '/api/v1/auth/webauthn/reauthenticate-method',
      forRegistration ? { query: { forRegistration: true } } : undefined,
    )
  }

  /** パスキー登録・削除前の再認証（パスワード／パスワード＋2FA 要素／メールOTP）。成功で PASSKEY_MANAGE のフラグが5分立つ。 */
  async function reauthenticateForPasskeyManage(body: PasskeyManageReauthRequest, forRegistration = false) {
    return api<{ data: WebAuthnReauthenticateCompleteResponse }>(
      '/api/v1/auth/webauthn/reauthenticate-factor',
      { method: 'POST', body, ...(forRegistration ? { query: { forRegistration: true } } : {}) },
    )
  }

  /** パスキー登録・削除前の再認証用メールOTP（REAUTH）を本人の登録アドレスへ送る（手段が EMAIL_OTP の利用者のみ）。 */
  async function sendPasskeyManageReauthEmailOtp(forRegistration = false) {
    return api<{ data: MfaEmailSendResponse }>('/api/v1/auth/webauthn/reauthenticate-email-otp', {
      method: 'POST', ...(forRegistration ? { query: { forRegistration: true } } : {}),
    })
  }

  /**
   * F18 提示モード追加保護: WebAuthn 再認証完了（設計書 §9.6 / POINT_CARD_009）。
   *
   * <p>サーバー側で署名検証を行い、成功時に 5 分間有効な「再認証済みフラグ」を立てる。
   * <strong>AT/RT は再発行されない</strong>（{@code completeWebAuthnLogin} とは別フロー）。
   */
  async function completeWebAuthnReauthenticate(body: WebAuthnReauthenticateCompleteRequest) {
    return api<{ data: WebAuthnReauthenticateCompleteResponse }>(
      '/api/v1/auth/webauthn/reauthenticate-complete',
      { method: 'POST', body },
    )
  }

  // === 2FA Setup Verify ===
  async function verifyTotpSetup(code: string) {
    return api<{ data: BackupCodesResponse }>('/api/v1/auth/2fa/verify', {
      method: 'POST',
      body: { totpCode: code },
    })
  }

  // === OAuth ===
  async function getGoogleAuthUrl() {
    return api<{ data: { authUrl: string } }>('/api/v1/auth/oauth/google/auth-url')
  }

  /**
   * OAuth ログイン。BE は認可コードを @RequestParam で受けるため、クエリで送る（本文では 400 になる）。
   * 応答は TokenResponse / MfaRequiredResponse / OAuthConflictResponse のいずれか（呼び出し側で分岐する）。
   */
  async function loginWithOAuth(provider: string, params: { code: string, state: string }) {
    return api<{ data: OAuthLoginResponse }>(`/api/v1/auth/oauth/${provider}`, {
      method: 'POST',
      query: { code: params.code, state: params.state },
    })
  }

  async function confirmOAuthLink(token: string) {
    return api(`/api/v1/auth/oauth/link/confirm?token=${encodeURIComponent(token)}`, {
      method: 'POST',
    })
  }

  // === Invite QR ===
  async function getInviteQrCode(token: string) {
    return api<Blob>(`/api/v1/invite/${token}/qr`)
  }

  // === Email Verification ===
  async function resendVerificationEmail(email: string) {
    // BE（ResendVerificationRequest）は body の email を読む。クエリでは 400 になる
    return api<{ data: MessageResponse }>('/api/v1/auth/verify-email/resend', {
      method: 'POST',
      body: { email },
    })
  }

  return {
    setup2fa,
    regenerateBackupCodes,
    requestMfaRecovery,
    confirmMfaRecovery,
    validateMfaLogin,
    sendLoginEmailOtp,
    getSessions,
    revokeSession,
    revokeAllSessions,
    getWebAuthnCredentials,
    deleteWebAuthnCredential,
    updateWebAuthnCredential,
    beginWebAuthnRegister,
    completeWebAuthnRegister,
    beginWebAuthnLogin,
    completeWebAuthnLogin,
    beginWebAuthnReauthenticate,
    completeWebAuthnReauthenticate,
    getPasskeyManageReauthMethod,
    reauthenticateForPasskeyManage,
    sendPasskeyManageReauthEmailOtp,
    verifyTotpSetup,
    getGoogleAuthUrl,
    loginWithOAuth,
    confirmOAuthLink,
    getInviteQrCode,
    resendVerificationEmail,
  }
}
