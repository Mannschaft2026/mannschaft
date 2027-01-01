import type {
  IncidentSummaryResponse,
  IncidentResponse,
  IncidentAssignee,
  IncidentCategoryResponse,
  IncidentCommentResponse,
  IncidentStatusHistoryResponse,
  ReportIncidentRequest,
  UpdateIncidentRequest,
  ChangeStatusRequest,
  AssignIncidentRequest,
  CreateIncidentCategoryRequest,
  UpdateIncidentCategoryRequest,
} from '~/types/incident'

export function useIncidentApi() {
  const api = useApi()
  const BASE = '/api/v1/incidents'

  // === Incidents ===

  async function listIncidents(
    scopeType: string,
    scopeId: number,
    params?: { status?: string; page?: number; size?: number },
  ) {
    const query = new URLSearchParams()
    query.set('scopeType', scopeType)
    query.set('scopeId', String(scopeId))
    if (params) {
      if (params.status) query.set('status', params.status)
      if (params.page !== undefined) query.set('page', String(params.page))
      if (params.size !== undefined) query.set('size', String(params.size))
    }
    return api<{
      data: IncidentSummaryResponse[]
      meta: { page: number; size: number; total: number; totalPages: number }
    }>(`${BASE}?${query}`)
  }

  async function getIncident(id: number) {
    return api<{ data: IncidentResponse }>(`${BASE}/${id}`)
  }

  async function reportIncident(body: ReportIncidentRequest) {
    return api<{ data: IncidentResponse }>(BASE, { method: 'POST', body })
  }

  async function updateIncident(id: number, body: UpdateIncidentRequest) {
    return api<{ data: IncidentResponse }>(`${BASE}/${id}`, { method: 'PUT', body })
  }

  async function deleteIncident(id: number) {
    return api(`${BASE}/${id}`, { method: 'DELETE' })
  }

  async function changeStatus(id: number, body: ChangeStatusRequest) {
    return api<{ data: IncidentResponse }>(`${BASE}/${id}/status`, { method: 'PATCH', body })
  }

  async function assignIncident(id: number, body: AssignIncidentRequest) {
    return api<{ data: IncidentResponse }>(`${BASE}/${id}/assign`, { method: 'POST', body })
  }

  async function listAssigneeCandidates(id: number) {
    return api<{ data: IncidentAssignee[] }>(`${BASE}/${id}/assignee-candidates`)
  }

  async function getComments(id: number) {
    return api<{ data: IncidentCommentResponse[] }>(`${BASE}/${id}/comments`)
  }

  async function getStatusHistories(id: number) {
    return api<{ data: IncidentStatusHistoryResponse[] }>(`${BASE}/${id}/status-histories`)
  }

  // === Categories ===

  async function listCategories(
    scopeType: string,
    scopeId: number,
    options?: { includeInactive?: boolean },
  ) {
    const query = new URLSearchParams()
    query.set('scopeType', scopeType)
    query.set('scopeId', String(scopeId))
    if (options?.includeInactive) query.set('includeInactive', 'true')
    return api<{ data: IncidentCategoryResponse[] }>(`${BASE}/categories?${query}`)
  }

  async function createCategory(body: CreateIncidentCategoryRequest) {
    return api<{ data: IncidentCategoryResponse }>(`${BASE}/categories`, { method: 'POST', body })
  }

  async function updateCategory(id: number, body: UpdateIncidentCategoryRequest) {
    return api<{ data: IncidentCategoryResponse }>(`${BASE}/categories/${id}`, {
      method: 'PUT',
      body,
    })
  }

  async function deleteCategory(id: number) {
    return api(`${BASE}/categories/${id}`, { method: 'DELETE' })
  }

  return {
    listIncidents,
    getIncident,
    reportIncident,
    updateIncident,
    deleteIncident,
    changeStatus,
    assignIncident,
    listAssigneeCandidates,
    getComments,
    getStatusHistories,
    listCategories,
    createCategory,
    updateCategory,
    deleteCategory,
  }
}
