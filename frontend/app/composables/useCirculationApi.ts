import type {
  CirculationResponse,
  CirculationDocumentListItem,
  CirculationDetailResponse,
  CirculationComment,
  CirculationStampRequest,
  CirculationStatsResponse,
  CirculationAttachment,
  CirculationAttachmentDownloadUrl,
  AddRecipientsRequest,
  CirculationRecipient,
  CirculationAttachmentPresignRequest,
  CirculationAttachmentPresignResponse,
  CreateAttachmentRequest,
} from '~/types/circulation'

export function useCirculationApi() {
  const api = useApi()

  // === Scoped Circulation CRUD ===
  async function listScopedCirculations(
    scopeType: 'team' | 'organization',
    scopeId: string,
    params?: { page?: number; size?: number; status?: string },
  ) {
    const base =
      scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
    const query = new URLSearchParams()
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    if (params?.status) query.set('status', params.status)
    return api<{
      data: CirculationDocumentListItem[]
      meta: { page: number; size: number; total: number; totalPages: number }
    }>(`${base}/circulations?${query}`)
  }

  async function createScopedCirculation(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: Record<string, unknown>,
  ) {
    const base =
      scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
    return api<{ data: CirculationResponse }>(`${base}/circulations`, { method: 'POST', body })
  }

  async function getScopedCirculation(
    scopeType: 'team' | 'organization',
    scopeId: string,
    documentId: number,
  ) {
    const base =
      scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
    return api<CirculationDetailResponse>(`${base}/circulations/${documentId}`)
  }

  async function updateScopedCirculation(
    teamId: string,
    documentId: number,
    body: Record<string, unknown>,
  ) {
    return api<{ data: CirculationResponse }>(
      `/api/v1/teams/${teamId}/circulations/${documentId}`,
      { method: 'PATCH', body },
    )
  }

  /** 回覧を削除する（BE: DRAFT / CANCELLED のみ・スコープ ADMIN/DEPUTY_ADMIN）。チーム・組織共通。 */
  async function deleteScopedCirculation(
    scopeType: 'team' | 'organization',
    scopeId: string,
    documentId: number,
  ) {
    const base =
      scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
    return api(`${base}/circulations/${documentId}`, { method: 'DELETE' })
  }

  async function activateCirculation(
    scopeType: 'team' | 'organization',
    scopeId: string,
    documentId: number,
  ) {
    const base =
      scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
    return api(`${base}/circulations/${documentId}/activate`, { method: 'POST' })
  }

  /** 回覧を取り消す（DRAFT / ACTIVE → CANCELLED・スコープ ADMIN/DEPUTY_ADMIN）。チーム・組織共通。 */
  async function cancelScopedCirculation(
    scopeType: 'team' | 'organization',
    scopeId: string,
    documentId: number,
  ) {
    const base =
      scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
    return api(`${base}/circulations/${documentId}/cancel`, { method: 'POST' })
  }

  async function getCirculationStats(teamId: string) {
    return api<{ data: CirculationStatsResponse }>(`/api/v1/teams/${teamId}/circulations/stats`)
  }

  async function getMyCreatedCirculations(params?: { page?: number; size?: number }) {
    const query = new URLSearchParams()
    if (params?.page) query.set('page', String(params.page))
    if (params?.size) query.set('size', String(params.size))
    return api<{ data: CirculationResponse[] }>(`/api/v1/me/circulations/created?${query}`)
  }

  // === Global Circulation Sub-resources ===
  async function getAttachments(documentId: number) {
    return api<{ data: CirculationAttachment[] }>(`/api/v1/circulations/${documentId}/attachments`)
  }

  async function getCirculationAttachmentDownloadUrl(documentId: number, attachmentId: number) {
    return api<{ data: CirculationAttachmentDownloadUrl }>(
      `/api/v1/circulations/${documentId}/attachments/${attachmentId}/download-url`,
    )
  }

  async function createAttachment(documentId: number, body: CreateAttachmentRequest) {
    return api<{ data: CirculationAttachment }>(`/api/v1/circulations/${documentId}/attachments`, {
      method: 'POST',
      body,
    })
  }

  /** 添付を削除する（BE: DRAFT のみ・作成者かスコープの管理者）。 */
  async function deleteAttachment(documentId: number, attachmentId: number) {
    return api(`/api/v1/circulations/${documentId}/attachments/${attachmentId}`, { method: 'DELETE' })
  }

  /**
   * F13 Phase 5-a: 回覧板添付ファイルアップロード用の Presigned URL をサーバー側で生成する。
   * 返却された uploadUrl で R2 に直接 PUT し、完了後に fileKey を createAttachment に渡す。
   */
  async function presignAttachmentUpload(
    documentId: number,
    request: CirculationAttachmentPresignRequest,
  ) {
    return api<{ data: CirculationAttachmentPresignResponse }>(
      `/api/v1/circulations/${documentId}/attachments/upload-url`,
      { method: 'POST', body: request },
    )
  }

  async function getComments(documentId: number, params?: { page?: number; size?: number }) {
    const query = new URLSearchParams()
    if (params?.page) query.set('page', String(params.page))
    if (params?.size) query.set('size', String(params.size))
    return api<{
      data: CirculationComment[]
      meta: { page: number; size: number; total: number; totalPages: number }
    }>(`/api/v1/circulations/${documentId}/comments?${query}`)
  }

  async function createComment(documentId: number, body: string) {
    return api<{ data: CirculationComment }>(`/api/v1/circulations/${documentId}/comments`, {
      method: 'POST',
      body: { body },
    })
  }

  async function getRecipients(documentId: number) {
    return api<{ data: CirculationRecipient[] }>(`/api/v1/circulations/${documentId}/recipients`)
  }

  async function addRecipients(documentId: number, body: AddRecipientsRequest) {
    return api(`/api/v1/circulations/${documentId}/recipients`, { method: 'POST', body })
  }

  async function removeRecipient(documentId: number, recipientId: number) {
    return api(`/api/v1/circulations/${documentId}/recipients/${recipientId}`, { method: 'DELETE' })
  }

  async function stampDocument(documentId: number, body: CirculationStampRequest) {
    return api(`/api/v1/circulations/${documentId}/stamp`, { method: 'POST', body })
  }

  async function rejectStamp(documentId: number) {
    return api(`/api/v1/circulations/${documentId}/stamp/reject`, { method: 'POST' })
  }

  async function skipStamp(documentId: number) {
    return api(`/api/v1/circulations/${documentId}/stamp/skip`, { method: 'POST' })
  }

  async function adminSkipRecipient(documentId: number, userId: number, reason: string) {
    return api(`/api/v1/circulations/${documentId}/recipients/${userId}/skip`, { method: 'POST', body: { reason } })
  }

  return {
    listScopedCirculations,
    createScopedCirculation,
    getScopedCirculation,
    updateScopedCirculation,
    deleteScopedCirculation,
    activateCirculation,
    cancelScopedCirculation,
    getCirculationStats,
    getMyCreatedCirculations,
    getAttachments,
    getCirculationAttachmentDownloadUrl,
    createAttachment,
    deleteAttachment,
    presignAttachmentUpload,
    getComments,
    createComment,
    getRecipients,
    addRecipients,
    removeRecipient,
    stampDocument,
    rejectStamp,
    skipStamp,
    adminSkipRecipient,
  }
}
