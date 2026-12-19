import type { MarketRefundRequest, MarketRefundResponse, FeeBearer, EscrowSourceKind } from '~/types/marketPayment'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

interface PreparedRefund {
  transactionId: string
  escrowId: string
  operation: 'REFUND' | 'CANCEL_AUTHORIZATION' | 'NO_OP'
  currency: string | null
  feeBearer: FeeBearer
  settlementAmount: number | null
  stripeRefundAmount: number | null
  residualBefore: number | null
  payerName: string
  payeeName: string
  sourceKind: EscrowSourceKind
  sourceId: number
  sourceParticipantId: number | null
}

/** 返金内容をサーバーで確定し、承認した同じ内容だけ送信する。 */
export function useEscrowRefundApproval() {
  const api = useApi()
  const prepared = ref<PreparedRefund | null>(null)
  const refund = ref<MarketRefundRequest | null>(null)
  const passkeyAvailable = computed(() => import.meta.client && !!window.PublicKeyCredential && !!navigator.credentials)
  function path(suffix: string) {
    if (!prepared.value) throw new Error('refund_not_prepared')
    return `/api/v1/payment/escrow/${prepared.value.escrowId}/refund/approvals/${suffix}`
  }
  function transaction() {
    if (!prepared.value || !refund.value) throw new Error('refund_not_prepared')
    return { transactionId: prepared.value.transactionId, refund: refund.value }
  }
  async function prepare(escrowId: string, request: MarketRefundRequest) {
    const snapshot = { ...request }
    const response = await api<{ data: PreparedRefund }>(`/api/v1/payment/escrow/${escrowId}/refund/approvals/prepare`, { method: 'POST', body: snapshot })
    if (response.data.escrowId !== escrowId || !response.data.transactionId
      || !['REFUND', 'CANCEL_AUTHORIZATION', 'NO_OP'].includes(response.data.operation)
      || response.data.feeBearer !== (snapshot.feeBearer ?? 'PAYER')) throw new Error('invalid_refund_snapshot')
    if (response.data.operation === 'REFUND' && (!response.data.currency
      || !Number.isSafeInteger(response.data.stripeRefundAmount) || (response.data.stripeRefundAmount ?? 0) <= 0)) throw new Error('invalid_refund_amount')
    refund.value = snapshot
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
  async function execute() {
    if (!prepared.value || !refund.value) throw new Error('refund_not_prepared')
    return api<{ data: MarketRefundResponse }>(`/api/v1/payment/escrow/${prepared.value.escrowId}/refund`, {
      method: 'POST', body: { ...refund.value, transactionId: prepared.value.transactionId },
    })
  }
  function clear() { prepared.value = null; refund.value = null }
  return { prepared, passkeyAvailable, prepare, authenticatePasskey, sendEmailCode, authenticateEmail, execute, clear }
}
