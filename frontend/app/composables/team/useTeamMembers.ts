import { extendedScopeViewHeaders, fetchWithView, type ExtendedScopeView } from '~/constants/extendedScopeView'
import type { components } from '~/types/generated'
import type { MemberResponse } from '~/types/member'

/** チームの権限グループ（生成型 PermissionGroupResponse の必須項目を確定させた形）。 */
export type TeamPermissionGroup = Required<
  Pick<components['schemas']['PermissionGroupResponse'], 'id' | 'name' | 'permissions'>
> & Pick<components['schemas']['PermissionGroupResponse'], 'targetRole' | 'createdAt' | 'retainedByExtendedScope' | 'restrictedByExtendedScope'> & {
  /** ADMIN 専用権限を含むか（生成型の差し替え前の暫定。BE の PermissionGroupResponse.containsAdminOnlyPermission）。 */
  containsAdminOnlyPermission?: boolean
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

interface PagedData<T> {
  data: T[]
  meta: {
    page: number
    size: number
    /**
     * 総件数。BE の `PagedResponse.PageMeta` が実際に送るのはこのフィールド
     * （`{ total, page, size, totalPages }`）。
     * 併記されている `totalElements` は BE が送っていないため実行時は undefined になる。
     */
    total?: number
    /** 旧互換の名前。BE の PagedResponse は送らない（型の互換性のために残っている）。 */
    totalElements?: number
    totalPages: number
  }
}

/**
 * チームメンバー管理・招待トークン・権限グループを扱うサブ composable。
 *
 * useTeamApi を分割した責務マップのうち「メンバー / 招待 / 権限グループ」を担当する。
 * 公開関数のシグネチャは元の useTeamApi と同一を維持している。
 */
export function useTeamMembers() {
  const api = useApi()

  // === メンバー管理 ===
  async function getMembers(teamSlug: string, params?: { page?: number; size?: number }) {
    const query = new URLSearchParams()
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 20))
    return api<PagedData<MemberResponse>>(`/api/v1/teams/${teamSlug}/members?${query}`)
  }

  /**
   * チームの全メンバーを 1 リクエストで取得する（CMP-260912-1525）。
   *
   * ページング経路（{@link getMembers}）はページ要求ごとに BE が所属情報を全件走査するため、
   * 全員を必要とする画面が全ページをめくると総処理量がメンバー数の二乗になる。
   * 全員が要る画面はこちらを使い、走査を 1 回に固定すること。
   * 画面内でのページ送りが要る場合は、取得済みの配列をクライアント側で切り出す。
   */
  async function getAllMembers(teamSlug: string) {
    return api<{ data: MemberResponse[] }>(`/api/v1/teams/${teamSlug}/members/all`)
  }

  async function changeRole(teamSlug: string, userId: number, roleId: number) {
    return api(`/api/v1/teams/${teamSlug}/members/${userId}/role`, {
      method: 'PATCH',
      body: { roleId },
    })
  }

  async function removeMember(teamSlug: string, userId: number) {
    return api(`/api/v1/teams/${teamSlug}/members/${userId}`, { method: 'DELETE' })
  }

  async function leaveTeam(teamSlug: string) {
    return api(`/api/v1/teams/${teamSlug}/me`, { method: 'DELETE' })
  }

  // === 招待トークン ===
  async function createInviteToken(
    teamSlug: string,
    body: { roleId: number; expiresIn: string | null; maxUses: number | null },
  ) {
    return api<{ data: InviteTokenIssuedResponse }>(`/api/v1/teams/${teamSlug}/invite-tokens`, {
      method: 'POST',
      body,
    })
  }

  async function getInviteTokens(teamSlug: string) {
    return api<{ data: InviteTokenSummary[] }>(`/api/v1/teams/${teamSlug}/invite-tokens`)
  }

  async function deleteInviteToken(teamSlug: string, tokenId: number) {
    return api(`/api/v1/teams/${teamSlug}/invite-tokens/${tokenId}`, { method: 'DELETE' })
  }

  // === 権限グループ管理 ===
  async function getPermissionGroups(teamSlug: string) {
    return api<{ data: TeamPermissionGroup[] }>(`/api/v1/teams/${teamSlug}/permission-groups`)
  }

  /** BE（PermissionGroupRequest）は権限名ではなく permissionIds と targetRole を受け取る。 */
  /** 版付き（陣 A4-7 T8a）。表示版は一覧と一緒に持ち、割当・更新の保存に添える。 */
  async function getPermissionGroupsWithView(teamSlug: string) {
    return fetchWithView<{ data: TeamPermissionGroup[] }>(api, `/api/v1/teams/${teamSlug}/permission-groups`)
  }

  async function createPermissionGroup(
    teamSlug: string,
    body: { name: string; targetRole: string; permissionIds: number[] },
    view: ExtendedScopeView | null = null,
  ) {
    return api(`/api/v1/teams/${teamSlug}/permission-groups`, { method: 'POST', body, ...extendedScopeViewHeaders(view) })
  }

  async function updatePermissionGroup(
    teamSlug: string,
    groupId: number,
    body: { name: string; targetRole: string; permissionIds: number[] },
    view: ExtendedScopeView | null = null,
  ) {
    return api(`/api/v1/teams/${teamSlug}/permission-groups/${groupId}`, {
      method: 'PATCH',
      body,
      ...extendedScopeViewHeaders(view),
    })
  }

  async function deletePermissionGroup(teamSlug: string, groupId: number) {
    return api(`/api/v1/teams/${teamSlug}/permission-groups/${groupId}`, { method: 'DELETE' })
  }

  async function assignPermissionGroups(
    teamSlug: string,
    userId: number,
    groupIds: number[],
    view: ExtendedScopeView | null = null,
  ) {
    return api(`/api/v1/teams/${teamSlug}/members/${userId}/permission-groups`, {
      method: 'PUT',
      body: { groupIds },
      ...extendedScopeViewHeaders(view),
    })
  }

  return {
    getMembers,
    getAllMembers,
    changeRole,
    removeMember,
    leaveTeam,
    createInviteToken,
    getInviteTokens,
    deleteInviteToken,
    getPermissionGroups,
    getPermissionGroupsWithView,
    createPermissionGroup,
    updatePermissionGroup,
    deletePermissionGroup,
    assignPermissionGroups,
  }
}
