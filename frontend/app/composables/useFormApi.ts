import type {
  CreateFormSubmissionRequest,
  CreateFormTemplateRequest,
  FormSubmissionResponse,
  FormTemplateResponse,
  UpdateFormSubmissionRequest,
  UpdateFormTemplateRequest,
} from '~/types/form'
import type { PageMeta } from '~/types/api'

interface FormListParams {
  status?: string
  page?: number
  size?: number
}

export function useFormApi() {
  const api = useApi()
  const { resolveScopeNumericId } = useScopeNumericId()

  // BE は /{scopeType}/{scopeId}（種類が変数のパス）で数値 ID のみ受ける。slug は数値へ解決して組み立てる
  async function buildBase(scopeType: 'team' | 'organization', scopeId: string) {
    const numericId = await resolveScopeNumericId(scopeType, scopeId)
    return scopeType === 'team' ? `/api/v1/teams/${numericId}` : `/api/v1/organizations/${numericId}`
  }

  // === Form Templates ===
  async function listTemplates(
    scopeType: 'team' | 'organization',
    scopeId: string,
    params?: FormListParams,
  ) {
    const query = new URLSearchParams()
    if (params?.status) query.set('status', params.status)
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    return api<{ data: FormTemplateResponse[]; meta: PageMeta }>(
      `${await buildBase(scopeType, scopeId)}/form-templates?${query}`,
    )
  }

  async function getTemplate(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
  ) {
    return api<{ data: FormTemplateResponse }>(
      `${await buildBase(scopeType, scopeId)}/form-templates/${templateId}`,
    )
  }

  async function createTemplate(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: CreateFormTemplateRequest,
  ) {
    return api<{ data: FormTemplateResponse }>(`${await buildBase(scopeType, scopeId)}/form-templates`, {
      method: 'POST',
      body,
    })
  }

  async function updateTemplate(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
    body: UpdateFormTemplateRequest,
  ) {
    return api<{ data: FormTemplateResponse }>(
      `${await buildBase(scopeType, scopeId)}/form-templates/${templateId}`,
      { method: 'PUT', body },
    )
  }

  async function deleteTemplate(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
  ) {
    return api(`${await buildBase(scopeType, scopeId)}/form-templates/${templateId}`, {
      method: 'DELETE',
    })
  }

  async function publishTemplate(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
  ) {
    return api<{ data: FormTemplateResponse }>(
      `${await buildBase(scopeType, scopeId)}/form-templates/${templateId}/publish`,
      { method: 'POST' },
    )
  }

  async function closeTemplate(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
  ) {
    return api<{ data: FormTemplateResponse }>(
      `${await buildBase(scopeType, scopeId)}/form-templates/${templateId}/close`,
      { method: 'POST' },
    )
  }

  // === Template Submissions (管理者向け) ===
  async function listTemplateSubmissions(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
    params?: { page?: number; size?: number },
  ) {
    const query = new URLSearchParams()
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    return api<{ data: FormSubmissionResponse[]; meta: PageMeta }>(
      `${await buildBase(scopeType, scopeId)}/form-templates/${templateId}/submissions?${query}`,
    )
  }

  async function approveSubmission(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
    submissionId: number,
  ) {
    return api(
      `${await buildBase(scopeType, scopeId)}/form-templates/${templateId}/submissions/${submissionId}/approve`,
      { method: 'POST' },
    )
  }

  async function rejectSubmission(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
    submissionId: number,
  ) {
    return api(
      `${await buildBase(scopeType, scopeId)}/form-templates/${templateId}/submissions/${submissionId}/reject`,
      { method: 'POST' },
    )
  }

  async function returnSubmission(
    scopeType: 'team' | 'organization',
    scopeId: string,
    templateId: number,
    submissionId: number,
  ) {
    return api(
      `${await buildBase(scopeType, scopeId)}/form-templates/${templateId}/submissions/${submissionId}/return`,
      { method: 'POST' },
    )
  }

  // === Form Submissions ===
  async function createSubmission(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: CreateFormSubmissionRequest,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${await buildBase(scopeType, scopeId)}/form-submissions`,
      { method: 'POST', body },
    )
  }

  async function getSubmission(
    scopeType: 'team' | 'organization',
    scopeId: string,
    submissionId: number,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${await buildBase(scopeType, scopeId)}/form-submissions/${submissionId}`,
    )
  }

  async function updateSubmission(
    scopeType: 'team' | 'organization',
    scopeId: string,
    submissionId: number,
    body: UpdateFormSubmissionRequest,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${await buildBase(scopeType, scopeId)}/form-submissions/${submissionId}`,
      { method: 'PUT', body },
    )
  }

  async function deleteSubmission(
    scopeType: 'team' | 'organization',
    scopeId: string,
    submissionId: number,
  ) {
    return api(`${await buildBase(scopeType, scopeId)}/form-submissions/${submissionId}`, {
      method: 'DELETE',
    })
  }

  async function listMySubmissions(
    scopeType: 'team' | 'organization',
    scopeId: string,
    params?: { page?: number; size?: number },
  ) {
    const query = new URLSearchParams()
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    return api<{ data: FormSubmissionResponse[]; meta: PageMeta }>(
      `${await buildBase(scopeType, scopeId)}/form-submissions/my?${query}`,
    )
  }

  // === Admin Form Presets ===
  async function listFormPresets() {
    return api<{ data: Array<Record<string, unknown>> }>('/api/v1/admin/form-presets')
  }

  async function createFormPreset(body: Record<string, unknown>) {
    return api<{ data: Record<string, unknown> }>('/api/v1/admin/form-presets', {
      method: 'POST',
      body,
    })
  }

  async function getFormPreset(presetId: number) {
    return api<{ data: Record<string, unknown> }>(`/api/v1/admin/form-presets/${presetId}`)
  }

  async function updateFormPreset(presetId: number, body: Record<string, unknown>) {
    return api<{ data: Record<string, unknown> }>(`/api/v1/admin/form-presets/${presetId}`, {
      method: 'PUT',
      body,
    })
  }

  async function deleteFormPreset(presetId: number) {
    return api(`/api/v1/admin/form-presets/${presetId}`, { method: 'DELETE' })
  }

  return {
    listTemplates,
    getTemplate,
    createTemplate,
    updateTemplate,
    deleteTemplate,
    publishTemplate,
    closeTemplate,
    listTemplateSubmissions,
    approveSubmission,
    rejectSubmission,
    returnSubmission,
    createSubmission,
    getSubmission,
    updateSubmission,
    deleteSubmission,
    listMySubmissions,
    listFormPresets,
    createFormPreset,
    getFormPreset,
    updateFormPreset,
    deleteFormPreset,
  }
}
