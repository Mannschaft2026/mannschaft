import type {
  ActivityAttachment,
  ActivityAttachmentDownloadUrl,
  ActivityRecordResponse,
  ActivityDetailResponse,
  ActivityTemplate,
  ActivityComment,
  ActivityStats,
  ActivityStatsQuery,
  ActivityStatsSettings,
  CreateActivityRequestBody,
  PublicActivityResponse,
  PublicActivitySummaryResponse,
  UpdateActivityRequestBody,
} from '~/types/activity'

/**
 * DRAFT 作成リクエストボディ（最小: タイトル + 活動日のみ必須）。
 * BE {@code CreateDraftActivityRequest} に対応。テンプレ・カスタムフィールドは後付け可。
 */
export interface CreateDraftActivityRequestBody {
  title: string
  activityDate: string
  templateId?: number
  description?: string
  activityTimeStart?: string
  activityTimeEnd?: string
  visibility?: string
  fieldValues?: Record<string, string | number | boolean>
}

export function useActivityApi() {
  const api = useApi()

  function buildQuery(params: Record<string, unknown>): string {
    const query = new URLSearchParams()
    for (const [key, value] of Object.entries(params)) {
      if (value !== undefined && value !== null) query.set(key, String(value))
    }
    return query.toString()
  }

  /**
   * 活動記録一覧を取得する。
   *
   * BE {@code GET /api/v1/activities} はオフセットページング（{@code page}（0始まり・既定 0）/
   * {@code limit}）。認可後の件数とページ情報は {@code meta} に返る。
   */
  async function getActivities(params: Record<string, unknown>) {
    const qs = buildQuery(params)
    return api<{
      data: ActivityRecordResponse[]
      meta: { total: number; page: number; size: number; totalPages: number }
    }>(`/api/v1/activities?${qs}`)
  }

  async function getActivity(id: number) {
    return api<{ data: ActivityDetailResponse }>(`/api/v1/activities/${id}`)
  }

  /**
   * 活動記録の添付のメタを保存順で一括取得する（A4-5 T7。添付が何件でも 1 本）。
   * 見られない添付は `available: false`（名前なし）で返る。汎用のファイル共有 API は使わない。
   */
  async function getActivityAttachments(activityId: number) {
    return api<{ data: ActivityAttachment[] }>(`/api/v1/activities/${activityId}/attachments`)
  }

  /** 活動記録の添付の DL 用署名 URL（記録の添付に無い fileId は 404。DL のたびに再認可される）。 */
  async function getActivityAttachmentDownloadUrl(activityId: number, fileId: number) {
    return api<{ data: ActivityAttachmentDownloadUrl }>(
      `/api/v1/activities/${activityId}/attachments/${fileId}/download-url`,
    )
  }

  /**
   * 活動記録を作成する。
   *
   * scope_type / scope_id は **クエリパラメータ**で送る（BE {@code ActivityController.createActivity} の
   * {@code @RequestParam("scope_type")} / {@code @RequestParam("scope_id")} に一致）。scope_id は数値 DB id。
   * body は {@code CreateActivityRequest}（templateId / title / activityDate 等）。
   */
  async function createActivity(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: number,
    body: CreateActivityRequestBody,
  ) {
    const qs = buildQuery({ scope_type: scopeType, scope_id: scopeId })
    return api<{ data: ActivityRecordResponse }>(`/api/v1/activities?${qs}`, {
      method: 'POST',
      body,
    })
  }

  async function updateActivity(id: number, body: UpdateActivityRequestBody) {
    return api<{ data: ActivityRecordResponse }>(`/api/v1/activities/${id}`, {
      method: 'PUT',
      body,
    })
  }

  /**
   * 活動記録を DRAFT として作成する（タイトル + 活動日のみで最小保存）。
   *
   * BE {@code POST /api/v1/activities/draft?scope_type=...&scope_id=...} に対応。
   * scope_type / scope_id はクエリパラメータ、body は {@code CreateDraftActivityRequest}。
   * テンプレ・カスタムフィールドは後付けで更新できる。
   */
  async function createDraftActivity(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: number,
    body: CreateDraftActivityRequestBody,
  ) {
    const qs = buildQuery({ scope_type: scopeType, scope_id: scopeId })
    return api<{ data: ActivityRecordResponse }>(`/api/v1/activities/draft?${qs}`, {
      method: 'POST',
      body,
    })
  }

  /**
   * DRAFT 状態の活動記録を公開する。
   *
   * BE {@code POST /api/v1/activities/{id}/publish} に対応。リクエストボディは不要。
   */
  async function publishActivity(id: number, version?: number) {
    return api<{ data: ActivityRecordResponse }>(`/api/v1/activities/${id}/publish`, {
      method: 'POST',
      body: version === undefined ? undefined : { version },
    })
  }

  async function deleteActivity(id: number) {
    return api(`/api/v1/activities/${id}`, { method: 'DELETE' })
  }

  // === Activity Templates ===
  /** scopeId は数値 DB id（slug は useActivityScopeId で解決してから渡す） */
  async function getTemplates(scopeType: string, scopeId: number) {
    return api<{ data: ActivityTemplate[] }>(
      `/api/v1/activity-templates?scope_type=${scopeType}&scope_id=${scopeId}`,
    )
  }

  /** scope_type / scope_id はクエリで送る（BE の @RequestParam）。scopeId は数値 DB id。 */
  async function createTemplate(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: number,
    body: Record<string, unknown>,
  ) {
    const qs = buildQuery({ scope_type: scopeType, scope_id: scopeId })
    return api<{ data: ActivityTemplate }>(`/api/v1/activity-templates?${qs}`, {
      method: 'POST',
      body,
    })
  }

  async function getTemplate(id: number) {
    return api<{ data: ActivityTemplate }>(`/api/v1/activity-templates/${id}`)
  }

  async function updateTemplate(id: number, body: Record<string, unknown>) {
    return api<{ data: ActivityTemplate }>(`/api/v1/activity-templates/${id}`, {
      method: 'PUT',
      body,
    })
  }

  async function deleteTemplate(id: number) {
    return api(`/api/v1/activity-templates/${id}`, { method: 'DELETE' })
  }

  /** 複製先のスコープを本文で送る（BE の DuplicateTemplateRequest）。 */
  async function duplicateTemplate(
    id: number,
    body: { targetScopeType: 'TEAM' | 'ORGANIZATION'; targetScopeId: number },
  ) {
    return api<{ data: ActivityTemplate }>(`/api/v1/activity-templates/${id}/duplicate`, {
      method: 'POST',
      body,
    })
  }

  async function importTemplatePreset(body: Record<string, unknown>) {
    return api<{ data: ActivityTemplate }>('/api/v1/activity-templates/import-preset', {
      method: 'POST',
      body,
    })
  }

  // === Comments ===
  async function getComments(activityId: number) {
    return api<{ data: ActivityComment[] }>(`/api/v1/activities/${activityId}/comments`)
  }

  async function addComment(activityId: number, body: string) {
    return api(`/api/v1/activities/${activityId}/comments`, { method: 'POST', body: { body } })
  }

  async function updateComment(
    activityId: number,
    commentId: number,
    body: Record<string, unknown>,
  ) {
    return api<{ data: ActivityComment }>(
      `/api/v1/activities/${activityId}/comments/${commentId}`,
      { method: 'PUT', body },
    )
  }

  async function deleteComment(activityId: number, commentId: number) {
    return api(`/api/v1/activities/${activityId}/comments/${commentId}`, { method: 'DELETE' })
  }

  // === Public Activities ===
  //
  // 公開（認証不要）経路は認証済み API とは **別の DTO** を返す。
  // BE: PublicActivitySummary（一覧）/ PublicActivityDetail（詳細）＝御裁可済み 8 項目のみ。
  // `location` / `fieldValues` / `attachments` / `createdBy` / `visibility` 等は
  // 禁則フィールドとして返らないため、ActivityRecordResponse を当ててはならない。
  async function listOrgPublicActivities(orgSlug: string) {
    return api<{ data: PublicActivitySummaryResponse[] }>(
      `/api/v1/public/organizations/${encodeURIComponent(orgSlug)}/activities`,
    )
  }

  async function getOrgPublicActivity(orgSlug: string, id: number) {
    return api<{ data: PublicActivityResponse }>(
      `/api/v1/public/organizations/${encodeURIComponent(orgSlug)}/activities/${id}`,
    )
  }

  async function listTeamPublicActivities(teamId: string) {
    return api<{ data: PublicActivitySummaryResponse[] }>(
      `/api/v1/public/teams/${teamId}/activities`,
    )
  }

  async function getTeamPublicActivity(teamId: string, id: number) {
    return api<{ data: PublicActivityResponse }>(`/api/v1/public/teams/${teamId}/activities/${id}`)
  }

  /**
   * 活動統計（F06.4 §15.2）。scopeId は数値 ID（チームは詳細応答の numericId。slug は不可）。
   * query で省略した項目は送らない（BE が既定の期間・集計単位を補う）。
   */
  async function getStats(scopeType: string, scopeId: number, query: ActivityStatsQuery = {}) {
    const qs = buildQuery({
      scope_type: scopeType,
      scope_id: scopeId,
      template_id: query.templateId,
      date_from: query.dateFrom,
      date_to: query.dateTo,
      granularity: query.granularity,
    })
    return api<{ data: ActivityStats }>(`/api/v1/activities/stats?${qs}`)
  }

  /** 上位参加者の公開設定の取得（管理者のみ。F06.4 §15.3） */
  async function getStatsSettings(scopeType: string, scopeId: number) {
    const qs = buildQuery({ scope_type: scopeType, scope_id: scopeId })
    return api<{ data: ActivityStatsSettings }>(`/api/v1/activities/stats/settings?${qs}`)
  }

  /** 上位参加者の公開設定の更新（管理者のみ。初回は version=null。版の不一致は 409） */
  async function updateStatsSettings(
    scopeType: string,
    scopeId: number,
    body: { topParticipantsVisibleToMembers: boolean; version: number | null },
  ) {
    const qs = buildQuery({ scope_type: scopeType, scope_id: scopeId })
    return api<{ data: ActivityStatsSettings }>(`/api/v1/activities/stats/settings?${qs}`, {
      method: 'PUT',
      body,
    })
  }

  // === Export ===
  /** 活動記録の CSV 出力（管理者のみ。F06.4 §15.5）。CSV 本文を Blob で受け取る */
  async function exportActivities(params: Record<string, unknown>): Promise<Blob> {
    const qs = buildQuery(params)
    // 型引数 <Blob> を付けると ResponseType が 'json' に固定されるため、型引数なし + as const で Blob を推論させる
    return api(`/api/v1/activities/export?${qs}`, { responseType: 'blob' as const })
  }

  // === Stats Fields ===
  async function getStatsFields(params: Record<string, unknown>) {
    const qs = buildQuery(params)
    return api<{ data: Record<string, unknown> }>(`/api/v1/activities/stats/fields?${qs}`)
  }

  // === Duplicate ===
  async function duplicateActivity(id: number, body?: Record<string, unknown>) {
    return api<{ data: ActivityRecordResponse }>(`/api/v1/activities/${id}/duplicate`, {
      method: 'POST',
      body,
    })
  }

  // === Participants ===
  async function addParticipants(id: number, body: { userIds: number[] }) {
    return api(`/api/v1/activities/${id}/participants`, { method: 'POST', body })
  }

  async function removeParticipants(id: number, body: { userIds: number[] }) {
    return api(`/api/v1/activities/${id}/participants`, { method: 'DELETE', body })
  }

  return {
    getActivities,
    getActivityAttachments,
    getActivityAttachmentDownloadUrl,
    getActivity,
    createActivity,
    createDraftActivity,
    publishActivity,
    updateActivity,
    deleteActivity,
    getTemplates,
    getComments,
    addComment,
    getStats,
    getStatsSettings,
    updateStatsSettings,
    exportActivities,
    getStatsFields,
    duplicateActivity,
    addParticipants,
    removeParticipants,
    createTemplate,
    getTemplate,
    updateTemplate,
    deleteTemplate,
    duplicateTemplate,
    importTemplatePreset,
    updateComment,
    deleteComment,
    listOrgPublicActivities,
    getOrgPublicActivity,
    listTeamPublicActivities,
    getTeamPublicActivity,
  }
}
