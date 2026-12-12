/** 所属スコープの slug → 数値 ID 解決に必要な最小フィールド。 */
interface MembershipItem {
  id: number
  slug: string
}

function isMembershipItem(item: unknown): item is MembershipItem {
  if (typeof item !== 'object' || item === null) return false
  const { id, slug } = item as Partial<MembershipItem>
  return (
    typeof id === 'number' &&
    Number.isSafeInteger(id) &&
    id > 0 &&
    typeof slug === 'string' &&
    slug.length > 0
  )
}

/**
 * 活動記録のスコープ識別子（team/org の slug もしくは数値文字列）から **数値 DB id** を解決する。
 *
 * <p>活動記録の作成 API（{@code POST /api/v1/activities?scope_id=..}）は数値 DB id（Long）を要求するが、
 * 画面は URL slug を持つ。team は {@code GET /api/v1/me/teams}、org は {@code GET /api/v1/me/organizations}
 * （いずれも {@code id} が数値・{@code slug} 付き）を引いて当該スコープの数値 id を得る。</p>
 *
 * <p>数値文字列が渡された場合は API 往復を省いて {@code Number()} で数値化して返す。
 * 取得に成功して該当なし（未所属）のときだけ null を返す。取得に失敗したときは例外を投げる
 * （呼び出し側で try/catch し、エラー表示と再試行を出す）。</p>
 */
export function useActivityScopeId() {
  const api = useApi()

  async function resolveScopeId(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeRef: string,
    { requireMembershipList = false }: { requireMembershipList?: boolean } = {},
  ): Promise<number | null> {
    const numeric = Number(scopeRef)
    if (Number.isInteger(numeric) && numeric > 0 && String(numeric) === scopeRef) {
      return numeric
    }
    const endpoint = scopeType === 'TEAM' ? '/api/v1/me/teams' : '/api/v1/me/organizations'
    const res = await api<{ data: MembershipItem[] }>(endpoint)
    // 一覧表示では形式不正を対象スコープへの未所属と見なさない。既存呼び出し元は従来契約のまま。
    if (requireMembershipList && (!Array.isArray(res?.data) || !res.data.every(isMembershipItem))) {
      throw new Error('所属一覧の応答形式が不正です')
    }
    const item = (res.data ?? []).find(({ slug }) => slug === scopeRef)
    return item ? item.id : null
  }

  return { resolveScopeId }
}
