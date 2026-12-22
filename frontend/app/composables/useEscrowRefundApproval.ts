import { computed, ref } from 'vue'
import { useApi } from './useApi'
import type { MarketRefundRequest, MarketRefundResponse, FeeBearer, EscrowSourceKind } from '~/types/marketPayment'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

interface PreparedRefund {
  transactionId: string
  escrowId: string
  operation: 'REFUND' | 'CANCEL_AUTHORIZATION' | 'NO_OP' | 'REFUND_CONTINUE' | 'REFUND_RECOVERY'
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

function isRecovery(operation: PreparedRefund['operation']) {
  return operation === 'REFUND_CONTINUE' || operation === 'REFUND_RECOVERY'
}

function approvalPath(escrowId: string, suffix: string) {
  return `/api/v1/payment/escrow/${escrowId}/refund/approvals/${suffix}`
}

function hasRefundAmount(p: PreparedRefund) {
  return !!p.currency && Number.isSafeInteger(p.stripeRefundAmount) && (p.stripeRefundAmount ?? 0) > 0
}

/** 返金内容をサーバーで確定し、承認した同じ内容だけ送信する。 */
export function useEscrowRefundApproval() {
  const api = useApi()
  const prepared = ref<PreparedRefund | null>(null)
  const refund = ref<MarketRefundRequest | null>(null)
  const passkeyAvailable = computed(() => import.meta.client === true && !!window.PublicKeyCredential && !!navigator.credentials)
  let preparation = 0

  function approvalStep(suffix: string) {
    const quote = prepared.value
    if (!quote) throw new Error('refund_not_prepared')
    if (isRecovery(quote.operation)) {
      return { url: approvalPath(quote.escrowId, `recovery/${suffix}`), body: { transactionId: quote.transactionId } }
    }
    if (!refund.value) throw new Error('refund_not_prepared')
    return { url: approvalPath(quote.escrowId, suffix), body: { transactionId: quote.transactionId, refund: refund.value } }
  }

  async function prepare(escrowId: string, request: MarketRefundRequest) {
    const current = ++preparation
    const snapshot = { ...request }
    const response = await api<{ data: PreparedRefund }>(approvalPath(escrowId, 'prepare'), { method: 'POST', body: snapshot })
    if (current !== preparation) return
    if (response.data.escrowId !== escrowId || !response.data.transactionId
      || !['REFUND', 'CANCEL_AUTHORIZATION', 'NO_OP'].includes(response.data.operation)
      || response.data.feeBearer !== (snapshot.feeBearer ?? 'PAYER')) throw new Error('invalid_refund_snapshot')
    if (response.data.operation === 'REFUND' && !hasRefundAmount(response.data)) throw new Error('invalid_refund_amount')
    refund.value = snapshot
    prepared.value = response.data
  }

  async function prepareRecovery(escrowId: string) {
    const current = ++preparation
    prepared.value = null
    refund.value = null
    const { data } = await api<{ data: PreparedRefund }>(approvalPath(escrowId, 'recovery/prepare'), { method: 'POST' })
    if (current !== preparation) return
    if (data.escrowId !== escrowId || !data.transactionId || !isRecovery(data.operation)
      || !['PAYER', 'PAYEE'].includes(data.feeBearer) || !hasRefundAmount(data)
      || !Number.isSafeInteger(data.settlementAmount) || (data.settlementAmount ?? 0) <= 0) throw new Error('invalid_refund_snapshot')
    prepared.value = data
  }

  async function authenticatePasskey() {
    const current = preparation
    const beginStep = approvalStep('passkey/begin')
    const completeStep = approvalStep('passkey/complete')
    const response = await api<{ data: { challenge: string, rpId: string, timeout: number, allowCredentials: string[] } }>(
      beginStep.url, { method: 'POST', body: beginStep.body },
    )
    if (current !== preparation) return false
    const begin = response.data
    const credential = await navigator.credentials.get({ publicKey: {
      challenge: b64urlToBuf(begin.challenge), rpId: begin.rpId, timeout: begin.timeout,
      userVerification: 'required', allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
    } }) as PublicKeyCredential | null
    if (!credential || current !== preparation) return false
    const assertion = credential.response as AuthenticatorAssertionResponse
    await api(completeStep.url, { method: 'POST', body: { ...completeStep.body, assertion: {
      credentialId: bufToB64url(credential.rawId), authenticatorData: bufToB64url(assertion.authenticatorData),
      clientDataJson: bufToB64url(assertion.clientDataJSON), signature: bufToB64url(assertion.signature),
      signCount: new DataView(assertion.authenticatorData).getUint32(33, false),
    } } })
    return current === preparation
  }
  async function sendEmailCode() {
    const { url, body } = approvalStep('email/send')
    await api(url, { method: 'POST', body })
  }
  async function authenticateEmail(code: string) {
    const current = preparation
    const { url, body } = approvalStep('email/verify')
    await api(url, { method: 'POST', body: { ...body, code } })
    return current === preparation
  }
  async function execute() {
    const quote = prepared.value
    if (!quote) throw new Error('refund_not_prepared')
    if (isRecovery(quote.operation)) {
      const { url, body } = approvalStep('complete')
      return api<{ data: MarketRefundResponse }>(url, { method: 'POST', body })
    }
    if (!refund.value) throw new Error('refund_not_prepared')
    return api<{ data: MarketRefundResponse }>(`/api/v1/payment/escrow/${quote.escrowId}/refund`, {
      method: 'POST', body: { ...refund.value, transactionId: quote.transactionId },
    })
  }
  function clear() {
    preparation++
    prepared.value = null
    refund.value = null
  }
  return { prepared, passkeyAvailable, prepare, prepareRecovery, authenticatePasskey, sendEmailCode, authenticateEmail, execute, clear }
}
