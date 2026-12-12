import type { components } from '~/types/generated'

/** BE `BlogScopeSettingsResponse`（生成型が正準）。行が無いスコープは publicationAutoApprove=false・version=0。 */
export type BlogScopeSettings = components['schemas']['BlogScopeSettingsResponse']
/** BE `UpdateBlogScopeSettingsRequest`。version は直前の取得値（不一致は 409 CMS_009）。 */
export type UpdateBlogScopeSettingsRequest = components['schemas']['UpdateBlogScopeSettingsRequest']

export type BlogSettingsScopeType = 'team' | 'organization'

/**
 * チーム／組織のブログ設定（掲載申請の承認不要設定）API（CMP-261207-0833。F06.1 blog_scope_settings）。
 * BE: BlogScopeSettingsController。取得・更新ともスコープ管理者（ADMIN、MANAGE_CONTENT の DEPUTY_ADMIN）だけ。
 * scopeId は数値 ID と slug のどちらでもよい。
 */
export function useBlogScopeSettingsApi() {
  const api = useApi()

  function path(scopeType: BlogSettingsScopeType, scopeId: string) {
    const base = scopeType === 'team' ? '/api/v1/teams' : '/api/v1/organizations'
    return `${base}/${encodeURIComponent(scopeId)}/blog/settings`
  }

  async function getBlogScopeSettings(scopeType: BlogSettingsScopeType, scopeId: string) {
    const res = await api<{ data: BlogScopeSettings }>(path(scopeType, scopeId))
    return res.data
  }

  async function updateBlogScopeSettings(
    scopeType: BlogSettingsScopeType,
    scopeId: string,
    body: UpdateBlogScopeSettingsRequest,
  ) {
    const res = await api<{ data: BlogScopeSettings }>(path(scopeType, scopeId), { method: 'PUT', body })
    return res.data
  }

  return { getBlogScopeSettings, updateBlogScopeSettings }
}
