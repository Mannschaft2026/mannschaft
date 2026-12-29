import { ofetch } from 'ofetch'
import type {
  CreateFormSubmissionRequest,
  CreateFormTemplateRequest,
  FormSubmissionResponse,
  FormTemplateResponse,
  FormTemplateStatus,
  FormUploadUrlRequest,
  FormUploadUrlResponse,
  SubmissionStatus,
  UpdateFormSubmissionRequest,
  UpdateFormTemplateRequest,
} from '~/types/form'
import type { PageMeta } from '~/types/api'

interface FormListParams {
  status?: FormTemplateStatus
  page?: number
  size?: number
}

interface TemplateSubmissionListParams {
  status?: SubmissionStatus
  page?: number
  size?: number
}

interface MySubmissionListParams {
  templateId?: number
  /** 指定すると最終更新の新しい順、無指定は作成の新しい順。 */
  status?: SubmissionStatus[]
  page?: number
  size?: number
}

export function useFormApi() {
  const api = useApi()

  // scopeId は数値の内部 ID。画面の slug は useScopeNumericId で解決してから渡す。
  function buildBase(scopeType: 'team' | 'organization', scopeId: number) {
    return scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
  }

  // === Form Templates ===
  async function listTemplates(
    scopeType: 'team' | 'organization',
    scopeId: number,
    params?: FormListParams,
  ) {
    const query = new URLSearchParams()
    if (params?.status) query.set('status', params.status)
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    return api<{ data: FormTemplateResponse[]; meta: PageMeta }>(
      `${buildBase(scopeType, scopeId)}/form-templates?${query}`,
    )
  }

  async function getTemplate(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
  ) {
    return api<{ data: FormTemplateResponse }>(
      `${buildBase(scopeType, scopeId)}/form-templates/${templateId}`,
    )
  }

  async function createTemplate(
    scopeType: 'team' | 'organization',
    scopeId: number,
    body: CreateFormTemplateRequest,
  ) {
    return api<{ data: FormTemplateResponse }>(`${buildBase(scopeType, scopeId)}/form-templates`, {
      method: 'POST',
      body,
    })
  }

  async function updateTemplate(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
    body: UpdateFormTemplateRequest,
  ) {
    return api<{ data: FormTemplateResponse }>(
      `${buildBase(scopeType, scopeId)}/form-templates/${templateId}`,
      { method: 'PUT', body },
    )
  }

  async function deleteTemplate(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/form-templates/${templateId}`, {
      method: 'DELETE',
    })
  }

  async function publishTemplate(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
  ) {
    return api<{ data: FormTemplateResponse }>(
      `${buildBase(scopeType, scopeId)}/form-templates/${templateId}/publish`,
      { method: 'POST' },
    )
  }

  async function closeTemplate(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
  ) {
    return api<{ data: FormTemplateResponse }>(
      `${buildBase(scopeType, scopeId)}/form-templates/${templateId}/close`,
      { method: 'POST' },
    )
  }

  // === Template Submissions (管理者向け) ===
  async function listTemplateSubmissions(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
    params?: TemplateSubmissionListParams,
  ) {
    const query = new URLSearchParams()
    if (params?.status) query.set('status', params.status)
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    return api<{ data: FormSubmissionResponse[]; meta: PageMeta }>(
      `${buildBase(scopeType, scopeId)}/form-templates/${templateId}/submissions?${query}`,
    )
  }

  async function approveSubmission(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
    submissionId: number,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${buildBase(scopeType, scopeId)}/form-templates/${templateId}/submissions/${submissionId}/approve`,
      { method: 'POST' },
    )
  }

  async function rejectSubmission(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
    submissionId: number,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${buildBase(scopeType, scopeId)}/form-templates/${templateId}/submissions/${submissionId}/reject`,
      { method: 'POST' },
    )
  }

  async function returnSubmission(
    scopeType: 'team' | 'organization',
    scopeId: number,
    templateId: number,
    submissionId: number,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${buildBase(scopeType, scopeId)}/form-templates/${templateId}/submissions/${submissionId}/return`,
      { method: 'POST' },
    )
  }

  // === Form Submissions ===
  async function createSubmission(
    scopeType: 'team' | 'organization',
    scopeId: number,
    body: CreateFormSubmissionRequest,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${buildBase(scopeType, scopeId)}/form-submissions`,
      { method: 'POST', body },
    )
  }

  async function getSubmission(
    scopeType: 'team' | 'organization',
    scopeId: number,
    submissionId: number,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${buildBase(scopeType, scopeId)}/form-submissions/${submissionId}`,
    )
  }

  async function updateSubmission(
    scopeType: 'team' | 'organization',
    scopeId: number,
    submissionId: number,
    body: UpdateFormSubmissionRequest,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${buildBase(scopeType, scopeId)}/form-submissions/${submissionId}`,
      { method: 'PUT', body },
    )
  }

  /** 下書き・差戻しの提出を、保存済みの値のまま提出する。 */
  async function submitSubmission(
    scopeType: 'team' | 'organization',
    scopeId: number,
    submissionId: number,
  ) {
    return api<{ data: FormSubmissionResponse }>(
      `${buildBase(scopeType, scopeId)}/form-submissions/${submissionId}/submit`,
      { method: 'POST' },
    )
  }

  /**
   * 添付ファイルを 1 件アップロードし、回答の値に入れる fileKey を返す。
   * 提出（下書き）が先に必要。URL の発行か PUT に失敗したら例外。
   */
  async function uploadSubmissionFile(
    scopeType: 'team' | 'organization',
    scopeId: number,
    submissionId: number,
    fieldKey: string,
    file: File,
  ): Promise<string> {
    const body: FormUploadUrlRequest = {
      fieldKey,
      fileName: file.name,
      contentType: file.type,
      fileSize: file.size,
    }
    const res = await api<{ data: FormUploadUrlResponse }>(
      `${buildBase(scopeType, scopeId)}/form-submissions/${submissionId}/upload-url`,
      { method: 'POST', body },
    )
    // 署名付き URL への実体の PUT。認証情報は付けず、Content-Type は発行時と一致させる。
    await ofetch(res.data.uploadUrl, {
      method: 'PUT',
      body: file,
      headers: { 'Content-Type': file.type },
    })
    return res.data.fileKey
  }

  async function deleteSubmission(
    scopeType: 'team' | 'organization',
    scopeId: number,
    submissionId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/form-submissions/${submissionId}`, {
      method: 'DELETE',
    })
  }

  async function listMySubmissions(
    scopeType: 'team' | 'organization',
    scopeId: number,
    params?: MySubmissionListParams,
  ) {
    const query = new URLSearchParams()
    if (params?.templateId !== undefined) query.set('templateId', String(params.templateId))
    for (const status of params?.status ?? []) query.append('status', status)
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    return api<{ data: FormSubmissionResponse[]; meta: PageMeta }>(
      `${buildBase(scopeType, scopeId)}/form-submissions/my?${query}`,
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
    submitSubmission,
    uploadSubmissionFile,
    deleteSubmission,
    listMySubmissions,
    listFormPresets,
    createFormPreset,
    getFormPreset,
    updateFormPreset,
    deleteFormPreset,
  }
}
