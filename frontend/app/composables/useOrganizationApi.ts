import { extendedScopeViewHeaders, fetchWithView, type ExtendedScopeView } from '~/constants/extendedScopeView'
import type { components } from '~/types/generated'
import type { MemberResponse } from '~/types/member'
import type { OrganizationResponse } from '~/types/organization'
import type { SlugAvailabilityResponse, SlugResolveResponse } from '~/types/slug'

// === オーナー委譲（承諾型オファー・F01.2 2026-07-18〜）生成型 ===
// 生成型を最優先で使う（memory feedback_fe_api_type_assertion_field_lie）。
type TransferOwnershipOfferCreateRequest = components['schemas']['TransferOwnershipOfferCreateRequest']
type TransferOwnershipOfferResponse = components['schemas']['TransferOwnershipOfferResponse']
type TransferOwnershipAcceptResponse = components['schemas']['TransferOwnershipAcceptResponse']

interface OrganizationSummaryResponse {
  id: string
  /** 組織スラッグ（URLルーティング用）。{@code /organizations/{slug}} に使用する。 */
  slug: string
  name: string
  nickname1: string | null
  iconUrl: string | null
  prefecture: string | null
  city: string | null
  orgType: string
  memberCount: number
  supporterEnabled: boolean
}

/** 一覧の 1 行。平文トークンは持たない（サーバーにはハッシュしか残らず、再表示できない）。 */
interface InviteTokenSummary {
  id: number
  roleName: string
  expiresAt: string | null
  maxUses: number | null
  usedCount: number
  revokedAt: string | null
  createdAt: string
}

/** 発行応答。平文 token を含むのは発行時の一度きり。 */
interface InviteTokenIssuedResponse extends InviteTokenSummary {
  token: string
}

interface PermissionGroupResponse {
  id: number
  name: string
  description: string | null
  permissions: string[]
  createdAt: string
  /** 範囲外機能の閉鎖中に、このグループが保持している範囲外の権限名（外せない。開放中は空。陣 A4-7 T3a）。 */
  retainedByExtendedScope?: string[]
  /** 範囲外機能の閉鎖中に、範囲外の権限を含むグループか（新しく付けられず、対象ロールも変えられない）。 */
  restrictedByExtendedScope?: boolean
}

interface BlockResponse {
  id: number
  blockedUserId: number
  blockedDisplayName: string
  reason: string | null
  createdAt: string
}

interface TeamSummaryResponse {
  /** URL 識別子（スラッグ）。BE `OrgTeamSummaryResponse.id` は数値ではなくスラッグ文字列を返す。数値IDが要る場合は getTeam の numericId を使う。 */
  id: string
  /** チームスラッグ（URLルーティング用）。BE `OrgTeamSummaryResponse.slug` と 1:1。 */
  slug: string
  /** チームの内部 BIGINT ID。URL には使わず、確認通知の宛先指定など Long を要求する API 専用。 */
  numericId: number
  name: string
  nickname1: string | null
  iconUrl: string | null
  template: string
  memberCount: number
}

interface PagedData<T> {
  data: T[]
  meta: { page: number; size: number; total: number; totalPages: number }
}

interface SupporterResponse {
  userId: number
  fullName: string
  avatarUrl: string | null
  followedAt: string
}

interface SupporterApplicationResponse {
  id: number
  userId: number
  fullName: string
  avatarUrl: string | null
  message: string | null
  status: 'PENDING' | 'APPROVED' | 'REJECTED'
  createdAt: string
}

interface SupporterSettings {
  autoApprove: boolean
}

interface FollowStatusResponse {
  status: 'NONE' | 'PENDING' | 'APPROVED'
}

export type MemberSubtabMinRole = 'PUBLIC' | 'SUPPORTER' | 'MEMBER'

interface MemberSubtabVisibilityResponse {
  subtabs?: Array<{
    subtabKey?: 'member_list' | 'member_profiles'
    minRole?: MemberSubtabMinRole
  }>
}

export function useOrganizationApi() {
  const api = useApi()
  const { handleApiError } = useErrorHandler()

  // === CRUD ===
  async function getOrganization(orgSlug: string) {
    return api<{ data: OrganizationResponse }>(`/api/v1/organizations/${orgSlug}`)
  }

  async function searchOrganizations(params: {
    keyword?: string
    prefecture?: string
    page?: number
    size?: number
  }) {
    const query = new URLSearchParams()
    if (params.keyword) query.set('keyword', params.keyword)
    if (params.prefecture) query.set('prefecture', params.prefecture)
    query.set('page', String(params.page ?? 0))
    query.set('size', String(params.size ?? 20))
    return api<PagedData<OrganizationSummaryResponse>>(`/api/v1/organizations/search?${query}`)
  }

  async function createOrganization(body: Record<string, unknown>) {
    return api<{ data: OrganizationResponse }>('/api/v1/organizations', { method: 'POST', body })
  }

  /**
   * 組織作成時の slug 可用性をチェックする（BE #1538）。
   *
   * `GET /api/v1/organizations/slug-available?slug=xxx` を叩く。
   * 形式不正・予約語・重複・未指定のいずれでも BE は常に 200 を返し、
   * `available=false` のとき `reason` に理由コードが入る。
   */
  async function checkOrganizationSlugAvailable(
    slug: string,
  ): Promise<SlugAvailabilityResponse> {
    const query = new URLSearchParams({ slug })
    const res = await api<{ data: SlugAvailabilityResponse }>(`/api/v1/organizations/slug-available?${query}`)
    return res.data
  }

  /**
   * 組織 slug をリネームする（BE #1542）。
   *
   * `PUT /api/v1/organizations/{currentSlug}/slug` を body `{ newSlug }` で叩く。
   * 認可は BE 側で ADMIN/DEPUTY 相当に限定される。
   *
   * - 200: 成功（`data.slug` に新 slug。`newSlug==現slug` なら no-op 200）
   * - 422: 形式不正 / 予約語
   * - 409: 重複（SLUG_ALREADY_TAKEN）/ 履歴予約（SLUG_RETIRED）
   *
   * 旧 slug は 301 解決用に履歴予約されるため、成功後は新 slug の URL へ遷移すること。
   */
  async function renameOrganizationSlug(currentSlug: string, newSlug: string) {
    return api<{ data: OrganizationResponse }>(`/api/v1/organizations/${currentSlug}/slug`, {
      method: 'PUT',
      body: { newSlug },
    })
  }

  /**
   * 組織 slug を解決する（旧 slug → 新 slug の 301 判定・BE #1542）。
   *
   * `GET /api/v1/public/organizations/slug-resolve?slug=xxx` を叩く（permitAll・レート制限）。
   * 名前など実データは返さず status / canonicalSlug のみ。
   */
  async function resolveOrganizationSlug(slug: string): Promise<SlugResolveResponse> {
    const query = new URLSearchParams({ slug })
    return api<SlugResolveResponse>(`/api/v1/public/organizations/slug-resolve?${query}`)
  }

  async function updateOrganization(orgSlug: string, body: Record<string, unknown>) {
    return api<{ data: OrganizationResponse }>(`/api/v1/organizations/${orgSlug}`, {
      method: 'PATCH',
      body,
    })
  }

  async function deleteOrganization(orgSlug: string) {
    return api(`/api/v1/organizations/${orgSlug}`, { method: 'DELETE' })
  }

  // === メンバー管理 ===
  async function getMembers(orgSlug: string, params?: { page?: number; size?: number }) {
    const query = new URLSearchParams()
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    return api<PagedData<MemberResponse>>(`/api/v1/organizations/${orgSlug}/members?${query}`)
  }

  /** 組織メンバー親タブの一覧／紹介ごとの最低閲覧ロール（CMP-260919-1140 Phase 1）。 */
  async function getMemberSubtabVisibility(orgSlug: string) {
    return api<{ data: MemberSubtabVisibilityResponse }>(
      `/api/v1/organizations/${orgSlug}/member-subtab-visibility`,
    )
  }

  async function changeRole(orgSlug: string, userId: number, roleId: number) {
    return api(`/api/v1/organizations/${orgSlug}/members/${userId}/role`, {
      method: 'PATCH',
      body: { roleId },
    })
  }

  async function removeMember(orgSlug: string, userId: number) {
    return api(`/api/v1/organizations/${orgSlug}/members/${userId}`, { method: 'DELETE' })
  }

  async function leaveOrganization(orgSlug: string) {
    return api(`/api/v1/organizations/${orgSlug}/me`, { method: 'DELETE' })
  }

  // === 招待トークン ===
  async function createInviteToken(
    orgSlug: string,
    body: { roleId: number; expiresIn: string | null; maxUses: number | null },
  ) {
    return api<{ data: InviteTokenIssuedResponse }>(`/api/v1/organizations/${orgSlug}/invite-tokens`, {
      method: 'POST',
      body,
    })
  }

  async function getInviteTokens(orgSlug: string) {
    return api<{ data: InviteTokenSummary[] }>(`/api/v1/organizations/${orgSlug}/invite-tokens`)
  }

  async function deleteInviteToken(orgSlug: string, tokenId: number) {
    return api(`/api/v1/organizations/${orgSlug}/invite-tokens/${tokenId}`, { method: 'DELETE' })
  }

  // === アーカイブ ===
  async function archiveOrganization(orgSlug: string) {
    return api(`/api/v1/organizations/${orgSlug}/archive`, { method: 'PATCH' })
  }

  async function unarchiveOrganization(orgSlug: string) {
    return api(`/api/v1/organizations/${orgSlug}/unarchive`, { method: 'PATCH' })
  }

  async function restoreOrganization(orgSlug: string) {
    return api(`/api/v1/organizations/${orgSlug}/restore`, { method: 'PATCH' })
  }

  // === 全メンバー一覧 ===
  async function getAllMembers(orgSlug: string) {
    return api<{ data: MemberResponse[] }>(`/api/v1/organizations/${orgSlug}/members/all`)
  }

  // === フォロー（SUPPORTER） ===
  async function followOrganization(orgSlug: string) {
    return api(`/api/v1/organizations/${orgSlug}/follow`, { method: 'POST' })
  }

  async function unfollowOrganization(orgSlug: string) {
    return api(`/api/v1/organizations/${orgSlug}/follow`, { method: 'DELETE' })
  }

  async function getFollowStatus(orgSlug: string) {
    return api<{ data: FollowStatusResponse }>(`/api/v1/organizations/${orgSlug}/follow/status`)
  }

  // === サポーター管理（管理者） ===
  async function getSupporters(orgSlug: string, params?: { page?: number; size?: number }) {
    const query = new URLSearchParams()
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 50))
    return api<PagedData<SupporterResponse>>(`/api/v1/organizations/${orgSlug}/supporters?${query}`)
  }

  async function getSupporterApplications(
    orgSlug: string,
    params?: { page?: number; size?: number; status?: 'PENDING' | 'APPROVED' | 'REJECTED' },
  ) {
    const query = new URLSearchParams()
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 50))
    // 状態の絞り込み（CMP-261010-1127 AC-22）。省略すれば全状態（現行どおり）
    if (params?.status) query.set('status', params.status)
    return api<PagedData<SupporterApplicationResponse>>(
      `/api/v1/organizations/${orgSlug}/supporter-applications?${query}`,
    )
  }

  async function approveSupporterApplication(orgSlug: string, applicationId: number) {
    return api(`/api/v1/organizations/${orgSlug}/supporter-applications/${applicationId}/approve`, {
      method: 'POST',
    })
  }

  async function rejectSupporterApplication(orgSlug: string, applicationId: number) {
    return api(`/api/v1/organizations/${orgSlug}/supporter-applications/${applicationId}/reject`, {
      method: 'POST',
    })
  }

  async function bulkApproveSupporterApplications(orgSlug: string, applicationIds: number[]) {
    return api(`/api/v1/organizations/${orgSlug}/supporter-applications/bulk-approve`, {
      method: 'POST',
      body: { applicationIds },
    })
  }

  async function getSupporterSettings(orgSlug: string) {
    return api<{ data: SupporterSettings }>(`/api/v1/organizations/${orgSlug}/supporter-settings`)
  }

  async function updateSupporterSettings(orgSlug: string, body: Partial<SupporterSettings>) {
    return api<{ data: SupporterSettings }>(`/api/v1/organizations/${orgSlug}/supporter-settings`, {
      method: 'PUT',
      body,
    })
  }

  // === 権限グループ管理 ===
  async function getPermissionGroups(orgSlug: string) {
    return api<{ data: PermissionGroupResponse[] }>(
      `/api/v1/organizations/${orgSlug}/permission-groups`,
    )
  }

  /** 版付き（陣 A4-7 T8a）。表示版は一覧と一緒に持ち、割当・更新の保存に添える。 */
  async function getPermissionGroupsWithView(orgSlug: string) {
    return fetchWithView<{ data: PermissionGroupResponse[] }>(api, `/api/v1/organizations/${orgSlug}/permission-groups`)
  }

  async function createPermissionGroup(
    orgSlug: string,
    body: { name: string; targetRole: string; permissionIds: number[] },
    view: ExtendedScopeView | null = null,
  ) {
    return api<{ data: PermissionGroupResponse }>(
      `/api/v1/organizations/${orgSlug}/permission-groups`,
      { method: 'POST', body, ...extendedScopeViewHeaders(view) },
    )
  }

  async function updatePermissionGroup(
    orgSlug: string,
    groupId: number,
    body: { name: string; targetRole: string; permissionIds: number[] },
    view: ExtendedScopeView | null = null,
  ) {
    return api<{ data: PermissionGroupResponse }>(
      `/api/v1/organizations/${orgSlug}/permission-groups/${groupId}`,
      { method: 'PATCH', body, ...extendedScopeViewHeaders(view) },
    )
  }

  async function deletePermissionGroup(orgSlug: string, groupId: number) {
    return api(`/api/v1/organizations/${orgSlug}/permission-groups/${groupId}`, { method: 'DELETE' })
  }

  async function assignPermissionGroups(
    orgSlug: string,
    userId: number,
    groupIds: number[],
    view: ExtendedScopeView | null = null,
  ) {
    return api(`/api/v1/organizations/${orgSlug}/members/${userId}/permission-groups`, {
      method: 'PUT',
      body: { groupIds },
      ...extendedScopeViewHeaders(view),
    })
  }

  // === ブロック管理 ===
  async function getBlocks(orgSlug: string) {
    return api<{ data: BlockResponse[] }>(`/api/v1/organizations/${orgSlug}/blocks`)
  }

  async function createBlock(orgSlug: string, body: { userId: number; reason?: string }) {
    return api<{ data: BlockResponse }>(`/api/v1/organizations/${orgSlug}/blocks`, {
      method: 'POST',
      body,
    })
  }

  async function removeBlock(orgSlug: string, blockId: number) {
    return api(`/api/v1/organizations/${orgSlug}/blocks/${blockId}`, { method: 'DELETE' })
  }

  // === オーナー移譲（承諾型オファー・F04.12） ===
  // 旧 `transferOwnership`（即時型・body { newAdminUserId }）は廃止（設計書 03_business_logic.md M-4）。
  // 承諾型 2 ステップ API（打診 → 承諾/辞退/取消）へ全面移行し、body は camelCase `targetUserId` に統一する。

  /** オーナー委譲を打診する（PENDING オファーを作成。この時点ではロールは変わらない）。 */
  async function createOwnershipOffer(orgSlug: string, targetUserId: number) {
    const body: TransferOwnershipOfferCreateRequest = { targetUserId }
    return api<{ data: TransferOwnershipOfferResponse }>(
      `/api/v1/organizations/${orgSlug}/transfer-ownership-offers`,
      { method: 'POST', body },
    )
  }

  /** オファーを承諾する（＝委譲を実行。対象→ADMIN 昇格・発行者→MEMBER 降格）。指名相手本人のみ実行可。 */
  async function acceptOwnershipOffer(orgSlug: string, offerId: string) {
    return api<{ data: TransferOwnershipAcceptResponse }>(
      `/api/v1/organizations/${orgSlug}/transfer-ownership-offers/${offerId}/accept`,
      { method: 'POST' },
    )
  }

  /** オファーを辞退する（status=DECLINED。ロール不変）。指名相手本人のみ実行可。 */
  async function declineOwnershipOffer(orgSlug: string, offerId: string) {
    return api(`/api/v1/organizations/${orgSlug}/transfer-ownership-offers/${offerId}/decline`, {
      method: 'POST',
    })
  }

  /** オファーを取消す（status=CANCELLED。ロール不変）。発行者または当該組織 ADMIN のみ実行可。 */
  async function cancelOwnershipOffer(orgSlug: string, offerId: string) {
    return api(`/api/v1/organizations/${orgSlug}/transfer-ownership-offers/${offerId}`, {
      method: 'DELETE',
    })
  }

  /** 管理者向けに、組織内で有効な委譲打診（0 または 1 件）を取得する。 */
  async function getPendingOwnershipOffers(orgSlug: string) {
    return api<{ data: TransferOwnershipOfferResponse[] }>(
      `/api/v1/organizations/${orgSlug}/transfer-ownership-offers/pending`,
    )
  }

  // === アクセス要件 ===
  async function getAccessRequirements(orgSlug: string) {
    return api<{ data: Record<string, unknown> }>(
      `/api/v1/organizations/${orgSlug}/access-requirements`,
    )
  }

  async function updateAccessRequirements(orgSlug: string, body: Record<string, unknown>) {
    return api<{ data: Record<string, unknown> }>(
      `/api/v1/organizations/${orgSlug}/access-requirements`,
      { method: 'PUT', body },
    )
  }

  // === コンテンツ有料化設定 ===
  async function getContentPaymentGates(orgSlug: string) {
    return api<{
      data: Record<string, unknown>[]
      meta: { page: number; size: number; total: number; totalPages: number }
    }>(`/api/v1/organizations/${orgSlug}/content-payment-gates`)
  }

  async function updateContentPaymentGates(orgSlug: string, body: Record<string, unknown>) {
    return api(`/api/v1/organizations/${orgSlug}/content-payment-gates`, { method: 'PUT', body })
  }

  // === 組織内チーム一覧 ===
  async function getTeamsInOrg(orgSlug: string) {
    return api<{ data: TeamSummaryResponse[] }>(`/api/v1/organizations/${orgSlug}/teams`)
  }

  return {
    getOrganization,
    searchOrganizations,
    createOrganization,
    checkOrganizationSlugAvailable,
    renameOrganizationSlug,
    resolveOrganizationSlug,
    updateOrganization,
    deleteOrganization,
    getMembers,
    getMemberSubtabVisibility,
    changeRole,
    removeMember,
    leaveOrganization,
    createInviteToken,
    getInviteTokens,
    deleteInviteToken,
    archiveOrganization,
    unarchiveOrganization,
    restoreOrganization,
    getAllMembers,
    followOrganization,
    unfollowOrganization,
    getFollowStatus,
    getSupporters,
    getSupporterApplications,
    approveSupporterApplication,
    rejectSupporterApplication,
    bulkApproveSupporterApplications,
    getSupporterSettings,
    updateSupporterSettings,
    getPermissionGroups,
    getPermissionGroupsWithView,
    createPermissionGroup,
    updatePermissionGroup,
    deletePermissionGroup,
    assignPermissionGroups,
    getBlocks,
    createBlock,
    removeBlock,
    createOwnershipOffer,
    getPendingOwnershipOffers,
    acceptOwnershipOffer,
    declineOwnershipOffer,
    cancelOwnershipOffer,
    getAccessRequirements,
    updateAccessRequirements,
    getContentPaymentGates,
    updateContentPaymentGates,
    getTeamsInOrg,
    handleApiError,
  }
}
