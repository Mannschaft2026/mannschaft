import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

interface PasskeyChallenge {
  challenge: string
  rpId: string
  timeout: number
  allowCredentials: string[]
}

/** 業務別の承認APIに同じパスキーと登録済みメールの確認を適用する。 */
export function usePaymentApprovalChallenges<T extends object>(
  approvalBase: string | (() => string),
  payload: () => T,
  approvalField: 'approvalId' | 'transactionId' = 'approvalId',
) {
  const api = useApi()
  const passkeyAvailable = computed(() => import.meta.client === true && !!window.PublicKeyCredential && !!navigator.credentials)
  const url = (operation: string) => `${typeof approvalBase === 'function' ? approvalBase() : approvalBase}/${operation}`

  function prepare<Prepared extends { approvalId: string } | { transactionId: string }>() {
    return api<{ data: Prepared }>(url('prepare'), { method: 'POST', body: payload() })
  }

  async function passkey(approvalId: string) {
    const request = { ...payload(), [approvalField]: approvalId }
    const beginUrl = url('passkey/begin')
    const completeUrl = url('passkey/complete')
    const { data } = await api<{ data: PasskeyChallenge }>(beginUrl, { method: 'POST', body: request })
    const credential = await navigator.credentials.get({
      publicKey: {
        challenge: b64urlToBuf(data.challenge),
        rpId: data.rpId,
        timeout: data.timeout,
        userVerification: 'required',
        allowCredentials: data.allowCredentials.map(id => ({ type: 'public-key', id: b64urlToBuf(id) })),
      },
    }) as PublicKeyCredential | null
    if (!credential) return false
    const result = credential.response as AuthenticatorAssertionResponse
    await api(completeUrl, {
      method: 'POST',
      body: {
        ...request,
        assertion: {
          credentialId: bufToB64url(credential.rawId),
          authenticatorData: bufToB64url(result.authenticatorData),
          clientDataJson: bufToB64url(result.clientDataJSON),
          signature: bufToB64url(result.signature),
          signCount: new DataView(result.authenticatorData).getUint32(33, false),
        },
      },
    })
    return true
  }

  async function sendEmail(approvalId: string) {
    await api(url('email/send'), { method: 'POST', body: { ...payload(), [approvalField]: approvalId } })
  }

  async function verifyEmail(approvalId: string, code: string) {
    await api(url('email/verify'), { method: 'POST', body: { ...payload(), [approvalField]: approvalId, code } })
    return true
  }

  return { passkeyAvailable, prepare, passkey, sendEmail, verifyEmail }
}
