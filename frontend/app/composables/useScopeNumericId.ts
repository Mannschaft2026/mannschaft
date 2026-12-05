/**
 * 画面の URL 識別子（team / organization の slug もしくは数値文字列）を、API へ渡す **数値の内部 ID** へ解決する
 * （CMP-261126-1100）。
 *
 * BE は slug を解決するのを「パスの `/teams/{x}` `/organizations/{x}` 直後」だけに限っている。
 * クエリ（`?scopeId=` / `?teamId=` / `?organizationId=`）・ヘッダ（`X-Organization-Id`）・種類が変数のパス
 * （`/scopes/{type}/{id}`、`/{scope}/{id}`）には数値 ID しか送れない（非数値は 400）。画面のアドレス欄の slug は
 * そのままで、API 呼び出しの直前にここで数値へ解決して渡す。
 *
 * - 数値（または数値文字列）はそのまま返す（API 往復なし）。
 * - slug は team / organization の詳細 API の `numericId` で解決する。同一 slug は 1 回だけ解決する
 *   （並行呼び出しは同じ Promise を共有）。失敗は保持せず、握りつぶさず例外にする。
 */
export function useScopeNumericId() {
  const teamApi = useTeamApi()
  const organizationApi = useOrganizationApi()
  const pendingByKey = new Map<string, Promise<number>>()

  function asNumeric(ref: string | number): number | null {
    if (typeof ref === 'number') return Number.isSafeInteger(ref) && ref > 0 ? ref : null
    return /^\d+$/.test(ref) && Number.isSafeInteger(Number(ref)) && Number(ref) > 0 ? Number(ref) : null
  }

  function toScopeType(raw: string): 'TEAM' | 'ORGANIZATION' {
    if (/^teams?$/i.test(raw)) return 'TEAM'
    if (/^organizations?$/i.test(raw)) return 'ORGANIZATION'
    throw new Error(`Unsupported scope type for numeric ID resolution: ${raw}`)
  }

  async function fetchNumericId(scopeType: 'TEAM' | 'ORGANIZATION', slug: string): Promise<number> {
    const detail =
      scopeType === 'TEAM'
        ? (await teamApi.getTeam(slug)).data
        : (await organizationApi.getOrganization(slug)).data
    const id = detail.numericId
    if (id === undefined || !Number.isSafeInteger(id) || id <= 0) {
      throw new Error(`${scopeType} numericId is unavailable: ${slug}`)
    }
    return id
  }

  /**
   * @param scopeTypeRaw スコープ種別。`TEAM` / `team` / `teams` はチーム、`ORGANIZATION` / `organization` / `organizations` は組織。
   *                     それ以外（`PERSONAL` 等）は黙って組織扱いにせず例外にする
   * @param scopeRef     slug もしくは数値（文字列可）
   */
  async function resolveScopeNumericId(
    scopeTypeRaw: string,
    scopeRef: string | number,
  ): Promise<number> {
    const scopeType = toScopeType(scopeTypeRaw)
    const numeric = asNumeric(scopeRef)
    if (numeric !== null) return numeric
    const slug = String(scopeRef)
    const key = `${scopeType}:${slug}`
    let pending = pendingByKey.get(key)
    if (!pending) {
      pending = fetchNumericId(scopeType, slug)
      pendingByKey.set(key, pending)
      pending.catch(() => pendingByKey.delete(key))
    }
    return await pending
  }

  const resolveTeamNumericId = (teamRef: string | number) => resolveScopeNumericId('TEAM', teamRef)
  const resolveOrgNumericId = (orgRef: string | number) => resolveScopeNumericId('ORGANIZATION', orgRef)

  return { resolveScopeNumericId, resolveTeamNumericId, resolveOrgNumericId }
}
