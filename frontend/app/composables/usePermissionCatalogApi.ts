/**
 * 権限カタログ API クライアント（F01.2 02_api_design.md の `GET /api/v1/permissions`・スコープの ADMIN+）。
 *
 * 権限グループの作成・更新で選べる権限（id・コード・表示名・付与できる対象ロール）を返す。
 * 旧 `adminOnlyGrantable` は撤去した（CMP-261211-1354: 権限グループの作成・更新は権限名を問わずスコープの ADMIN 本人だけ）。
 * 生成型（`types/generated`）は CI 成果物の差し替え待ちのため、一時的にここで局所型を定義する。
 * 生成後は `components['schemas']['PermissionCatalogItemResponse']` に寄せる。
 */
import { fetchWithView, type Viewed } from '~/constants/extendedScopeView'

export interface PermissionCatalogItem {
  id: number
  /** 権限名（コード。例: MANAGE_ORG_AFFILIATION）。 */
  name: string
  displayName: string
  scope: string
  /**
   * この権限を含められる権限グループの対象ロール（DEPUTY_ADMIN / MEMBER）。課金権限は DEPUTY_ADMIN のみ。
   * BE の作成・更新 API はこれに反する組合せを 400 で拒否する。旧 BE は返さない（undefined。制約なしとして扱う）。
   */
  assignableTargetRoles?: string[]
}

export function usePermissionCatalogApi() {
  const api = useApi()

  async function listPermissionCatalog(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: number): Promise<PermissionCatalogItem[]> {
    const res = await api<{ data?: PermissionCatalogItem[] }>(
      `/api/v1/permissions?scopeType=${scopeType}&scopeId=${scopeId}`,
    )
    return res.data ?? []
  }

  /** 版付き（陣 A4-7 T8a）。閉鎖中は範囲外の権限を返さないので、表示版を一緒に持って保存に添える。 */
  async function listPermissionCatalogWithView(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: number,
  ): Promise<Viewed<PermissionCatalogItem[]>> {
    const { data, view } = await fetchWithView<{ data?: PermissionCatalogItem[] }>(
      api,
      `/api/v1/permissions?scopeType=${scopeType}&scopeId=${scopeId}`,
    )
    return { data: data.data ?? [], view }
  }

  return { listPermissionCatalog, listPermissionCatalogWithView }
}
