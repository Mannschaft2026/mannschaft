import type {
  ReportResponse,
  ReportStatsResponse,
  InternalNoteResponse,
  FeedbackResponse,
  FeedbackStatus,
} from '~/types/admin-report'
import type { PageMeta, SpringPage } from '~/types/api'

export type AdminDashboardUsersResponse = { data: SpringPage<unknown> }

/** admin API（権限グループ・ダッシュボード・フィードバック）が必須とするスコープ。欠落は BE が 400 を返す。 */
export type AdminApiScope = { scopeType: 'TEAM' | 'ORGANIZATION'; scopeId: number }

export function useAdminReportApi() {
  const api = useApi()

  // === 権限グループ管理 ===
  async function getPermissionGroups(scope: AdminApiScope) {
    return api<{
      data: Array<{
        id: number
        name: string
        description: string | null
        permissions: string[]
        createdAt: string
      }>
    }>('/api/v1/admin/permission-groups', { query: scope })
  }

  async function createPermissionGroup(
    scope: AdminApiScope,
    body: {
      name: string
      description?: string
      permissions: string[]
    },
  ) {
    return api<{
      data: {
        id: number
        name: string
        description: string | null
        permissions: string[]
        createdAt: string
      }
    }>('/api/v1/admin/permission-groups', { method: 'POST', query: scope, body })
  }

  async function updatePermissionGroup(
    id: number,
    body: { name?: string; description?: string; permissions?: string[] },
  ) {
    return api<{
      data: {
        id: number
        name: string
        description: string | null
        permissions: string[]
        createdAt: string
      }
    }>(`/api/v1/admin/permission-groups/${id}`, { method: 'PUT', body })
  }

  async function deletePermissionGroup(id: number) {
    return api(`/api/v1/admin/permission-groups/${id}`, { method: 'DELETE' })
  }

  async function assignPermissionGroup(scope: AdminApiScope, groupId: number, userId: number) {
    return api(`/api/v1/admin/permission-groups/${groupId}/assign/${userId}`, {
      method: 'PATCH',
      query: scope,
    })
  }

  async function unassignPermissionGroup(scope: AdminApiScope, groupId: number, userId: number) {
    return api(`/api/v1/admin/permission-groups/${groupId}/unassign/${userId}`, {
      method: 'PATCH',
      query: scope,
    })
  }

  async function duplicatePermissionGroup(groupId: number) {
    return api<{ data: string }>(`/api/v1/admin/permission-groups/${groupId}/duplicate`, {
      method: 'POST',
    })
  }

  // === Admin Dashboard (F10.1) ===
  async function getAdminDashboard(scope: AdminApiScope) {
    return api<{ data: unknown }>('/api/v1/admin/dashboard', { query: scope })
  }

  /** スコープ内ユーザー一覧。BE は scopeType・scopeId 必須（欠落は 400）。 */
  async function getAdminDashboardUsers(
    scope: AdminApiScope,
    params?: { page?: number; size?: number },
  ) {
    const q = new URLSearchParams({ scopeType: scope.scopeType, scopeId: String(scope.scopeId) })
    if (params?.page != null) q.set('page', String(params.page))
    if (params?.size != null) q.set('size', String(params.size))
    return api<AdminDashboardUsersResponse>(`/api/v1/admin/dashboard/users?${q}`)
  }

  // === Admin Feedback (F10.1) ===
  /** page は0始まり。status を省くと全件。 */
  async function getFeedbacks(
    params: AdminApiScope & { status?: FeedbackStatus; page: number; size: number },
  ) {
    const q = new URLSearchParams()
    for (const [k, v] of Object.entries(params)) {
      if (v != null) q.set(k, String(v))
    }
    return api<{ data: FeedbackResponse[]; meta: PageMeta }>(`/api/v1/admin/feedbacks?${q}`)
  }

  async function respondToFeedback(id: number, body: Record<string, unknown>) {
    return api(`/api/v1/admin/feedbacks/${id}/respond`, { method: 'PATCH', body })
  }

  async function updateFeedbackStatus(id: number, body: { status: FeedbackStatus }) {
    return api(`/api/v1/admin/feedbacks/${id}/status`, { method: 'PATCH', body })
  }

  // === Admin Action Templates (F10.1) ===
  async function getActionTemplates() {
    return api<{ data: unknown[] }>('/api/v1/admin/action-templates')
  }

  async function createActionTemplate(body: Record<string, unknown>) {
    return api<{ data: unknown }>('/api/v1/admin/action-templates', { method: 'POST', body })
  }

  async function updateActionTemplate(id: number, body: Record<string, unknown>) {
    return api('/api/v1/admin/action-templates/' + id, { method: 'PUT', body })
  }

  async function deleteActionTemplate(id: number) {
    return api(`/api/v1/admin/action-templates/${id}`, { method: 'DELETE' })
  }

  // === Report Management (F10.1) ===
  async function bulkResolveReports(body: Record<string, unknown>) {
    return api('/api/v1/admin/reports/bulk-resolve', { method: 'POST', body })
  }

  async function getReportStats() {
    return api<{ data: ReportStatsResponse }>('/api/v1/admin/reports/stats')
  }

  async function restrictReporting(userId: number, body: Record<string, unknown>) {
    return api(`/api/v1/admin/reports/users/${userId}/restrict-reporting`, {
      method: 'PATCH',
      body,
    })
  }

  async function getViolationHistory(userId: number) {
    return api<{ data: unknown[] }>(`/api/v1/admin/reports/users/${userId}/violation-history`)
  }

  async function getReportActions(reportId: number) {
    return api<{ data: unknown[] }>(`/api/v1/admin/reports/${reportId}/actions`)
  }

  async function dismissReport(reportId: number, body?: Record<string, unknown>) {
    return api(`/api/v1/admin/reports/${reportId}/dismiss`, { method: 'PATCH', body })
  }

  async function escalateReport(reportId: number, body?: Record<string, unknown>) {
    return api(`/api/v1/admin/reports/${reportId}/escalate`, { method: 'POST', body })
  }

  async function reopenReport(reportId: number) {
    return api(`/api/v1/admin/reports/${reportId}/reopen`, { method: 'PATCH' })
  }

  async function resolveReport(reportId: number, body: Record<string, unknown>) {
    return api(`/api/v1/admin/reports/${reportId}/resolve`, { method: 'PATCH', body })
  }

  /** 対応中（非 RESOLVED）の一時非表示を解除する。AdminViolationController#unhideContent。 */
  async function unhideContent(reportId: number) {
    return api(`/api/v1/admin/reports/${reportId}/unhide-content`, { method: 'PATCH' })
  }

  /** 解決済み（RESOLVED）の通報を再オープンして復元する。非 RESOLVED では BE が拒否する。 */
  async function restoreContent(reportId: number) {
    return api(`/api/v1/admin/reports/${reportId}/restore-content`, { method: 'PATCH' })
  }

  // --- useAdminReports から参照されるメソッド ---
  /**
   * 全通報一覧を取得する。
   *
   * 実体は `SystemAdminReportController#getAllReports`（`/api/v1/system-admin/reports`）で、
   * `PagedResponse` を返すため `meta` は {@link PageMeta}（総件数は `total`）。
   *
   * かつては存在しない `/api/v1/admin/reports` を叩いたうえ `meta` を任意扱いにしていたため、
   * 呼び出しが失敗しても総件数が取れないことが型の上では表に出ず、
   * ページャーが出ない原因になっていた（CMP-260912-1823）。
   * `status` は ReportStatus 名（PENDING/REVIEWING/ESCALATED/RESOLVED/DISMISSED）。未指定なら全件。
   */
  async function getReports(params?: { page?: number; size?: number; status?: string }) {
    const q = new URLSearchParams()
    if (params?.page != null) q.set('page', String(params.page))
    if (params?.size != null) q.set('size', String(params.size))
    if (params?.status) q.set('status', params.status)
    return api<{ data: ReportResponse[]; meta: PageMeta }>(`/api/v1/system-admin/reports?${q.toString()}`)
  }

  async function getReportNotes(reportId: number) {
    return api<{ data: InternalNoteResponse[] }>(`/api/v1/admin/reports/${reportId}/notes`)
  }

  async function createReportNote(reportId: number, body: { note: string }) {
    return api<{ data: InternalNoteResponse }>(`/api/v1/admin/reports/${reportId}/notes`, { method: 'POST', body })
  }

  async function reviewReport(reportId: number) {
    return api(`/api/v1/admin/reports/${reportId}/review`, { method: 'PATCH' })
  }

  async function hideContent(reportId: number) {
    return api(`/api/v1/admin/reports/${reportId}/hide-content`, { method: 'PATCH' })
  }

    async function startReview(reportId: number) {
    return api(`/api/v1/admin/reports/${reportId}/review`, { method: 'PATCH' })
  }

  return {
    getPermissionGroups,
    createPermissionGroup,
    updatePermissionGroup,
    deletePermissionGroup,
    assignPermissionGroup,
    unassignPermissionGroup,
    duplicatePermissionGroup,
    getAdminDashboard,
    getAdminDashboardUsers,
    getFeedbacks,
    respondToFeedback,
    updateFeedbackStatus,
    getActionTemplates,
    createActionTemplate,
    updateActionTemplate,
    deleteActionTemplate,
    bulkResolveReports,
    getReportStats,
    restrictReporting,
    getViolationHistory,
    getReportActions,
    dismissReport,
    escalateReport,
    reopenReport,
    resolveReport,
    restoreContent,
    unhideContent,
    startReview,
    getReports,
    getReportNotes,
    createReportNote,
    reviewReport,
    hideContent,
  }
}
