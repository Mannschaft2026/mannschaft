import type {
  ChartRecordPage,
  ChartRecordDetailResponse,
  ChartPhotoUploadResponse,
  ChartPhotoType,
  ChartPinResponse,
  ChartShareResponse,
  ChartStaffCandidatesResponse,
  CopyChartRequest,
  PinChartRequest,
  CreateChartRecordRequest,
  UpdateChartRecordRequest,
  ChartTemplate,
  ChartListParams,
  ChartFormula,
  ChartIntakeForm,
  ChartBodyMark,
  ChartCustomField,
  ChartRecordTemplate,
  ChartSectionSettings,
  ChartCustomerProgress,
  MyChartDetailApiResponse,
} from '~/types/chart'

export function useChartApi() {
  const api = useApi()

  // === Team-scoped chart list / CRUD ===
  async function list(teamId: string, params?: ChartListParams) {
    const query = new URLSearchParams()
    if (params?.page != null) query.set('page', String(params.page))
    if (params?.size != null) query.set('size', String(params.size))
    if (params?.customerUserId != null) query.set('customerUserId', String(params.customerUserId))
    if (params?.staffUserId != null) query.set('staffUserId', String(params.staffUserId))
    if (params?.visitDateFrom) query.set('visitDateFrom', params.visitDateFrom)
    if (params?.visitDateTo) query.set('visitDateTo', params.visitDateTo)
    if (params?.isSharedToCustomer != null) query.set('isSharedToCustomer', String(params.isSharedToCustomer))
    if (params?.keyword) query.set('keyword', params.keyword)
    const qs = query.toString()
    return api<ChartRecordPage>(`/api/v1/teams/${teamId}/charts${qs ? `?${qs}` : ''}`)
  }

  async function get(teamId: string, chartId: number) {
    return api<ChartRecordDetailResponse>(`/api/v1/teams/${teamId}/charts/${chartId}`)
  }

  async function create(teamId: string, body: CreateChartRecordRequest) {
    return api<ChartRecordDetailResponse>(`/api/v1/teams/${teamId}/charts`, { method: 'POST', body })
  }

  /** 更新。BE は未送信の項目を null で上書きするため、呼び出し側は既存値をすべて持ち回すこと */
  async function update(teamId: string, chartId: number, body: UpdateChartRecordRequest) {
    return api<ChartRecordDetailResponse>(`/api/v1/teams/${teamId}/charts/${chartId}`, {
      method: 'PUT',
      body,
    })
  }

  /** 担当者候補（CMP-261207-0105）。作成・更新・コピーで担当者に指定できる人と完全一致する。カルテの管理者専用 */
  async function listStaffCandidates(teamId: string) {
    return api<ChartStaffCandidatesResponse>(`/api/v1/teams/${teamId}/charts/staff-candidates`)
  }

  async function remove(teamId: string, chartId: number) {
    return api(`/api/v1/teams/${teamId}/charts/${chartId}`, { method: 'DELETE' })
  }

  // === My Charts ===
  async function listMyCharts(params?: { page?: number; size?: number }) {
    const query = new URLSearchParams()
    if (params?.page != null) query.set('page', String(params.page))
    if (params?.size != null) query.set('size', String(params.size))
    const qs = query.toString()
    return api<ChartRecordPage>(`/api/v1/charts/me${qs ? `?${qs}` : ''}`)
  }

  /**
   * マイカルテ詳細（顧客本人・共有済みのみ。CMP-261205-2113 AC-15）。
   * チームのカルテ詳細 API は管理者専用なので、顧客本人はこちらを使う（チームへの在籍は問わない）
   */
  async function getMyChart(chartId: number) {
    return api<MyChartDetailApiResponse>(`/api/v1/charts/me/${chartId}`)
  }

  // === Customer Charts ===
  async function getCustomerCharts(
    teamId: string,
    userId: number,
    params?: { page?: number; size?: number },
  ) {
    const query = new URLSearchParams()
    if (params?.page != null) query.set('page', String(params.page))
    if (params?.size != null) query.set('size', String(params.size))
    const qs = query.toString()
    return api<ChartRecordPage>(`/api/v1/teams/${teamId}/charts/customer/${userId}${qs ? `?${qs}` : ''}`)
  }

  async function getCustomerProgress(
    teamId: string,
    userId: number,
    params?: { fieldIds?: string; visitDateFrom?: string; visitDateTo?: string },
  ) {
    const query = new URLSearchParams()
    if (params?.fieldIds) query.set('fieldIds', params.fieldIds)
    if (params?.visitDateFrom) query.set('visitDateFrom', params.visitDateFrom)
    if (params?.visitDateTo) query.set('visitDateTo', params.visitDateTo)
    const qs = query.toString()
    return api<{ data: ChartCustomerProgress[] }>(
      `/api/v1/teams/${teamId}/charts/customer/${userId}/progress${qs ? `?${qs}` : ''}`,
    )
  }

  // === Body Marks ===
  async function updateBodyMarks(
    teamId: string,
    chartId: number,
    body: { marks: ChartBodyMark[] },
  ) {
    return api(`/api/v1/teams/${teamId}/charts/${chartId}/body-marks`, { method: 'PUT', body })
  }

  // === Copy ===
  async function copyChart(teamId: string, chartId: number, body: CopyChartRequest = {}) {
    return api<ChartRecordDetailResponse>(`/api/v1/teams/${teamId}/charts/${chartId}/copy`, {
      method: 'POST',
      body,
    })
  }

  // === Formulas ===
  async function getFormulas(teamId: string, chartId: number) {
    return api<{ data: ChartFormula[] }>(`/api/v1/teams/${teamId}/charts/${chartId}/formulas`)
  }

  async function createFormula(teamId: string, chartId: number, body: Record<string, unknown>) {
    return api<{ data: ChartFormula }>(`/api/v1/teams/${teamId}/charts/${chartId}/formulas`, {
      method: 'POST',
      body,
    })
  }

  async function updateFormula(teamId: string, formulaId: number, body: Record<string, unknown>) {
    return api(`/api/v1/teams/${teamId}/charts/formulas/${formulaId}`, { method: 'PUT', body })
  }

  async function deleteFormula(teamId: string, formulaId: number) {
    return api(`/api/v1/teams/${teamId}/charts/formulas/${formulaId}`, { method: 'DELETE' })
  }

  // === Intake Form ===
  async function getIntakeForm(teamId: string, chartId: number) {
    return api<{ data: ChartIntakeForm }>(`/api/v1/teams/${teamId}/charts/${chartId}/intake-form`)
  }

  async function updateIntakeForm(teamId: string, chartId: number, body: Record<string, unknown>) {
    return api(`/api/v1/teams/${teamId}/charts/${chartId}/intake-form`, { method: 'PUT', body })
  }

  // === PDF ===
  async function getChartPdf(teamId: string, chartId: number) {
    return api<Blob>(`/api/v1/teams/${teamId}/charts/${chartId}/pdf`)
  }

  // === Photos ===
  /** 写真の追加。BE は multipart の @RequestParam("photo_type") で受ける（photoType では 400） */
  async function uploadPhoto(teamId: string, chartId: number, file: File, photoType: ChartPhotoType) {
    const formData = new FormData()
    formData.append('file', file)
    formData.append('photo_type', photoType)
    return api<ChartPhotoUploadResponse>(`/api/v1/teams/${teamId}/charts/${chartId}/photos`, {
      method: 'POST',
      body: formData,
    })
  }

  async function deletePhoto(teamId: string, photoId: number) {
    return api(`/api/v1/teams/${teamId}/charts/photos/${photoId}`, { method: 'DELETE' })
  }

  // === Pin & Share ===
  /** ピン留めの設定。BE は PinChartRequest（isPinned が @NotNull）を要求するため、反転後の値を明示して送る */
  async function togglePin(teamId: string, chartId: number, isPinned: PinChartRequest['isPinned']) {
    const body: PinChartRequest = { isPinned }
    return api<ChartPinResponse>(`/api/v1/teams/${teamId}/charts/${chartId}/pin`, {
      method: 'PATCH',
      body,
    })
  }

  /** 顧客への共有設定（PUT の UpdateChartRecordRequest には含まれないため別に呼ぶ） */
  async function share(teamId: string, chartId: number, isSharedToCustomer: boolean) {
    return api<ChartShareResponse>(`/api/v1/teams/${teamId}/charts/${chartId}/share`, {
      method: 'PATCH',
      body: { isSharedToCustomer },
    })
  }

  // === Templates (legacy) ===
  async function listTemplates(teamId: string) {
    return api<{ data: ChartTemplate[] }>(`/api/v1/teams/${teamId}/chart-templates`)
  }

  // === Settings: Custom Fields ===
  async function getCustomFields(teamId: string) {
    return api<{ data: ChartCustomField[] }>(
      `/api/v1/teams/${teamId}/charts/settings/custom-fields`,
    )
  }

  async function createCustomField(teamId: string, body: Record<string, unknown>) {
    return api<{ data: ChartCustomField }>(
      `/api/v1/teams/${teamId}/charts/settings/custom-fields`,
      { method: 'POST', body },
    )
  }

  async function updateCustomField(teamId: string, fieldId: number, body: Record<string, unknown>) {
    return api(`/api/v1/teams/${teamId}/charts/settings/custom-fields/${fieldId}`, {
      method: 'PUT',
      body,
    })
  }

  async function deleteCustomField(teamId: string, fieldId: number) {
    return api(`/api/v1/teams/${teamId}/charts/settings/custom-fields/${fieldId}`, {
      method: 'DELETE',
    })
  }

  // === Settings: Record Templates ===
  async function getRecordTemplates(teamId: string) {
    return api<{ data: ChartRecordTemplate[] }>(
      `/api/v1/teams/${teamId}/charts/settings/record-templates`,
    )
  }

  async function createRecordTemplate(teamId: string, body: Record<string, unknown>) {
    return api<{ data: ChartRecordTemplate }>(
      `/api/v1/teams/${teamId}/charts/settings/record-templates`,
      { method: 'POST', body },
    )
  }

  async function updateRecordTemplate(
    teamId: string,
    templateId: number,
    body: Record<string, unknown>,
  ) {
    return api(`/api/v1/teams/${teamId}/charts/settings/record-templates/${templateId}`, {
      method: 'PUT',
      body,
    })
  }

  async function deleteRecordTemplate(teamId: string, templateId: number) {
    return api(`/api/v1/teams/${teamId}/charts/settings/record-templates/${templateId}`, {
      method: 'DELETE',
    })
  }

  // === Settings: Sections ===
  async function getSectionSettings(teamId: string) {
    return api<{ data: ChartSectionSettings }>(`/api/v1/teams/${teamId}/charts/settings/sections`)
  }

  async function updateSectionSettings(teamId: string, body: ChartSectionSettings) {
    return api(`/api/v1/teams/${teamId}/charts/settings/sections`, { method: 'PUT', body })
  }

  return {
    list,
    get,
    create,
    update,
    remove,
    listMyCharts,
    getMyChart,
    getCustomerCharts,
    getCustomerProgress,
    updateBodyMarks,
    copyChart,
    listStaffCandidates,
    getFormulas,
    createFormula,
    updateFormula,
    deleteFormula,
    getIntakeForm,
    updateIntakeForm,
    getChartPdf,
    uploadPhoto,
    deletePhoto,
    togglePin,
    share,
    listTemplates,
    getCustomFields,
    createCustomField,
    updateCustomField,
    deleteCustomField,
    getRecordTemplates,
    createRecordTemplate,
    updateRecordTemplate,
    deleteRecordTemplate,
    getSectionSettings,
    updateSectionSettings,
  }
}
