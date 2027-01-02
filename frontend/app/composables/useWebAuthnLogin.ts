import { AUTOMATIC_WRITE } from '~/utils/maintenance'
import { useAuthApi } from './useAuthApi'
import type { TokenResponse, WebAuthnLoginBeginResponse } from '~/types/auth'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

/** 未対応と未登録をAPI/署名失敗から区別する。 */
export class PasskeyLoginError extends Error {
  constructor(public readonly reason: 'unsupported' | 'unregistered') {
    super(reason)
  }
}

export function useWebAuthnLogin() {
  const { beginWebAuthnLogin, completeWebAuthnLogin } = useAuthApi()

  let prepared: { data: WebAuthnLoginBeginResponse; expiresAt: number } | undefined
  let preparing: Promise<WebAuthnLoginBeginResponse> | undefined

  function supported(): boolean {
    return typeof window !== 'undefined' && window.isSecureContext
      && Boolean(window.PublicKeyCredential && navigator.credentials?.get)
  }

  function prepareDiscoverableLogin(options?: typeof AUTOMATIC_WRITE): Promise<WebAuthnLoginBeginResponse> {
    if (preparing) return preparing
    const startedAt = Date.now()
    preparing = beginWebAuthnLogin(undefined, options)
      .then(({ data }) => {
        prepared = { data, expiresAt: startedAt + data.timeout }
        return data
      })
      .finally(() => { preparing = undefined })
    return preparing
  }

  function prefetchPasskeyLogin(): void {
    if (!supported() || prepared) return
    void prepareDiscoverableLogin(AUTOMATIC_WRITE).catch(() => {
      // ボタンを押したときにもう一度取得し、その失敗はログイン画面に表示する。
      if (import.meta.dev) console.warn('[passkey-login] challenge prefetch failed')
    })
  }

  async function beginEmailLogin(email: string): Promise<WebAuthnLoginBeginResponse> {
    // 未登録の案内はbeginの応答だけで判定し、署名検証失敗と混同しない。
    const { data } = await beginWebAuthnLogin(email).catch((error: unknown) => {
      const code = (error as { data?: { error?: { code?: string } } })?.data?.error?.code
      if (code === 'AUTH_015' || code === 'AUTH_024') throw new PasskeyLoginError('unregistered')
      throw error
    })
    if (data.allowCredentials.length === 0) throw new PasskeyLoginError('unregistered')
    return data
  }

  async function loginWithPasskey(email?: string): Promise<TokenResponse | null> {
    if (!supported()) throw new PasskeyLoginError('unsupported')
    const discoverable = !email
    let begin: WebAuthnLoginBeginResponse
    if (email) {
      begin = await beginEmailLogin(email)
    } else if (prepared && prepared.expiresAt > Date.now()) {
      // Safariのユーザー操作を保持するため、準備済みなら通信を待たず認証器を呼ぶ。
      begin = prepared.data
    } else {
      begin = await prepareDiscoverableLogin()
    }
    let credential: Credential | null
    try {
      credential = await navigator.credentials.get({ publicKey: {
        challenge: b64urlToBuf(begin.challenge),
        rpId: begin.rpId,
        timeout: begin.timeout,
        userVerification: 'required',
        ...(discoverable ? {} : { allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key', id: b64urlToBuf(id) })) }),
      } })
    } catch (error: unknown) {
      // 認証器のキャンセル・タイムアウトは再試行可能な通常の操作として扱う。
      if (error instanceof DOMException && (error.name === 'NotAllowedError' || error.name === 'AbortError')) return null
      throw error
    }
    if (!credential) return null
    if (!(credential instanceof PublicKeyCredential)) throw new Error('Invalid credential response')
    const response = credential.response as AuthenticatorAssertionResponse
    if (discoverable) {
      prepared = undefined
      if (!response.userHandle) throw new PasskeyLoginError('unregistered')
    }
    const { data: tokens } = await completeWebAuthnLogin({
      credentialId: bufToB64url(credential.rawId),
      authenticatorData: bufToB64url(response.authenticatorData),
      clientDataJson: bufToB64url(response.clientDataJSON),
      signature: bufToB64url(response.signature),
      signCount: new DataView(response.authenticatorData).getUint32(33, false),
      ...(discoverable && response.userHandle ? {
        loginChallenge: begin.challenge, userHandle: bufToB64url(response.userHandle),
      } : {}),
    })
    return tokens
  }

  return { loginWithPasskey, prefetchPasskeyLogin }
}
