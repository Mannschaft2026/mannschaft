/**
 * admin API の権限グループ（`/api/v1/admin/permission-groups`）。陣 A4-7 T8a（CMP-261217-2355）で `useAdminReportApi` から分けた。
 *
 * 同じファイルに範囲外の機能（通報など）の API があると、先行リリースのページ棚卸しがこの画面を「範囲内と範囲外が混在」と
 * 判定するため、権限グループだけを持つ。版付き（表示版を一覧と一緒に持ち、保存に添える）の扱いは `useExtendedScopeView` を参照。
 */
import { extendedScopeViewHeaders, fetchWithView, type ExtendedScopeView } from '~/constants/extendedScopeView'
import type { AdminApiScope } from '~/composables/useAdminReportApi'

/** admin API の権限グループ（一覧の 1 件）。 */
export interface AdminPermissionGroup {
  id: number
  name: string
  description: string | null
  permissions?: string[]
  memberCount?: number
  createdAt: string
  /** 範囲外機能の閉鎖中に、範囲外の権限を含むグループか（新しく割り当てられず、複製もできない）。 */
  restrictedByExtendedScope?: boolean
}

export interface AdminPermissionGroupBody {
  name?: string
  description?: string
  permissions?: string[]
  permissionKeys?: string[]
}

export function useAdminPermissionGroupApi() {
  const api = useApi()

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

  /** 版付き（陣 A4-7 T8a）。表示版は一覧と一緒に持ち、作成・更新・複製・割当の保存に添える。 */
  async function getPermissionGroupsWithView(scope: AdminApiScope) {
    return fetchWithView<{ data: AdminPermissionGroup[] }>(api, '/api/v1/admin/permission-groups', {
      query: scope,
    })
  }

  async function createPermissionGroup(
    scope: AdminApiScope,
    body: AdminPermissionGroupBody,
    view: ExtendedScopeView | null = null,
  ) {
    return api<{
      data: {
        id: number
        name: string
        description: string | null
        permissions: string[]
        createdAt: string
      }
    }>('/api/v1/admin/permission-groups', {
      method: 'POST',
      query: scope,
      body,
      ...extendedScopeViewHeaders(view),
    })
  }

  async function updatePermissionGroup(
    id: number,
    body: AdminPermissionGroupBody,
    view: ExtendedScopeView | null = null,
  ) {
    return api<{
      data: {
        id: number
        name: string
        description: string | null
        permissions: string[]
        createdAt: string
      }
    }>(`/api/v1/admin/permission-groups/${id}`, {
      method: 'PUT',
      body,
      ...extendedScopeViewHeaders(view),
    })
  }

  async function deletePermissionGroup(id: number) {
    return api(`/api/v1/admin/permission-groups/${id}`, { method: 'DELETE' })
  }

  async function assignPermissionGroup(
    scope: AdminApiScope,
    groupId: number,
    userId: number,
    view: ExtendedScopeView | null = null,
  ) {
    return api(`/api/v1/admin/permission-groups/${groupId}/assign/${userId}`, {
      method: 'PATCH',
      query: scope,
      ...extendedScopeViewHeaders(view),
    })
  }

  async function unassignPermissionGroup(
    scope: AdminApiScope,
    groupId: number,
    userId: number,
    view: ExtendedScopeView | null = null,
  ) {
    return api(`/api/v1/admin/permission-groups/${groupId}/unassign/${userId}`, {
      method: 'PATCH',
      query: scope,
      ...extendedScopeViewHeaders(view),
    })
  }

  async function duplicatePermissionGroup(groupId: number, view: ExtendedScopeView | null = null) {
    return api<{ data: string }>(`/api/v1/admin/permission-groups/${groupId}/duplicate`, {
      method: 'POST',
      ...extendedScopeViewHeaders(view),
    })
  }

  return {
    getPermissionGroups,
    getPermissionGroupsWithView,
    createPermissionGroup,
    updatePermissionGroup,
    deletePermissionGroup,
    assignPermissionGroup,
    unassignPermissionGroup,
    duplicatePermissionGroup,
  }
}
