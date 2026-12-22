import type { MaybeRefOrGetter } from 'vue'

/**
 * スコープ（チーム・組織）の数値 ID を、所属一覧（GET /api/v1/me/teams・/api/v1/me/organizations）から slug で解決する
 * （CMP-260902-1016）。/admin/* 画面は現在スコープの数値 ID で動く（API へスコープ ID を slug で送らない。
 * FRONTEND_CODING_CONVENTION.md）ため、管理メニュー・サイドバーが数値 ID を必要とする。
 *
 * 所属一覧は既存のストア（useTeamStore / useOrganizationStore）を共有し、進行中の取得は 1 本にまとまる。
 * 識別子は slug か数値 ID の文字列（/teams/42/... でも解決する。slug 一致を先に試す。CMP-260902-1016 Codex10 P2-a）。
 * 一覧に該当が無い・id が正の安全整数でない場合は null（slug を数値 ID の代わりに流さない）。
 * 取得済みの判定は「有効な数値 ID が得られたか」で行う（id だけ壊れた一覧を取得済みとみなさない。AC-10）。
 *
 * 取得失敗（loadError）は、呼び出し元自身の ensureLoaded の結果ではなく、所属一覧ストアの「最新の取得の成否」
 * （lastFetchError。どの経路の取得でも更新され、古い応答はストアが捨てる）から導く（AC-10 Codex7 P2-a）。
 * 別経路（ScopeNavDropdown 等）の再取得が失敗して一覧が空になれば数値 ID と同時にエラーが立ち、
 * 別経路の取得で復旧すればエラーも消える（リンク表示とエラー表示が食い違わない）。
 */
export interface ScopeNumericIdEntry {
  numericScopeId: number | null
  name: string
  slug: string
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

/** ルートの識別子が正の安全整数の文字列（先頭ゼロ・符号・小数なし）なら、その数値を id に持つ所属を返す。 */
function findByNumericRef<T extends { id?: unknown }>(list: readonly T[], ref: string): T | undefined {
  if (!/^[1-9]\d*$/.test(ref)) return undefined
  const numeric = Number(ref)
  if (!Number.isSafeInteger(numeric)) return undefined
  return list.find(scope => scope.id === numeric)
}

export function useMyScopeNumericId(scopeType: 'team' | 'organization', slug: MaybeRefOrGetter<string>) {
  const teamStore = useTeamStore()
  const organizationStore = useOrganizationStore()

  const entry = computed<ScopeNumericIdEntry | null>(() => {
    const target = toValue(slug)
    const list: ReadonlyArray<{ id: number, slug: string, name: string }> = scopeType === 'team' ? teamStore.myTeams : organizationStore.myOrganizations
    // slug 一致を先に試し、無ければ数値 ID（正の安全整数の文字列）として所属一覧の id と照合する（Codex10 P2-a）。
    // /teams/42/admin/settings のように数値 ID で開かれても解決できる。数字だけの slug は BE の SlugValidator が
    // 禁止するため曖昧さは生じないが、万一あっても slug 一致を優先する。
    const found = list.find(scope => scope.slug === target) ?? findByNumericRef(list, target)
    return found ? { numericScopeId: asNumericId(found.id), name: found.name, slug: found.slug } : null
  })
  const numericScopeId = computed(() => entry.value?.numericScopeId ?? null)

  /**
   * 数値 ID を得られない理由（再試行可能なエラー）。無ければ null。
   * - 所属一覧の最新の取得が失敗している → その失敗
   * - 最新の一覧に slug はあるのに id が不正 → ScopeNumericIdUnresolvedError（取得中は取り直しの結果を待つ）
   * slug が一覧に無い（所属していない）のは失敗ではない。
   */
  const loadError = computed<unknown>(() => {
    const store = scopeType === 'team' ? teamStore : organizationStore
    if (store.lastFetchError !== null) return store.lastFetchError
    if (store.loading || entry.value === null || entry.value.numericScopeId !== null) return null
    return new ScopeNumericIdUnresolvedError(scopeType, toValue(slug))
  })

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

  return { numericScopeId, scopeSlug: computed(() => entry.value?.slug ?? null), scopeName: computed(() => entry.value?.name ?? ''), loadError, ensureLoaded }
}
