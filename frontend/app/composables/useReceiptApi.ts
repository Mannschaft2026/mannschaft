import type {
  ReceiptResponse,
  ReceiptSummary,
  ReceiptIssuerSettings,
  ReceiptPreset,
  MyReceiptResponse,
  IssueReceiptRequest,
} from '~/types/receipt'
import type { components } from '~/types/generated'

/** OpenAPI 生成型を正本にする。再発行 API は発行結果ではなくこのプレビューを返す。 */
export type ReceiptPreviewResponse = components['schemas']['ReceiptPreviewResponse']

/** BE ReceiptAdminController / ReceiptSettingsController が受け付けるスコープ種別。 */
export type ReceiptScopeType = 'TEAM' | 'ORGANIZATION'

/** 領収書一覧のページング引数。BE は 0 起点の page と size を受ける。 */
export interface ReceiptListParams {
  page?: number
  size?: number
  recipient_name?: string
  issued_from?: string
  issued_to?: string
  amount_min?: number
  amount_max?: number
  is_voided?: boolean
}

/** BE PagedResponse の meta 部。 */
export interface ReceiptPageMeta {
  total: number
  page: number
  size: number
  totalPages: number
}

/** BE PagedResponse の実体（data + meta）。 */
export interface PagedReceiptResponse {
  data: ReceiptSummary[]
  meta: ReceiptPageMeta
}

/** マイページ領収書一覧（BE PagedResponse<MyReceiptResponse>）。 */
export interface PagedMyReceiptResponse {
  data: MyReceiptResponse[]
  meta: ReceiptPageMeta
}

export function useReceiptApi() {
  const api = useApi()

  function buildQuery(params?: Record<string, unknown>): string {
    const q = new URLSearchParams()
    if (params)
      for (const [k, v] of Object.entries(params)) {
        if (v !== undefined && v !== null) q.set(k, String(v))
      }
    return q.toString()
  }

  // === Admin Receipts ===
  // BE `ReceiptAdminController` は admin 系のほぼ全エンドポイントで
  // `@RequestParam String scopeType` / `@RequestParam Long scopeId` を必須として要求する。
  // 送らないと Spring が 400 を返して画面が全く動かないため、
  // `=== Settings ===` 節と同じく第1・第2引数でスコープを受け取る（F08.4 AC-7）。
  async function getReceipts(
    scopeType: ReceiptScopeType,
    scopeId: number,
    params?: ReceiptListParams,
  ) {
    // BE は page を 0 起点の `page`、件数を `size` で受ける（`per_page` ではない）。
    const qs = buildQuery({ scopeType, scopeId, ...params })
    return api<PagedReceiptResponse>(`/api/v1/admin/receipts?${qs}`)
  }

  async function getReceipt(
    scopeType: ReceiptScopeType,
    scopeId: number,
    receiptId: number,
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptResponse }>(`/api/v1/admin/receipts/${receiptId}?${qs}`)
  }

  // BE `CreateReceiptRequest` は金額を `amount` で受ける（`totalAmount` ではない）。
  // 名前違いを送っても BE は 400 を返さず金額 null の領収書を作ってしまうため、
  // ここで型を固定して再発を防ぐ（CMP-260907-0915）。
  async function issueReceipt(
    scopeType: ReceiptScopeType,
    scopeId: number,
    body: IssueReceiptRequest,
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptResponse }>(`/api/v1/admin/receipts?${qs}`, { method: 'POST', body })
  }

  async function getRecipientDefaults(scopeType: ReceiptScopeType, scopeId: number, recipientUserId: number) {
    const qs = buildQuery({ scopeType, scopeId, recipientUserId })
    return api<{ data: { recipientName: string; recipientPostalCode: string | null; recipientAddress: string | null } }>(`/api/v1/admin/receipts/recipient-defaults?${qs}`)
  }

  async function issueManualReceipt(scopeType: ReceiptScopeType, scopeId: number, body: {
    requestId: string; recipientUserId: number; recipientName?: string; recipientPostalCode?: string; recipientAddress?: string; description?: string; amount: number
  }) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptResponse }>(`/api/v1/admin/receipts/manual-issue?${qs}`, { method: 'POST', body })
  }

  async function bulkIssueReceipts(
    scopeType: ReceiptScopeType,
    scopeId: number,
    body: Record<string, unknown>,
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api(`/api/v1/admin/receipts/bulk?${qs}`, { method: 'POST', body })
  }

  // プレビューも発行と同じ `CreateReceiptRequest` を受ける。
  async function previewReceipt(
    scopeType: ReceiptScopeType,
    scopeId: number,
    body: IssueReceiptRequest,
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api(`/api/v1/admin/receipts/preview?${qs}`, { method: 'POST', body })
  }

  async function approveReceipt(
    scopeType: ReceiptScopeType,
    scopeId: number,
    receiptId: number,
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptResponse }>(`/api/v1/admin/receipts/${receiptId}/approve?${qs}`, {
      method: 'PATCH',
    })
  }

  // BE `VoidReceiptRequest.reason` は `@NotBlank`。本文なしで叩くと 400 になるため必須引数にする。
  async function voidReceipt(
    scopeType: ReceiptScopeType,
    scopeId: number,
    receiptId: number,
    body: { reason: string },
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptResponse }>(`/api/v1/admin/receipts/${receiptId}/void?${qs}`, {
      method: 'POST',
      body,
    })
  }

  async function bulkVoidReceipts(
    scopeType: ReceiptScopeType,
    scopeId: number,
    body: Record<string, unknown>,
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api(`/api/v1/admin/receipts/bulk-void?${qs}`, { method: 'POST', body })
  }

  // BE は再発行プレビューを返す（実発行ではない）。`@RequestBody` は必須なので既定で空オブジェクトを送る。
  async function reissueReceipt(
    scopeType: ReceiptScopeType,
    scopeId: number,
    receiptId: number,
    body: Record<string, unknown> = {},
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptPreviewResponse }>(
      `/api/v1/admin/receipts/${receiptId}/reissue?${qs}`,
      { method: 'POST', body },
    )
  }

  async function sendReceiptEmail(
    scopeType: ReceiptScopeType,
    scopeId: number,
    receiptId: number,
    body: Record<string, unknown> = {},
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api(`/api/v1/admin/receipts/${receiptId}/send-email?${qs}`, { method: 'POST', body })
  }

  async function downloadPdf(
    scopeType: ReceiptScopeType,
    scopeId: number,
    receiptId: number,
    kind?: string,
  ) {
    const qs = buildQuery({ scopeType, scopeId, kind })
    // responseType は固定しない。useApi/ofetch の MIME 自動判別なら成功時は PDF Blob、
    // 失敗時は JSON の error.code を保ち useErrorHandler が従来どおり扱える。
    return api(`/api/v1/admin/receipts/${receiptId}/pdf?${qs}`) as Promise<Blob>
  }

  async function exportReceipts(
    scopeType: ReceiptScopeType,
    scopeId: number,
    params?: Record<string, unknown>,
  ) {
    const qs = buildQuery({ scopeType, scopeId, ...params })
    return api(`/api/v1/admin/receipts/export?${qs}`)
  }

  async function getDescriptionSuggestions(
    scopeType: ReceiptScopeType,
    scopeId: number,
    params?: Record<string, unknown>,
  ) {
    const qs = buildQuery({ scopeType, scopeId, ...params })
    return api(`/api/v1/admin/receipts/description-suggestions?${qs}`)
  }

  async function requestDownloadZip(body: Record<string, unknown>) {
    return api<{ data: { jobId: string } }>('/api/v1/admin/receipts/download-zip', {
      method: 'POST',
      body,
    })
  }

  async function getDownloadZipStatus(jobId: string) {
    return api(`/api/v1/admin/receipts/download-zip/${jobId}`)
  }

  // === Receipt Queue ===
  async function getReceiptQueue(params?: Record<string, unknown>) {
    const qs = buildQuery(params)
    return api(`/api/v1/admin/receipt-queue?${qs}`)
  }

  async function approveQueueItem(id: number) {
    return api(`/api/v1/admin/receipt-queue/${id}/approve`, { method: 'POST' })
  }

  async function skipQueueItem(id: number) {
    return api(`/api/v1/admin/receipt-queue/${id}/skip`, { method: 'PATCH' })
  }

  async function bulkApproveQueue(body: Record<string, unknown>) {
    return api('/api/v1/admin/receipt-queue/bulk-approve', { method: 'POST', body })
  }

  // === Settings ===
  // scopeType/scopeId は BE が全4本で必須クエリパラメータとして要求する（F08.4 D-1）。
  async function getSettings(scopeType: ReceiptScopeType, scopeId: number) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptIssuerSettings }>(`/api/v1/admin/receipt-settings?${qs}`)
  }

  // BE は PATCH（差分更新）。フル置換の PUT ではない（F08.4 §9.2）。
  async function updateSettings(
    scopeType: ReceiptScopeType,
    scopeId: number,
    body: Record<string, unknown>,
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptIssuerSettings }>(`/api/v1/admin/receipt-settings?${qs}`, {
      method: 'PATCH',
      body,
    })
  }

  async function uploadLogo(
    scopeType: ReceiptScopeType,
    scopeId: number,
    formData: FormData,
  ) {
    const qs = buildQuery({ scopeType, scopeId })
    return api<{ data: ReceiptIssuerSettings }>(`/api/v1/admin/receipt-settings/logo?${qs}`, {
      method: 'POST',
      body: formData,
    })
  }

  async function deleteLogo(scopeType: ReceiptScopeType, scopeId: number) {
    const qs = buildQuery({ scopeType, scopeId })
    return api(`/api/v1/admin/receipt-settings/logo?${qs}`, { method: 'DELETE' })
  }

  // === Presets ===
  async function getPresets() {
    return api<{ data: ReceiptPreset[] }>('/api/v1/admin/receipt-presets')
  }

  async function createPreset(body: Record<string, unknown>) {
    return api('/api/v1/admin/receipt-presets', { method: 'POST', body })
  }

  async function updatePreset(presetId: number, body: Record<string, unknown>) {
    return api(`/api/v1/admin/receipt-presets/${presetId}`, { method: 'PUT', body })
  }

  async function deletePreset(presetId: number) {
    return api(`/api/v1/admin/receipt-presets/${presetId}`, { method: 'DELETE' })
  }

  // === My Receipts ===
  async function getMyReceipts(params?: Record<string, unknown>) {
    const qs = buildQuery(params)
    // BE は `PagedResponse<MyReceiptResponse>` を返す（管理者向け ReceiptResponse とは別形）。
    return api<PagedMyReceiptResponse>(`/api/v1/my/receipts?${qs}`)
  }

  async function getMyAnnualSummary(params?: Record<string, unknown>) {
    const qs = buildQuery(params)
    return api(`/api/v1/my/receipts/annual-summary?${qs}`)
  }

  async function getMyReceiptPdf(receiptId: number) {
    return api(`/api/v1/my/receipts/${receiptId}/pdf`)
  }

  return {
    getReceipts,
    getReceipt,
    issueReceipt,
    getRecipientDefaults,
    issueManualReceipt,
    bulkIssueReceipts,
    previewReceipt,
    approveReceipt,
    voidReceipt,
    bulkVoidReceipts,
    reissueReceipt,
    sendReceiptEmail,
    downloadPdf,
    exportReceipts,
    getDescriptionSuggestions,
    requestDownloadZip,
    getDownloadZipStatus,
    getReceiptQueue,
    approveQueueItem,
    skipQueueItem,
    bulkApproveQueue,
    getSettings,
    updateSettings,
    uploadLogo,
    deleteLogo,
    getPresets,
    createPreset,
    updatePreset,
    deletePreset,
    getMyReceipts,
    getMyAnnualSummary,
    getMyReceiptPdf,
  }
}
