// === 2FA ===
export interface TotpSetupResponse {
  secret: string
  qrCodeUrl: string
}

export interface BackupCodesResponse {
  backupCodes: string[]
}

/** MFA 要求レスポンス（BE MfaRequiredResponse。旧 BE 応答では方式情報が欠落しうる）。 */
export interface MfaChallengePayload {
  mfaRequired?: boolean
  mfaSessionToken?: string | null
  primaryMethod?: 'TOTP' | 'EMAIL' | 'BACKUP_CODE' | null
  availableMethods?: Array<'TOTP' | 'EMAIL' | 'BACKUP_CODE'> | null
}

/** OAuth 連携競合レスポンス（BE OAuthConflictResponse。連携確認メール送信済み）。 */
export interface OAuthConflictPayload {
  message: string
  email: string
  provider: string
}

export interface TokenResponse {
  accessToken: string
  refreshToken: string
  tokenType: string
  expiresIn: number
}

/** OAuth ログインの応答三択: トークン発行 / MFA 要求（2FA 有効） / 連携競合（メール一致の既存アカウント）。 */
export type OAuthLoginResponse = TokenResponse | MfaChallengePayload | OAuthConflictPayload

// === Sessions ===
export interface AuthSessionResponse {
  id: number
  ipAddress: string
  userAgent: string
  lastActivityAt: string
  createdAt: string
  current: boolean
}

// === WebAuthn ===
export interface WebAuthnCredentialResponse {
  id: number
  credentialId: string
  deviceName: string
  aaguid: string
  lastUsedAt: string | null
  createdAt: string
}

export interface WebAuthnRegisterBeginResponse {
  challenge: string
  rpId: string
  rpName: string
  userId: number
  userDisplayName: string
}

export interface WebAuthnRegisterCompleteRequest {
  credentialId: string
  attestationObject: string
  clientDataJson: string
  publicKey: string
  deviceName?: string
  aaguid?: string
}

export interface WebAuthnLoginBeginResponse {
  challenge: string
  rpId: string
  allowCredentials: string[]
  timeout: number
}

export interface WebAuthnLoginCompleteRequest {
  credentialId: string
  authenticatorData: string
  clientDataJson: string
  signature: string
  signCount: number
  loginChallenge?: string
  userHandle?: string
}

export interface UpdateWebAuthnCredentialRequest {
  deviceName: string
}

// === F18 WebAuthn 再認証（提示モード追加保護 / POINT_CARD_009） ===

/**
 * WebAuthn 再認証開始レスポンス（F18 設計書 §9.6）。
 * 既存の {@link WebAuthnLoginBeginResponse} と異なり、認証済みユーザーを対象にし、
 * 完了側で AT/RT を返さない。
 */
export interface WebAuthnReauthenticateBeginResponse {
  challenge: string
  rpId: string
  allowCredentials: string[]
  userId: number
  timeout: number
}

/**
 * WebAuthn 再認証完了リクエスト（F18 設計書 §9.6）。
 */
export interface WebAuthnReauthenticateCompleteRequest {
  credentialId: string
  authenticatorData: string
  clientDataJson: string
  signature: string
  signCount: number
}

/**
 * WebAuthn 再認証完了レスポンス。AT/RT は含まれず、5 分有効な再認証フラグの期限のみ返す。
 */
export interface WebAuthnReauthenticateCompleteResponse {
  verifiedUntil: string
}

// === OAuth ===
export interface OAuthLinkConfirmRequest {
  token: string
}

// === MessageResponse ===
export interface MessageResponse {
  message: string
}
