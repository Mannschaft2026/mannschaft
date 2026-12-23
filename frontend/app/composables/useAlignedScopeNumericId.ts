import type { MaybeRefOrGetter } from 'vue'
import { parseScopeRoute } from '~/composables/useScopeRouteSync'

/**
 * 管理メニュー（設定ハブ・サイドバー）が /admin/* 画面へのリンクを出すための数値スコープ ID を、
 * 「現在スコープ（useScopeStore().current）がそのスコープに揃っていること」を確認したうえで返す（CMP-260902-1016 AC-7）。
 *
 * /admin/* 画面の多くは useScopeStore().current を読んで操作対象を決める。リンクを出す側のスコープと current が
 * 食い違ったまま遷移させると「別団体の設定を操作する」誤操作になるため、次の 2 点を 1 か所で守る。
 *
 * - 同期: 数値 ID が確定・変化したら（所属一覧の取得がどの経路で成功しても）current をこのスコープへ揃える。
 *   書き込む直前に、呼び出し元が破棄されていないこと・現在のルート（URL のスコープ種別と slug）がこのスコープで
 *   あることを照合する（plugins/scope.client.ts と同じ原則。遅れて届いた応答が別団体へ同期済みの current と
 *   localStorage を巻き戻さない）。
 * - 表示: current が「このスコープの種別＋数値 ID」と一致している間だけ alignedNumericScopeId を返す。
 *   一致を確認できない間は null（/admin/* 項目を出さない。slug を数値 ID の代わりにも使わない）。
 *
 * canAlign は書き込みの前提条件（例: 設定ハブは権限取得が済んでスコープ管理者と確認できたときだけ）。
 */
export function useAlignedScopeNumericId(
  scopeType: 'team' | 'organization',
  slug: MaybeRefOrGetter<string>,
  canAlign: () => boolean = () => true,
) {
  const scopeStore = useScopeStore()
  const router = useRouter()
  const { numericScopeId, scopeName, loadError, ensureLoaded } = useMyScopeNumericId(scopeType, slug)

  let disposed = false
  onScopeDispose(() => {
    disposed = true
  })

  const alignedNumericScopeId = computed<number | null>(() => {
    const id = numericScopeId.value
    if (id === null) return null
    const current = scopeStore.current
    return current.type === scopeType && current.id === String(id) ? id : null
  })

  function isRouteOnScope(): boolean {
    const route = parseScopeRoute(router.currentRoute.value.path)
    return route !== null && route.scopeType === scopeType && route.slug === toValue(slug)
  }

  /** 前提条件・ルート照合を通ったときだけ current をこのスコープへ揃える。 */
  function align(): void {
    // 現在スコープの永続化（localStorage）と URL 照合はクライアントだけの関心事。SSR では書き込まない。
    if (!import.meta.client || disposed || !canAlign() || !isRouteOnScope()) return
    const id = numericScopeId.value
    if (id === null || alignedNumericScopeId.value !== null) return
    if (scopeType === 'team') scopeStore.setTeamScope(id, scopeName.value)
    else scopeStore.setOrganizationScope(id, scopeName.value)
  }

  // 数値 ID の確定・変化（別経路の所属一覧再取得を含む）、前提条件の成立、ルートの変化に合わせて同期する。
  watch([numericScopeId, canAlign, () => router.currentRoute.value.path], align, { immediate: true })

  return { numericScopeId, alignedNumericScopeId, scopeName, loadError, ensureLoaded, align }
}
