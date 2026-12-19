import type {
  PayableDuesResponse,
  BulkCheckoutRequest,
  BulkCheckoutResponse,
  ConnectCheckoutResponse,
} from '~/types/payment'

export interface BatchSelection { beneficiaryUserId: number; paymentItemId: number }
export interface BatchPreparedItem {
  itemId: number; itemName: string; beneficiaryUserId: number; beneficiaryName: string
  recipient: string; faceAmount: number; payerFee: number; amount: number; currency: string
}
export interface BatchPrepared { transactionId: string; items: BatchPreparedItem[]; amount: number; currency: string }
export interface BatchOpenLine { lineId: string; beneficiaryUserId: number; paymentItemId: number; memberPaymentId: number | null }
export interface BatchOpen { transactionId: string; lines: BatchOpenLine[] }

/**
 * F08.9 P2: 後見まとめ払い API の型付きラッパー。
 *
 * - 支払い可能な会費一覧: GET /api/v1/me/payable-dues
 * - まとめ決済チェックアウト: POST /api/v1/me/payable-dues/bulk-checkout
 *
 * BE は全レスポンスを ApiResponse（{ data: ... }）でラップする。
 */
export function usePayableDuesApi() {
  const api = useApi()

  /**
   * 認証ユーザー（保護者を含む）が支払い可能な会費一覧を取得する。
   * alreadyPaid=true の項目も含まれる（UI 側でグレーアウト表示）。
   */
  async function getPayableDues(): Promise<{ data: PayableDuesResponse }> {
    return api<{ data: PayableDuesResponse }>('/api/v1/me/payable-dues')
  }

  /**
   * 指定した受益者・会費項目をまとめてチェックアウトする。
   * 既払い・認可不足の項目は SKIPPED として結果に含まれる。
   */
  async function bulkCheckout(req: BulkCheckoutRequest): Promise<{ data: BulkCheckoutResponse }> {
    return api<{ data: BulkCheckoutResponse }>('/api/v1/me/payable-dues/bulk-checkout', {
      method: 'POST',
      body: req,
    })
  }

  async function prepareBatch(items: BatchSelection[]) {
    return api<{ data: BatchPrepared }>('/api/v1/me/payable-dues/batch/approvals/prepare', { method: 'POST', body: { items } })
  }
  async function batchApprovalStep<T>(step: string, body: Record<string, unknown>) {
    return api<{ data: T }>(`/api/v1/me/payable-dues/batch/approvals/${step}`, { method: 'POST', body })
  }
  async function openBatch(items: BatchSelection[], transactionId: string) {
    return api<{ data: BatchOpen }>('/api/v1/me/payable-dues/batch/checkout/open', {
      method: 'POST', body: { items, transactionId },
    })
  }
  async function checkoutBatchLine(items: BatchSelection[], transactionId: string, lineId: string) {
    return api<{ data: ConnectCheckoutResponse }>(`/api/v1/me/payable-dues/batch/checkout/lines/${lineId}`, {
      method: 'POST', body: { items, transactionId },
    })
  }
  return { getPayableDues, bulkCheckout, prepareBatch, batchApprovalStep, openBatch, checkoutBatchLine }
}
