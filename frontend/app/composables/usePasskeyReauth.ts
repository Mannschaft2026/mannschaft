import { useAuthApi } from './useAuthApi'
import type { ReauthPurpose } from './useAuthApi'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'
import { parseApiError } from '~/utils/apiError'

export type PasskeyReauthResult = 'ok' | 'cancelled' | 'uv_unavailable' | 'failed'

function extractSignCount(authenticatorData: ArrayBuffer): number {
  return new DataView(authenticatorData).getUint32(33, false)
}

function isUvUnsupported(error: unknown): boolean {
  return error instanceof DOMException && (error.name === 'ConstraintError' || error.name === 'NotSupportedError')
}

/** F18 提示モード向けの UV 必須 WebAuthn 再認証。 */
export function usePasskeyReauth() {
  const authApi = useAuthApi()

  async function reauthenticateWithPasskey(purpose: ReauthPurpose): Promise<PasskeyReauthResult> {
    if (typeof window === 'undefined' || !window.PublicKeyCredential || !navigator.credentials) return 'uv_unavailable'
    try {
      const begin = (await authApi.beginWebAuthnReauthenticate(purpose)).data
      const credential = await navigator.credentials.get({
        publicKey: {
          challenge: b64urlToBuf(begin.challenge),
          rpId: begin.rpId,
          timeout: begin.timeout,
          userVerification: 'required',
          allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
        },
      })
      if (!credential) return 'cancelled'
      const publicKeyCredential = credential as PublicKeyCredential
      const assertion = publicKeyCredential.response as AuthenticatorAssertionResponse
      await authApi.completeWebAuthnReauthenticate({
        credentialId: bufToB64url(publicKeyCredential.rawId),
        authenticatorData: bufToB64url(assertion.authenticatorData),
        clientDataJson: bufToB64url(assertion.clientDataJSON),
        signature: bufToB64url(assertion.signature),
        signCount: extractSignCount(assertion.authenticatorData),
      })
      return 'ok'
    } catch (error) {
      if (parseApiError(error).code === 'AUTH_024' || isUvUnsupported(error)) return 'uv_unavailable'
      if (error instanceof DOMException && error.name === 'NotAllowedError') return 'cancelled'
      return 'failed'
    }
  }

  return { reauthenticateWithPasskey }
}
