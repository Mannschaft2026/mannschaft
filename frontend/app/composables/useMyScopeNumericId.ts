import type { MaybeRefOrGetter } from 'vue'

/**
 * スコープ（チーム・組織）の数値 ID を、所属一覧（GET /api/v1/me/teams・/api/v1/me/organizations）から slug で解決する
 * （CMP-260902-1016）。/admin/* 画面は現在スコープの数値 ID で動く（API へスコープ ID を slug で送らない。
 * FRONTEND_CODING_CONVENTION.md）ため、管理メニュー・サイドバーが数値 ID を必要とする。
 *
 * 所属一覧は既存のストア（useTeamStore / useOrganizationStore）を共有し、進行中の取得は 1 本にまとまる。
 * 一覧に slug が無い・id が正の安全整数でない場合は null（slug を数値 ID の代わりに流さない）。
 * 取得済みの判定は「有効な数値 ID が得られたか」で行う（id だけ壊れた一覧を取得済みとみなさない。AC-10）。
 */
export interface ScopeNumericIdEntry {
  numericScopeId: number | null
  name: string
}

export type EnsureScopeNumericIdResult = { ok: true } | { ok: false, error: unknown }

/**
 * 所属一覧を取り直しても、slug に対応する id が正の安全整数でなかった（0・負数・小数・非数値・欠落）。
 * 黙って /admin/* 項目を消さず、再試行可能なエラーとして呼び出し元が表示する（CMP-260902-1016 AC-10 Codex再検分P2）。
 */
export class ScopeNumericIdUnresolvedError extends Error {
  constructor(readonly scopeType: 'team' | 'organization', readonly slug: string) {
    super(`所属一覧の ${scopeType} '${slug}' の数値 ID が不正です`)
    this.name = 'ScopeNumericIdUnresolvedError'
  }
}

function asNumericId(value: unknown): number | null {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0 ? value : null
}

export function useMyScopeNumericId(scopeType: 'team' | 'organization', slug: MaybeRefOrGetter<string>) {
  const teamStore = useTeamStore()
  const organizationStore = useOrganizationStore()

  const entry = computed<ScopeNumericIdEntry | null>(() => {
    const target = toValue(slug)
    const list = scopeType === 'team' ? teamStore.myTeams : organizationStore.myOrganizations
    const found = list.find(scope => scope.slug === target)
    return found ? { numericScopeId: asNumericId(found.id), name: found.name } : null
  })
  const numericScopeId = computed(() => entry.value?.numericScopeId ?? null)

  /**
   * 有効な数値 ID（正の安全整数）が得られていないときだけ所属一覧を取得する（得られていれば API を呼ばない）。
   * 一覧に slug があっても id が不正なら取得済みとはみなさず取り直す。取り直しても slug はあるのに id が不正なら
   * ScopeNumericIdUnresolvedError を返す（再試行で再び取り直す）。slug が一覧に無い（所属していない）のは失敗ではない。
   * 取得そのものの失敗も呼び出し元へ返す。
   */
  async function ensureLoaded(): Promise<EnsureScopeNumericIdResult> {
    if (numericScopeId.value !== null) return { ok: true }
    const requestedSlug = toValue(slug)
    const result = scopeType === 'team'
      ? await teamStore.fetchMyTeamsShared()
      : await organizationStore.fetchMyOrganizationsWithResult()
    if (!result.ok) return result
    if (entry.value !== null && entry.value.numericScopeId === null && toValue(slug) === requestedSlug) {
      return { ok: false, error: new ScopeNumericIdUnresolvedError(scopeType, requestedSlug) }
    }
    return { ok: true }
  }

  return { numericScopeId, scopeName: computed(() => entry.value?.name ?? ''), ensureLoaded }
}
