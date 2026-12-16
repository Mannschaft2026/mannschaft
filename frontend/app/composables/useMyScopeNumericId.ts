import type { MaybeRefOrGetter } from 'vue'

/**
 * スコープ（チーム・組織）の数値 ID を、所属一覧（GET /api/v1/me/teams・/api/v1/me/organizations）から slug で解決する
 * （CMP-260902-1016）。/admin/* 画面は現在スコープの数値 ID で動く（API へスコープ ID を slug で送らない。
 * FRONTEND_CODING_CONVENTION.md）ため、管理メニュー・サイドバーが数値 ID を必要とする。
 *
 * 所属一覧は既存のストア（useTeamStore / useOrganizationStore）を共有し、進行中の取得は 1 本にまとまる。
 * 一覧に slug が無い・id が正の安全整数でない場合は null（slug を数値 ID の代わりに流さない）。
 */
export interface ScopeNumericIdEntry {
  numericScopeId: number | null
  name: string
}

export type EnsureScopeNumericIdResult = { ok: true } | { ok: false, error: unknown }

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

  /** 一覧に slug が無いときだけ所属一覧を取得する（取得済みなら API を呼ばない）。失敗は呼び出し元へ返す。 */
  async function ensureLoaded(): Promise<EnsureScopeNumericIdResult> {
    if (entry.value !== null) return { ok: true }
    if (scopeType === 'team') return await teamStore.fetchMyTeamsShared()
    return await organizationStore.fetchMyOrganizationsWithResult()
  }

  return { numericScopeId, scopeName: computed(() => entry.value?.name ?? ''), ensureLoaded }
}
