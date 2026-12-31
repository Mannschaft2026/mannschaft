import { buildApiQuery } from '~/utils/apiQuery'
import { isClientRuntime } from '~/utils/isClientRuntime'
import { requestWithTimeout } from '~/utils/requestTimeout'
import type {
  CreateServiceRecordRequest,
  ServiceRecordPage,
  ServiceRecordResponse,
  ServiceRecordSettings,
  ServiceRecordTemplate,
  UpdateServiceRecordSettingsRequest,
} from '~/types/service'

interface ServiceRecordField {
  id: number
  fieldName: string
  fieldType: string
  isRequired: boolean
  sortOrder: number
}

/**
 * このタブで保存中の機能設定（チームごと。成否を問わず終わったら消える）。保存中に画面へ入り直しても、保存前の値を
 * 読まないために使う。SSR では利用者間で共有されるので登録しない。
 */
const settingsWrites = new Map<string, Promise<unknown>>()

function trackSettingsWrite(teamId: string, write: Promise<unknown>) {
  if (!isClientRuntime()) return
  const settled: Promise<unknown> = Promise.allSettled([settingsWrites.get(teamId), write]).then(() => {
    if (settingsWrites.get(teamId) === settled) settingsWrites.delete(teamId)
  })
  settingsWrites.set(teamId, settled)
}

export function useServiceRecordApi() {
  const api = useApi()

  // === Records ===
  async function getRecords(teamId: string, params?: Record<string, unknown>) {
    const qs = buildApiQuery(params ?? {})
    return api<ServiceRecordPage>(`/api/v1/teams/${teamId}/service-records?${qs}`)
  }

  async function getRecord(teamId: string, recordId: number) {
    return api<{ data: ServiceRecordResponse }>(
      `/api/v1/teams/${teamId}/service-records/${recordId}`,
    )
  }

  async function createRecord(teamId: string, body: CreateServiceRecordRequest) {
    return api<{ data: ServiceRecordResponse }>(`/api/v1/teams/${teamId}/service-records`, {
      method: 'POST',
      body,
    })
  }

  async function bulkCreateRecords(teamId: string, body: Record<string, unknown>) {
    return api(`/api/v1/teams/${teamId}/service-records/bulk`, { method: 'POST', body })
  }

  async function updateRecord(teamId: string, recordId: number, body: Record<string, unknown>) {
    return api<{ data: ServiceRecordResponse }>(
      `/api/v1/teams/${teamId}/service-records/${recordId}`,
      { method: 'PUT', body },
    )
  }

  async function deleteRecord(teamId: string, recordId: number) {
    return api(`/api/v1/teams/${teamId}/service-records/${recordId}`, { method: 'DELETE' })
  }

  async function confirmRecord(teamId: string, recordId: number) {
    return api(`/api/v1/teams/${teamId}/service-records/${recordId}/confirm`, { method: 'PATCH' })
  }

  async function duplicateRecord(teamId: string, recordId: number) {
    return api<{ data: ServiceRecordResponse }>(
      `/api/v1/teams/${teamId}/service-records/${recordId}/duplicate`,
      { method: 'POST' },
    )
  }

  async function exportRecords(teamId: string, params?: Record<string, unknown>) {
    const qs = buildApiQuery(params ?? {})
    return api(`/api/v1/teams/${teamId}/service-records/export?${qs}`)
  }

  // === Attachments ===
  async function addAttachment(
    teamId: string,
    recordId: number,
    body: FormData | Record<string, unknown>,
  ) {
    return api(`/api/v1/teams/${teamId}/service-records/${recordId}/attachments`, {
      method: 'POST',
      body,
    })
  }

  async function getAttachmentUploadUrl(
    teamId: string,
    recordId: number,
    body: Record<string, unknown>,
  ) {
    return api(`/api/v1/teams/${teamId}/service-records/${recordId}/attachments/upload-url`, {
      method: 'POST',
      body,
    })
  }

  async function deleteAttachment(teamId: string, recordId: number, attachmentId: number) {
    return api(`/api/v1/teams/${teamId}/service-records/${recordId}/attachments/${attachmentId}`, {
      method: 'DELETE',
    })
  }

  // === Reactions ===
  async function addReaction(teamId: string, recordId: number, body: Record<string, unknown>) {
    return api(`/api/v1/teams/${teamId}/service-records/${recordId}/reactions`, {
      method: 'POST',
      body,
    })
  }

  async function removeReaction(teamId: string, recordId: number) {
    return api(`/api/v1/teams/${teamId}/service-records/${recordId}/reactions`, {
      method: 'DELETE',
    })
  }

  // === Settings ===
  /** このタブで保存中なら、その完了を待ってから取る（保存前の値を返さない）。 */
  async function getSettings(teamId: string) {
    while (settingsWrites.has(teamId)) await settingsWrites.get(teamId)
    return api<{ data: ServiceRecordSettings }>(`/api/v1/teams/${teamId}/service-records/settings`)
  }

  /**
   * 応答が無いまま画面と `getSettings` の待ちが固まらないよう、時間の上限を付ける（401 の後の認証更新・再送も含む）。
   * 超えたら中断し、成否の分からない失敗（`RequestTimeoutError`）になる。
   */
  async function updateSettings(teamId: string, body: UpdateServiceRecordSettingsRequest) {
    const write = requestWithTimeout(signal =>
      api<{ data: ServiceRecordSettings }>(`/api/v1/teams/${teamId}/service-records/settings`, { method: 'PUT', body, signal }))
    trackSettingsWrite(teamId, write)
    return write
  }

  /** このタブで機能設定を保存中か（入り直す前の画面が始めた保存も含む）。 */
  function isUpdatingSettings(teamId: string): boolean {
    return settingsWrites.has(teamId)
  }

  // === Fields ===
  async function getFields(teamId: string) {
    return api<{ data: ServiceRecordField[] }>(`/api/v1/teams/${teamId}/service-record-fields`)
  }

  async function createField(teamId: string, body: Record<string, unknown>) {
    return api<{ data: ServiceRecordField }>(`/api/v1/teams/${teamId}/service-record-fields`, {
      method: 'POST',
      body,
    })
  }

  async function updateField(teamId: string, fieldId: number, body: Record<string, unknown>) {
    return api(`/api/v1/teams/${teamId}/service-record-fields/${fieldId}`, { method: 'PUT', body })
  }

  async function deleteField(teamId: string, fieldId: number) {
    return api(`/api/v1/teams/${teamId}/service-record-fields/${fieldId}`, { method: 'DELETE' })
  }

  async function updateFieldSortOrder(teamId: string, body: Record<string, unknown>) {
    return api(`/api/v1/teams/${teamId}/service-record-fields/sort-order`, {
      method: 'PATCH',
      body,
    })
  }

  // === Templates (team) ===
  async function getTemplates(teamId: string) {
    return api<{ data: ServiceRecordTemplate[] }>(
      `/api/v1/teams/${teamId}/service-records/templates`,
    )
  }

  async function getTemplate(teamId: string, templateId: number) {
    return api<{ data: ServiceRecordTemplate }>(
      `/api/v1/teams/${teamId}/service-records/templates/${templateId}`,
    )
  }

  async function createTemplate(teamId: string, body: Record<string, unknown>) {
    return api<{ data: ServiceRecordTemplate }>(
      `/api/v1/teams/${teamId}/service-records/templates`,
      { method: 'POST', body },
    )
  }

  async function updateTemplate(teamId: string, templateId: number, body: Record<string, unknown>) {
    return api(`/api/v1/teams/${teamId}/service-records/templates/${templateId}`, {
      method: 'PUT',
      body,
    })
  }

  async function deleteTemplate(teamId: string, templateId: number) {
    return api(`/api/v1/teams/${teamId}/service-records/templates/${templateId}`, {
      method: 'DELETE',
    })
  }

  // === Templates (organization) ===
  async function getOrgTemplates(orgId: string) {
    return api<{ data: ServiceRecordTemplate[] }>(
      `/api/v1/organizations/${orgId}/service-records/templates`,
    )
  }

  async function createOrgTemplate(orgId: string, body: Record<string, unknown>) {
    return api<{ data: ServiceRecordTemplate }>(
      `/api/v1/organizations/${orgId}/service-records/templates`,
      { method: 'POST', body },
    )
  }

  async function updateOrgTemplate(
    orgId: string,
    templateId: number,
    body: Record<string, unknown>,
  ) {
    return api(`/api/v1/organizations/${orgId}/service-records/templates/${templateId}`, {
      method: 'PUT',
      body,
    })
  }

  async function deleteOrgTemplate(orgId: string, templateId: number) {
    return api(`/api/v1/organizations/${orgId}/service-records/templates/${templateId}`, {
      method: 'DELETE',
    })
  }

  // === Member History ===
  async function getMemberHistory(
    teamId: string,
    userId: number,
    params?: Record<string, unknown>,
  ) {
    const qs = buildApiQuery(params ?? {})
    return api<{ data: ServiceRecordResponse[] }>(
      `/api/v1/teams/${teamId}/members/${userId}/service-history${qs ? `?${qs}` : ''}`,
    )
  }

  async function getMemberSummary(teamId: string, userId: number) {
    return api<{ data: Record<string, unknown> }>(
      `/api/v1/teams/${teamId}/members/${userId}/service-history/summary`,
    )
  }

  // === My History ===
  /** 自分の確定済みの記録（在籍する全チーム、施術日の新しい順）。`page` は 0 始まり。 */
  async function getMyHistory(params: { page: number }) {
    return api<ServiceRecordPage>(`/api/v1/service-records/me?${buildApiQuery(params)}`)
  }

  return {
    getRecords,
    getRecord,
    createRecord,
    bulkCreateRecords,
    updateRecord,
    deleteRecord,
    confirmRecord,
    duplicateRecord,
    exportRecords,
    addAttachment,
    getAttachmentUploadUrl,
    deleteAttachment,
    addReaction,
    removeReaction,
    getSettings,
    updateSettings,
    isUpdatingSettings,
    getFields,
    createField,
    updateField,
    deleteField,
    updateFieldSortOrder,
    getTemplates,
    getTemplate,
    createTemplate,
    updateTemplate,
    deleteTemplate,
    getOrgTemplates,
    createOrgTemplate,
    updateOrgTemplate,
    deleteOrgTemplate,
    getMemberHistory,
    getMemberSummary,
    getMyHistory,
  }
}
