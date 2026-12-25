import type {
  PaymentItemResponse,
  MemberPaymentResponse,
  CheckoutSessionResponse,
  ConnectCheckoutResponse,
  ConnectCheckoutStatusResponse,
  PaymentSummaryResponse,
  MyPaymentListResponse,
  MemberPaymentReceiptResponse,
  FeeStatementResponse,
  BulkPaymentResponse,
  BeneficiarySettingResponse,
} from '~/types/payment'
import type { PagedResponse } from '~/types/api'

export function usePaymentApi() {
  const api = useApi()

  function base(scopeType: 'team' | 'organization', scopeId: string) {
    return scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
  }

  // === Payment Items ===
  async function getPaymentItems(scopeType: 'team' | 'organization', scopeId: string) {
    return api<{ data: PaymentItemResponse[] }>(`${base(scopeType, scopeId)}/payment-items`)
  }
  async function createPaymentItem(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: Record<string, unknown>,
  ) {
    return api<{ data: PaymentItemResponse }>(`${base(scopeType, scopeId)}/payment-items`, {
      method: 'POST',
      body,
    })
  }
  async function updatePaymentItem(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
    body: Record<string, unknown>,
  ) {
    return api(`${base(scopeType, scopeId)}/payment-items/${itemId}`, { method: 'PATCH', body })
  }
  async function deletePaymentItem(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
  ) {
    return api(`${base(scopeType, scopeId)}/payment-items/${itemId}`, { method: 'DELETE' })
  }

  // === Member Payments ===
  async function getMemberPayments(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
  ) {
    return api<{ data: MemberPaymentResponse[] }>(
      `${base(scopeType, scopeId)}/payment-items/${itemId}/payments`,
    )
  }
  async function recordManualPayment(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
    body: Record<string, unknown>,
  ) {
    return api(`${base(scopeType, scopeId)}/payment-items/${itemId}/payments`, {
      method: 'POST',
      body,
    })
  }
  async function bulkRecordPayment(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
    payments: Array<Record<string, unknown>>,
  ) {
    return api<{ data: BulkPaymentResponse }>(
      `${base(scopeType, scopeId)}/payment-items/${itemId}/payments/bulk`,
      {
        method: 'POST',
        body: { payments },
      },
    )
  }
  async function cancelPayment(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
    paymentId: number,
  ) {
    return api(`${base(scopeType, scopeId)}/payment-items/${itemId}/payments/${paymentId}`, {
      method: 'DELETE',
    })
  }
  async function sendReminder(scopeType: 'team' | 'organization', scopeId: string, itemId: number) {
    return api(`${base(scopeType, scopeId)}/payment-items/${itemId}/remind`, { method: 'POST' })
  }

  // === Summary ===
  async function getPaymentSummary(scopeType: 'team' | 'organization', scopeId: string) {
    return api<{ data: PaymentSummaryResponse }>(`${base(scopeType, scopeId)}/payment-summary`)
  }

  // === Stripe Checkout ===
  async function createCheckoutSession(itemId: number) {
    return api<{ data: CheckoutSessionResponse }>(`/api/v1/payment-items/${itemId}/checkout`, {
      method: 'POST',
    })
  }

  async function createConnectCheckout(
    itemId: number,
    beneficiaryUserId: number,
    idempotencyKey: string,
    approvalId?: string,
  ) {
    return api<{ data: ConnectCheckoutResponse }>(`/api/v1/payment-items/${itemId}/checkout`, {
      method: 'POST',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: { beneficiaryUserId, approvalId },
    })
  }

  async function prepareCheckoutApproval(itemId: number, beneficiaryUserId: number) {
    return api<{ data: { transactionId: string; itemId: number; itemName: string; beneficiaryUserId: number;
      beneficiaryName: string; recipient: string; faceAmount: number; payerFee: number; amount: number; currency: string } }>(
      `/api/v1/payment-items/${itemId}/checkout/approvals/prepare`, { method: 'POST', body: { beneficiaryUserId } })
  }
  async function checkoutApprovalStep<T>(itemId: number, step: string, body: Record<string, unknown>) {
    return api<{ data: T }>(`/api/v1/payment-items/${itemId}/checkout/approvals/${step}`, { method: 'POST', body })
  }

  async function getConnectCheckoutStatus(itemId: number, memberPaymentId: number) {
    return api<{ data: ConnectCheckoutStatusResponse }>(
      `/api/v1/payment-items/${itemId}/checkout/${memberPaymentId}`,
    )
  }

  /**
   * F08.9 P6 / Issue #2657: 支払い項目を ID で取得する（TERM 型の有効期間表示等に使用）。
   * BE エンドポイント: GET /api/v1/payment-items/{itemId}（PaymentCheckoutController#getPaymentItem）
   */
  async function getPaymentItemById(itemId: number) {
    return api<{ data: PaymentItemResponse }>(`/api/v1/payment-items/${itemId}`)
  }

  // === Update Payment ===
  async function updatePayment(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
    paymentId: number,
    body: Record<string, unknown>,
  ) {
    return api(`${base(scopeType, scopeId)}/payment-items/${itemId}/payments/${paymentId}`, {
      method: 'PATCH',
      body,
    })
  }

  // === My Payments ===
  async function getMyPayments() {
    return api<PagedResponse<MyPaymentListResponse>>('/api/v1/me/payments')
  }

  async function getMySubscriptions() {
    return api<{ data: Record<string, unknown>[] }>('/api/v1/me/subscriptions')
  }

  async function getPaymentRequirements() {
    return api<{ data: Record<string, unknown>[] }>('/api/v1/me/payment-requirements')
  }

  // === Export ===
  async function exportPayments(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
  ) {
    return api(
      `${base(scopeType, scopeId)}/payment-items/${itemId}/payments/export`,
      {
        responseType: 'blob' as const,
      },
    ) as Promise<Blob>
  }

  // === Refund ===
  async function refundPayment(
    scopeType: 'team' | 'organization',
    scopeId: string,
    itemId: number,
    paymentId: number,
    transactionId: string,
  ) {
    return api<{ data: { attemptId: string, status: string } }>(
      `${base(scopeType, scopeId)}/payment-items/${itemId}/payments/${paymentId}/refund`,
      { method: 'POST', body: { transactionId } },
    )
  }

  // === Receipt ===
  /**
   * F08.9 P8: 領収書取得。
   * BE: GET /api/v1/member-payments/{memberPaymentId}/receipt
   */
  async function getReceipt(memberPaymentId: number) {
    return api<{ data: MemberPaymentReceiptResponse }>(`/api/v1/member-payments/${memberPaymentId}/receipt`)
  }

  // === Fee Statements ===
  /**
   * F08.9 P8: チーム月次手数料明細を取得する。
   * BE: GET /api/v1/teams/{teamId}/fee-statements?period=YYYY-MM
   */
  async function getFeeStatement(teamId: number, period: string) {
    return api<{ data: FeeStatementResponse }>(`/api/v1/teams/${teamId}/fee-statements`, {
      query: { period },
    })
  }

  async function exportFeeStatementPdf(teamId: number, period: string) {
    return api(`/api/v1/teams/${teamId}/fee-statements/pdf`, {
      query: { period }, responseType: 'blob' as const,
    }) as Promise<Blob>
  }

  // === Subscriptions ===
  async function cancelSubscription(itemId: number, subscriptionId: number) {
    return api(`/api/v1/payment-items/${itemId}/subscriptions/${subscriptionId}`, {
      method: 'DELETE',
    })
  }

  async function resumeSubscription(itemId: number, subscriptionId: number) {
    return api(`/api/v1/payment-items/${itemId}/subscriptions/${subscriptionId}/resume`, {
      method: 'PATCH',
    })
  }

  // === Beneficiary Setting (AC-S8) ===
  /**
   * F08.9 AC-S8: 受益者を会員のみに限定する設定を取得する。
   * BE: GET /api/v1/teams/{id}/payment-beneficiary-setting
   *     GET /api/v1/organizations/{id}/payment-beneficiary-setting
   */
  async function getBeneficiarySetting(scopeType: 'team' | 'organization', scopeId: string) {
    return api<{ data: BeneficiarySettingResponse }>(`${base(scopeType, scopeId)}/payment-beneficiary-setting`)
  }

  /**
   * F08.9 AC-S8: 受益者を会員のみに限定する設定を更新する。
   * BE: PUT /api/v1/teams/{id}/payment-beneficiary-setting
   *     PUT /api/v1/organizations/{id}/payment-beneficiary-setting
   * @param beneficiaryMemberOnly true=会員のみ（応援者除外）/ false=応援者も含める
   */
  async function updateBeneficiarySetting(
    scopeType: 'team' | 'organization',
    scopeId: string,
    beneficiaryMemberOnly: boolean,
  ) {
    return api(`${base(scopeType, scopeId)}/payment-beneficiary-setting`, {
      method: 'PUT',
      body: { beneficiaryMemberOnly },
    })
  }

  return {
    getPaymentItems,
    createPaymentItem,
    updatePaymentItem,
    deletePaymentItem,
    getMemberPayments,
    recordManualPayment,
    bulkRecordPayment,
    cancelPayment,
    sendReminder,
    getPaymentSummary,
    createCheckoutSession,
    createConnectCheckout,
    prepareCheckoutApproval,
    checkoutApprovalStep,
    getConnectCheckoutStatus,
    getPaymentItemById,
    getMyPayments,
    getMySubscriptions,
    getPaymentRequirements,
    updatePayment,
    exportPayments,
    refundPayment,
    cancelSubscription,
    resumeSubscription,
    getReceipt,
    getFeeStatement,
    exportFeeStatementPdf,
    getBeneficiarySetting,
    updateBeneficiarySetting,
  }
}
