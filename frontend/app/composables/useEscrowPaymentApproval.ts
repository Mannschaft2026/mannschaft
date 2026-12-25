import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

interface PreparedEscrow {
  transactionId: string
  escrowId: string
  amount: number
  currency: string
  faceAmount: number
  applicationFeeAmount: number
  payeeName: string
  listingTitle: string
}

/** 同じ承認とセッションで、同一 PaymentIntent の確認を続行する。 */
export function useEscrowPaymentApproval() {
  const api = useApi()
  const prepared = ref<PreparedEscrow | null>(null)
  const passkeyAvailable = computed(() => import.meta.client === true && !!window.PublicKeyCredential && !!navigator.credentials)
  function path(suffix: string) {
    if (!prepared.value) throw new Error('approval_not_prepared')
    return `/api/v1/payment/escrow/${prepared.value.escrowId}/approvals/${suffix}`
  }
  function transaction() {
    if (!prepared.value) throw new Error('approval_not_prepared')
    return { transactionId: prepared.value.transactionId }
  }
  async function prepare(escrowId: string) {
    const response = await api<{ data: PreparedEscrow }>(`/api/v1/payment/escrow/${escrowId}/approvals/prepare`, { method: 'POST' })
    if (response.data.escrowId !== escrowId || !response.data.transactionId || response.data.amount <= 0) throw new Error('invalid_approval')
    prepared.value = response.data
  }
  async function authenticatePasskey() {
    const tx = transaction()
    const response = await api<{ data: { challenge: string, rpId: string, timeout: number, allowCredentials: string[] } }>(path('passkey/begin'), { method: 'POST', body: tx })
    const begin = response.data
    const credential = await navigator.credentials.get({ publicKey: {
      challenge: b64urlToBuf(begin.challenge), rpId: begin.rpId, timeout: begin.timeout,
      userVerification: 'required', allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
    } }) as PublicKeyCredential | null
    if (!credential) return false
    const assertion = credential.response as AuthenticatorAssertionResponse
    await api(path('passkey/complete'), { method: 'POST', body: { ...tx, assertion: {
      credentialId: bufToB64url(credential.rawId), authenticatorData: bufToB64url(assertion.authenticatorData),
      clientDataJson: bufToB64url(assertion.clientDataJSON), signature: bufToB64url(assertion.signature),
      signCount: new DataView(assertion.authenticatorData).getUint32(33, false),
    } } })
    return true
  }
  async function sendEmailCode() { await api(path('email/send'), { method: 'POST', body: transaction() }) }
  async function authenticateEmail(code: string) {
    await api(path('email/verify'), { method: 'POST', body: { ...transaction(), code } })
    return true
  }
  async function paymentIntent() {
    return (await api<{ data: { clientSecret: string } }>(path('payment-intent'), { method: 'POST', body: transaction() })).data.clientSecret
  }
  return { prepared, passkeyAvailable, prepare, authenticatePasskey, sendEmailCode, authenticateEmail, paymentIntent }
}
