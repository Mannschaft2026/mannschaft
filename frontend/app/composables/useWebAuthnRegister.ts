import { ref } from 'vue'
import { useAuthApi } from './useAuthApi'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'
import { parseApiError } from '~/utils/apiError'

const REGISTRATION_CHALLENGE_TTL_MS = 5 * 60 * 1000
export const PASSKEY_REGISTRATION_INTERRUPTED = 'settings.security.webauthn.register_interrupted'

/**
 * パスキー（WebAuthn）登録フロー composable。
 *
 * 1. BE の /register/begin で challenge を取得
 * 2. navigator.credentials.create() で認証器に署名させる
 * 3. BE の /register/complete に送信して登録完了
 *
 * 登録は事前に用途 PASSKEY_MANAGE の再認証（5分以内・同一セッション）が必要で、無いと BE が 403 AUTH_087 を返す。
 * authenticatorSelection.userVerification は 'required'（UV 無しの attestation は BE が拒否する）。
 */
export function useWebAuthnRegister() {
  const { beginWebAuthnRegister, completeWebAuthnRegister } = useAuthApi()
  const isRegistering = ref(false)
  /** 直近の失敗を表す i18n キー（表示は呼び出し側が t() で行う）。 */
  const error = ref<string | null>(null)
  /** 直近の失敗の BE エラーコード（AUTH_087=再認証が必要・期限切れ等）。呼び出し側が再認証へ誘導する。 */
  const errorCode = ref<string | null>(null)

  const createdOnDevice = ref(false)
  let prepared: { options: PublicKeyCredentialCreationOptions; expiresAt: number } | null = null

  function setRegistrationError(e: unknown): void {
    errorCode.value = parseApiError(e).code ?? null
    error.value = 'settings.security.webauthn.register_error'
  }

  /** 本人確認後に先読みし、登録ボタンから認証器を同期的に呼べるようにする。 */
  async function prepareRegistration(): Promise<boolean> {
    if (isRegistering.value) return false
    prepared = null
    error.value = null
    errorCode.value = null
    createdOnDevice.value = false
    if (typeof window === 'undefined' || !window.PublicKeyCredential) {
      error.value = 'settings.security.webauthn.register_unsupported'
      return false
    }
    isRegistering.value = true
    const expiresAt = Date.now() + REGISTRATION_CHALLENGE_TTL_MS
    try {
      const beginData = (await beginWebAuthnRegister()).data
      const challenge = b64urlToBuf(beginData.challenge)
      const publicKeyOptions: PublicKeyCredentialCreationOptions = {
        challenge,
        rp: { id: beginData.rpId, name: beginData.rpName },
        user: {
          // userId は number（BE の Long 相当）。WebAuthn spec では BufferSource が必要なので
          // 8 バイトリトルエンディアンの ArrayBuffer に変換する。
          id: numberToArrayBuffer(beginData.userId),
          name: beginData.userDisplayName,
          displayName: beginData.userDisplayName,
        },
        pubKeyCredParams: [
          { alg: -7, type: 'public-key' }, // ES256
          { alg: -257, type: 'public-key' }, // RS256
        ],
        authenticatorSelection: {
          userVerification: 'required',
          residentKey: 'preferred',
        },
        timeout: 60000,
        attestation: 'none',
      }

      prepared = { options: publicKeyOptions, expiresAt }
      return true
    } catch (e: unknown) {
      setRegistrationError(e)
      return false
    } finally {
      isRegistering.value = false
    }
  }

  /** 登録ボタン押下から、通信を挟まず認証器を開く。 */
  async function registerPasskey(deviceName?: string): Promise<boolean> {
    if (isRegistering.value) return false
    error.value = null
    errorCode.value = null
    createdOnDevice.value = false
    if (!prepared || Date.now() >= prepared.expiresAt) {
      prepared = null
      errorCode.value = 'AUTH_087'
      return false
    }
    isRegistering.value = true
    try {
      let credential: Credential | null
      try {
        credential = await navigator.credentials.create({ publicKey: prepared.options })
      } catch (e: unknown) {
        if (e instanceof DOMException && (e.name === 'NotAllowedError' || e.name === 'AbortError')) {
          // 完了APIを呼んでいないため、次の明示操作で同じチャレンジを使える。
          error.value = PASSKEY_REGISTRATION_INTERRUPTED
          return false
        }
        throw e
      }
      if (!credential || !(credential instanceof PublicKeyCredential)) {
        throw new Error('Invalid authenticator response')
      }

      createdOnDevice.value = true
      prepared = null
      const response = credential.response as AuthenticatorAttestationResponse

      // 4. completeWebAuthnRegister
      await completeWebAuthnRegister({
        credentialId: bufToB64url(credential.rawId),
        attestationObject: bufToB64url(response.attestationObject),
        clientDataJson: bufToB64url(response.clientDataJSON),
        publicKey: bufToB64url(
          response.getPublicKey ? (response.getPublicKey() ?? new ArrayBuffer(0)) : new ArrayBuffer(0),
        ),
        deviceName: deviceName || undefined,
      })

      return true
    } catch (e: unknown) {
      prepared = null
      setRegistrationError(e)
      return false
    } finally {
      isRegistering.value = false
    }
  }

  return { prepareRegistration, registerPasskey, isRegistering, error, errorCode, createdOnDevice }
}

/**
 * number（userId）を 8 バイトリトルエンディアンの ArrayBuffer に変換する。
 * WebAuthn の user.id は BufferSource（ArrayBuffer | ArrayBufferView）が必要なため使用する。
 */
function numberToArrayBuffer(n: number): ArrayBuffer {
  const arrayBuffer = new ArrayBuffer(8)
  const buf = new Uint8Array(arrayBuffer)
  let val = n
  for (let i = 0; i < 8; i++) {
    buf[i] = val & 0xff
    val = Math.floor(val / 256)
  }
  return arrayBuffer
}
