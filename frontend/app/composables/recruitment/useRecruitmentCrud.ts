import type {
  CancelRecruitmentListingRequest,
  CancellationFeeEstimateResponse,
  CancellationPolicyResponse,
  CreateCancellationPolicyRequest,
  CreateRecruitmentFromTemplate,
  RecruitmentManagementScope,
  RecruitmentTemplate,
  RecruitmentTemplateCreate,
  RecruitmentTemplateUpdate,
  CreateRecruitmentListingRequest,
  CreateRecruitmentSubcategoryRequest,
  RecruitmentCategoryResponse,
  RecruitmentListingResponse,
  RecruitmentListingSummaryResponse,
  RecruitmentSearchParams,
  RecruitmentSubcategoryResponse,
  UpdateCancellationPolicyRequest,
  UpdateRecruitmentListingRequest,
} from '~/types/recruitment'
import type { PersonalMarketListingsParams, PersonalMarketMatch } from '~/types/market'

interface ApiResponse<T> {
  data: T
}

interface PagedResponse<T> {
  data: T[]
  meta: {
    total: number
    pageNumber: number
    pageSize: number
    totalPages: number
  }
}

/**
 * F03.11 募集型予約 — CRUD・カタログ系 API クライアント。
 *
 * 担当範囲:
 *   - カテゴリ (§9.7)
 *   - サブカテゴリ (§9.6)
 *   - 募集枠 CRUD (§9.1)
 *   - キャンセル料見積
 *   - キャンセルポリシー (§9.9)
 *   - 全体検索 (Phase 4)
 */
export function useRecruitmentCrud() {
  const api = useApi()

  // ===========================================
  // カテゴリ (§9.7)
  // ===========================================

  async function listCategories() {
    return api<ApiResponse<RecruitmentCategoryResponse[]>>('/api/v1/recruitment-categories')
  }

  // ===========================================
  // サブカテゴリ (§9.6)
  // ===========================================

  async function listTeamSubcategories(teamId: string, categoryId?: number) {
    const q = new URLSearchParams()
    if (categoryId != null) q.set('categoryId', String(categoryId))
    const suffix = q.toString() ? `?${q.toString()}` : ''
    return api<ApiResponse<RecruitmentSubcategoryResponse[]>>(
      `/api/v1/teams/${teamId}/recruitment-subcategories${suffix}`,
    )
  }

  async function createTeamSubcategory(teamId: string, body: CreateRecruitmentSubcategoryRequest) {
    return api<ApiResponse<RecruitmentSubcategoryResponse>>(
      `/api/v1/teams/${teamId}/recruitment-subcategories`,
      { method: 'POST', body },
    )
  }

  async function archiveTeamSubcategory(teamId: string, subcategoryId: number) {
    return api(`/api/v1/teams/${teamId}/recruitment-subcategories/${subcategoryId}/archive`, {
      method: 'POST',
    })
  }

  // ===========================================
  // 募集枠 CRUD (§9.1)
  // ===========================================

  async function listTeamListings(
    teamId: string,
    params?: { status?: string; page?: number; size?: number },
  ) {
    const q = new URLSearchParams()
    if (params?.status) q.set('status', params.status)
    if (params?.page != null) q.set('page', String(params.page))
    if (params?.size != null) q.set('size', String(params.size))
    const suffix = q.toString() ? `?${q.toString()}` : ''
    return api<PagedResponse<RecruitmentListingSummaryResponse>>(
      `/api/v1/teams/${teamId}/recruitment-listings${suffix}`,
    )
  }

  async function listOrganizationListings(
    orgId: string,
    params?: { status?: string; page?: number; size?: number },
  ) {
    const q = new URLSearchParams()
    if (params?.status) q.set('status', params.status)
    if (params?.page != null) q.set('page', String(params.page))
    if (params?.size != null) q.set('size', String(params.size))
    const suffix = q.toString() ? `?${q.toString()}` : ''
    return api<PagedResponse<RecruitmentListingSummaryResponse>>(
      `/api/v1/organizations/${orgId}/recruitment-listings${suffix}`,
    )
  }

  async function createListing(teamId: string, body: CreateRecruitmentListingRequest) {
    return api<ApiResponse<RecruitmentListingResponse>>(
      `/api/v1/teams/${teamId}/recruitment-listings`,
      { method: 'POST', body },
    )
  }

  function personalMarketQuery(params?: PersonalMarketListingsParams) {
    const q = new URLSearchParams()
    if (params?.status) q.set('status', params.status)
    if (params?.prefectureCode) q.set('prefectureCode', params.prefectureCode)
    if (params?.cityCode) q.set('cityCode', params.cityCode)
    if (params?.categoryId != null) q.set('categoryId', String(params.categoryId))
    if (params?.page != null) q.set('page', String(params.page))
    if (params?.size != null) q.set('size', String(params.size))
    return q.toString() ? `?${q.toString()}` : ''
  }

  async function listMyMarketListings(params?: PersonalMarketListingsParams) {
    return api<PagedResponse<RecruitmentListingSummaryResponse>>(
      `/api/v1/me/market/listings${personalMarketQuery(params)}`,
    )
  }

  async function createMyMarketListing(body: CreateRecruitmentListingRequest) {
    return api<ApiResponse<RecruitmentListingResponse>>('/api/v1/me/market/listings', {
      method: 'POST',
      body,
    })
  }

  async function updateMyMarketListing(listingId: number, body: UpdateRecruitmentListingRequest) {
    return api<ApiResponse<RecruitmentListingResponse>>(`/api/v1/me/market/listings/${listingId}`, {
      method: 'PATCH',
      body,
    })
  }

  async function cancelMyMarketListing(listingId: number, body?: CancelRecruitmentListingRequest) {
    return api<ApiResponse<RecruitmentListingResponse>>(
      `/api/v1/me/market/listings/${listingId}/cancel`,
      { method: 'POST', body: body ?? {} },
    )
  }

  async function publishMyMarketListing(listingId: number) {
    return api<ApiResponse<RecruitmentListingResponse>>(
      `/api/v1/me/market/listings/${listingId}/publish`,
      { method: 'POST' },
    )
  }

  async function listMyMarketMatches(listingId: number, params?: { page?: number; size?: number }) {
    const q = new URLSearchParams()
    if (params?.page != null) q.set('page', String(params.page))
    if (params?.size != null) q.set('size', String(params.size))
    const suffix = q.toString() ? `?${q.toString()}` : ''
    return api<PagedResponse<PersonalMarketMatch>>(
      `/api/v1/me/market/listings/${listingId}/matches${suffix}`,
    )
  }

  async function createOrgListing(orgId: string, body: CreateRecruitmentListingRequest) {
    return api<ApiResponse<RecruitmentListingResponse>>(
      `/api/v1/organizations/${orgId}/recruitment-listings`,
      { method: 'POST', body },
    )
  }

  async function getListing(listingId: number) {
    return api<ApiResponse<RecruitmentListingResponse>>(`/api/v1/recruitment-listings/${listingId}`)
  }

  async function updateListing(listingId: number, body: UpdateRecruitmentListingRequest) {
    return api<ApiResponse<RecruitmentListingResponse>>(
      `/api/v1/recruitment-listings/${listingId}`,
      { method: 'PATCH', body },
    )
  }

  async function publishListing(listingId: number) {
    return api<ApiResponse<RecruitmentListingResponse>>(
      `/api/v1/recruitment-listings/${listingId}/publish`,
      { method: 'POST' },
    )
  }

  async function cancelListing(listingId: number, body?: CancelRecruitmentListingRequest) {
    return api<ApiResponse<RecruitmentListingResponse>>(
      `/api/v1/recruitment-listings/${listingId}/cancel`,
      { method: 'POST', body: body ?? {} },
    )
  }

  async function archiveListing(listingId: number) {
    return api(`/api/v1/recruitment-listings/${listingId}/archive`, { method: 'POST' })
  }

  async function estimateCancellationFee(listingId: number, at?: string) {
    const q = at ? `?at=${encodeURIComponent(at)}` : ''
    return api<ApiResponse<CancellationFeeEstimateResponse>>(
      `/api/v1/recruitment-listings/${listingId}/cancellation-fee-estimate${q}`,
    )
  }

  function scopePath(scope: RecruitmentManagementScope, id: string) {
    return `/api/v1/${scope === 'TEAM' ? 'teams' : 'organizations'}/${id}`
  }

  function listTemplates(scope: RecruitmentManagementScope, id: string, page: number, size: number) {
    return api<{ data: RecruitmentTemplate[]; meta: { total: number; totalPages: number } }>(
      `${scopePath(scope, id)}/recruitment-templates?page=${page}&size=${size}`,
    )
  }

  function createTemplate(scope: RecruitmentManagementScope, id: string, body: RecruitmentTemplateCreate) {
    return api<ApiResponse<RecruitmentTemplate>>(`${scopePath(scope, id)}/recruitment-templates`, { method: 'POST', body })
  }

  function updateTemplate(id: number, body: RecruitmentTemplateUpdate) {
    return api<ApiResponse<RecruitmentTemplate>>(`/api/v1/recruitment-templates/${id}`, { method: 'PATCH', body })
  }

  function archiveTemplate(id: number) {
    return api(`/api/v1/recruitment-templates/${id}/archive`, { method: 'POST' })
  }

  function createFromTemplate(scope: RecruitmentManagementScope, id: string, body: CreateRecruitmentFromTemplate) {
    return api<ApiResponse<RecruitmentListingResponse>>(
      `${scopePath(scope, id)}/recruitment-listings/from-template`,
      { method: 'POST', body },
    )
  }

  // ===========================================
  // キャンセルポリシー (§9.9)
  // ===========================================

  async function listTeamCancellationPolicies(teamId: string) {
    return api<ApiResponse<CancellationPolicyResponse[]>>(
      `/api/v1/teams/${teamId}/cancellation-policies`,
    )
  }

  async function createCancellationPolicy(teamId: string, body: CreateCancellationPolicyRequest) {
    return api<ApiResponse<CancellationPolicyResponse>>(
      `/api/v1/teams/${teamId}/cancellation-policies`,
      { method: 'POST', body },
    )
  }

  async function getCancellationPolicy(policyId: number) {
    return api<ApiResponse<CancellationPolicyResponse>>(`/api/v1/cancellation-policies/${policyId}`)
  }

  async function updateCancellationPolicy(policyId: number, body: UpdateCancellationPolicyRequest) {
    return api<ApiResponse<CancellationPolicyResponse>>(
      `/api/v1/cancellation-policies/${policyId}`,
      { method: 'PATCH', body },
    )
  }

  async function archiveCancellationPolicy(policyId: number) {
    return api(`/api/v1/cancellation-policies/${policyId}/archive`, { method: 'POST' })
  }

  // ===========================================
  // 全体検索 (§Phase4)
  // ===========================================

  async function searchListings(params: RecruitmentSearchParams) {
    const q = new URLSearchParams()
    if (params.categoryId != null) q.set('categoryId', String(params.categoryId))
    if (params.subcategoryId != null) q.set('subcategoryId', String(params.subcategoryId))
    if (params.startFrom) q.set('startFrom', params.startFrom)
    if (params.startTo) q.set('startTo', params.startTo)
    if (params.participationType) q.set('participationType', params.participationType)
    if (params.keyword) q.set('keyword', params.keyword)
    if (params.location) q.set('location', params.location)
    if (params.page != null) q.set('page', String(params.page))
    if (params.size != null) q.set('size', String(params.size))
    return api<PagedResponse<RecruitmentListingSummaryResponse>>(
      `/api/v1/recruitment-listings/search?${q.toString()}`,
    )
  }

  return {
    listCategories,
    listTeamSubcategories,
    createTeamSubcategory,
    archiveTeamSubcategory,
    listTeamListings,
    listOrganizationListings,
    createListing,
    listMyMarketListings,
    createMyMarketListing,
    updateMyMarketListing,
    cancelMyMarketListing,
    publishMyMarketListing,
    listMyMarketMatches,
    createOrgListing,
    getListing,
    updateListing,
    publishListing,
    cancelListing,
    archiveListing,
    estimateCancellationFee,
    listTemplates,
    createTemplate,
    updateTemplate,
    archiveTemplate,
    createFromTemplate,
    listTeamCancellationPolicies,
    createCancellationPolicy,
    getCancellationPolicy,
    updateCancellationPolicy,
    archiveCancellationPolicy,
    searchListings,
  }
}
