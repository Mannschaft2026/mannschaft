import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

type ScopeType = 'team' | 'organization'
interface PreparedMemberRefund {
  transactionId: string
  paymentId: number
  itemName: string
  recipientName: string
  scopeName: string
  amountMinor: number
  currency: string
  feeBearer: string
}

/** 会費返金の Stripe 実残額を確認し、同じ承認で元決済へ返す。 */
export function useMemberRefundApproval() {
  const api = useApi()
  const prepared = ref<PreparedMemberRefund | null>(null)
  const root = ref('')
  const recovering = ref(false)
  let revision = 0
  const passkeyAvailable = computed(() => import.meta.client === true && !!window.PublicKeyCredential && !!navigator.credentials)
  function transaction() {
    if (!prepared.value || !root.value) throw new Error('refund_not_prepared')
    return { transactionId: prepared.value.transactionId }
  }
  async function prepare(scope: ScopeType, scopeId: string, itemId: number, paymentId: number, recovery = false) {
    const current = ++revision
    const path = `/api/v1/${scope === 'team' ? 'teams' : 'organizations'}/${scopeId}/payment-items/${itemId}/payments/${paymentId}/refund`
    const response = await api<{ data: PreparedMemberRefund }>(`${path}/approvals/${recovery ? 'recovery/prepare' : 'prepare'}`, { method: 'POST', ...(recovery ? { body: {} } : {}) })
    if (response.data.paymentId !== paymentId || !response.data.transactionId || !response.data.currency
      || !Number.isSafeInteger(response.data.amountMinor) || response.data.amountMinor <= 0) throw new Error('invalid_refund_snapshot')
    if (current !== revision) return
    root.value = path
    recovering.value = recovery
    prepared.value = response.data
  }
  async function authenticatePasskey() {
    const current = revision
    const path = root.value
    const tx = transaction()
    const begin = (await api<{ data: { challenge: string, rpId: string, timeout: number, allowCredentials: string[] } }>(`${path}/approvals/passkey/begin`, { method: 'POST', body: tx })).data
    if (current !== revision) return false
    const credential = await navigator.credentials.get({ publicKey: {
      challenge: b64urlToBuf(begin.challenge), rpId: begin.rpId, timeout: begin.timeout,
      userVerification: 'required', allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
    } }) as PublicKeyCredential | null
    if (!credential || current !== revision) return false
    const assertion = credential.response as AuthenticatorAssertionResponse
    await api(`${path}/approvals/passkey/complete`, { method: 'POST', body: { ...tx, assertion: {
      credentialId: bufToB64url(credential.rawId), authenticatorData: bufToB64url(assertion.authenticatorData),
      clientDataJson: bufToB64url(assertion.clientDataJSON), signature: bufToB64url(assertion.signature),
      signCount: new DataView(assertion.authenticatorData).getUint32(33, false),
    } } })
    return current === revision
  }
  async function sendEmailCode() { await api(`${root.value}/approvals/email/send`, { method: 'POST', body: transaction() }) }
  async function authenticateEmail(code: string) {
    const current = revision
    await api(`${root.value}/approvals/email/verify`, { method: 'POST', body: { ...transaction(), code } })
    return current === revision
  }
  async function execute() {
    return api<{ data: { attemptId: string, status: string } }>(recovering.value ? `${root.value}/approvals/recovery/complete` : root.value, { method: 'POST', body: transaction() })
  }
  function clear() {
    revision++
    prepared.value = null
    root.value = ''
    recovering.value = false
  }
  return { prepared, passkeyAvailable, prepare, authenticatePasskey, sendEmailCode, authenticateEmail, execute, clear }
}
