import { fetchWithView, type Viewed } from '~/composables/useExtendedScopeView'
import type { components } from '~/types/generated'

/** チーム／組織の機能カタログ（生成型）。team/org で item の trialExpiresAt 有無が異なる。 */
export type ModuleCatalog =
  | components['schemas']['TeamModuleCatalog']
  | components['schemas']['OrgModuleCatalog']

/** カタログ要素（定義＋有効状態）。team/org のユニオン。 */
export type ModuleCatalogItem =
  | NonNullable<components['schemas']['TeamModuleCatalog']['modules']>[number]
  | NonNullable<components['schemas']['OrgModuleCatalog']['modules']>[number]

/** 管理者ダッシュボードの集計（生成型）。openReports は通報機能の閉鎖中は項目ごと無い。 */
export type AdminDashboardSummary = components['schemas']['AdminDashboardResponse']

/** 運営ダッシュボードの集計（生成型）。openFeedbacks は運営宛ての目安箱の未対応件数。 */
export type SystemAdminDashboardSummary = components['schemas']['SystemAdminDashboardResponse']

type ModuleListEntry = { moduleId: number; moduleName: string; moduleSlug: string; isEnabled: boolean }

function toModuleListItems(modules: ModuleListEntry[]) {
  return modules.map((m) => ({
    moduleId: String(m.moduleId),
    name: m.moduleName,
    enabled: m.isEnabled,
  }))
}

export function useAdminDashboardApi() {
  const api = useApi()

  function scopeBase(scopeType: 'team' | 'organization', scopeId: string) {
    return scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
  }

  async function getDashboard(scopeType: 'team' | 'organization', scopeId: string) {
    const res = await api<{ data: AdminDashboardSummary }>('/api/v1/admin/dashboard', {
      query: { scopeType: scopeType === 'team' ? 'TEAM' : 'ORGANIZATION', scopeId: Number(scopeId) },
    })
    return res.data
  }

  async function getSystemDashboard() {
    const res = await api<{ data: SystemAdminDashboardSummary }>('/api/v1/system-admin/dashboard')
    return res.data
  }

  async function listModules(scopeType: 'team' | 'organization', scopeId: string) {
    const res = await api<{ data: ModuleListEntry[] }>(`${scopeBase(scopeType, scopeId)}/modules`)
    return toModuleListItems(res.data)
  }

  /** {@link listModules} の版付き。表示版は BE が範囲外を隠した時点の開閉。 */
  async function listModulesWithView(
    scopeType: 'team' | 'organization',
    scopeId: string,
  ): Promise<Viewed<ReturnType<typeof toModuleListItems>>> {
    const res = await fetchWithView<{ data: ModuleListEntry[] }>(
      api,
      `${scopeBase(scopeType, scopeId)}/modules`,
    )
    return { data: toModuleListItems(res.data.data), view: res.view }
  }

  /**
   * 機能カタログ取得（全モジュール定義＋このスコープの有効状態）。
   * GET /api/v1/teams|organizations/{slug}/modules/catalog
   * team は ApiResponseTeamModuleCatalog、org は ApiResponseOrgModuleCatalog を返す。
   */
  async function getModuleCatalog(
    scopeType: 'team' | 'organization',
    scopeId: string,
  ): Promise<ModuleCatalog> {
    const res = await api<{ data: ModuleCatalog }>(
      `${scopeBase(scopeType, scopeId)}/modules/catalog`,
    )
    return res.data
  }

  /** {@link getModuleCatalog} の版付き。 */
  async function getModuleCatalogWithView(
    scopeType: 'team' | 'organization',
    scopeId: string,
  ): Promise<Viewed<ModuleCatalog>> {
    const res = await fetchWithView<{ data: ModuleCatalog }>(
      api,
      `${scopeBase(scopeType, scopeId)}/modules/catalog`,
    )
    return { data: res.data.data, view: res.view }
  }

  async function toggleModule(
    scopeType: 'team' | 'organization',
    scopeId: string,
    moduleId: string,
    enabled: boolean,
  ) {
    const id = Number(moduleId)
    await api(`${scopeBase(scopeType, scopeId)}/modules/${id}/toggle`, {
      method: 'PATCH',
      body: { moduleId: id, enabled },
    })
  }

  return {
    getDashboard,
    getSystemDashboard,
    listModules,
    listModulesWithView,
    getModuleCatalog,
    getModuleCatalogWithView,
    toggleModule,
  }
}
