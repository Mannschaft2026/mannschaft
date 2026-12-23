import type { MaybeRefOrGetter } from 'vue'

/**
 * サイドバー（TeamSidebar / OrganizationSidebar）の /admin/* 項目のための数値スコープ ID の解決（CMP-260902-1016）。
 *
 * - 数値 ID は `useAlignedScopeNumericId` で解決し、current がこのスコープに揃っている間だけ返す（AC-7）。
 * - 所属一覧の取得失敗は、通知だけで項目を消さず `loadError` として出し、`retry` で取り直せる（AC-10。Codex6 P2-b）。
 * - `loadError` はサイドバー自身の取得結果ではなく、所属一覧ストアの最新の取得成否から導く（Codex7 P2-a）。
 *   別経路（ScopeNavDropdown 等）の再取得が失敗して /admin/* 項目が消えればエラーと再試行を出し、
 *   別経路の取得で復旧すればエラーも消す。古い応答はストアが世代（fetchRequestId）で捨てる。
 */
export function useSidebarAdminMenuScope(scopeType: 'team' | 'organization', slug: MaybeRefOrGetter<string>) {
  const { alignedNumericScopeId, loadError, ensureLoaded } = useAlignedScopeNumericId(scopeType, slug)

  async function retry(): Promise<void> {
    // 成否は loadError（ストアの最新の取得成否）へ反映される。
    await ensureLoaded()
  }

  onMounted(retry)
  watch(() => toValue(slug), retry)

  return { alignedNumericScopeId, loadError, retry }
}
