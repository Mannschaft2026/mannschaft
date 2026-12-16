import type { MaybeRefOrGetter } from 'vue'

/**
 * サイドバー（TeamSidebar / OrganizationSidebar）の /admin/* 項目のための数値スコープ ID の解決（CMP-260902-1016）。
 *
 * - 数値 ID は `useAlignedScopeNumericId` で解決し、current がこのスコープに揃っている間だけ返す（AC-7）。
 * - 所属一覧の取得失敗は、通知だけで項目を消さず `loadError` として保持し、`retry` で同じスコープを取り直せる
 *   （AC-10。Codex6 P2-b。権限・モジュールの取得が成功していても、所属一覧だけ失敗すると /admin/* 項目が消えるため）。
 * - 古い応答は捨てる: 取得中にスコープ（slug）が変わった・後から別の取得を始めた・破棄された場合、
 *   その応答でエラー状態を書き換えない。
 */
export function useSidebarAdminMenuScope(scopeType: 'team' | 'organization', slug: MaybeRefOrGetter<string>) {
  const { alignedNumericScopeId, ensureLoaded } = useAlignedScopeNumericId(scopeType, slug)
  const loadError = ref<unknown>(null)

  let latestRequest = 0
  let disposed = false
  onScopeDispose(() => {
    disposed = true
  })

  async function resolveNumericScopeId(): Promise<void> {
    const request = ++latestRequest
    const requestedSlug = toValue(slug)
    loadError.value = null
    const result = await ensureLoaded()
    if (disposed || request !== latestRequest || toValue(slug) !== requestedSlug) return
    loadError.value = result.ok ? null : result.error
  }

  onMounted(resolveNumericScopeId)
  watch(() => toValue(slug), resolveNumericScopeId)

  return { alignedNumericScopeId, loadError, retry: resolveNumericScopeId }
}
