import type { ComputedRef } from 'vue'
import type { RouteLocationRaw } from 'vue-router'
import { isLinkTargetOpen } from '~/constants/featureGates'

/**
 * 範囲内の画面から範囲外（先行リリースの閉鎖先・未公開機能）への導線を出してよいかを判定する共通部品
 * （先行リリース A4-2。CMP-261201-2347）。
 *
 * 導線（リンク・タブ・カード・ナビ項目）を出し分ける判定は、必ずこの composable（または `<GuardedLink>`）を通す。
 * 画面ごとに機能別キーの解決・閉鎖表の照合・`isEnabled` を組み合わせると、判定の追加（例: 範囲外の閉鎖）の
 * たびに全出口を直す必要があり、1 か所の漏れが「押すと閉鎖表示になる導線」として残るため。
 *
 * 判定そのものは純関数 `isLinkTargetOpen`（`~/constants/featureGates`）で、route 層の feature-gate ミドルウェアが通す先とそろえる:
 * - 閉鎖表に当たるパスは閉鎖キーが開のときだけ出す。未取得・取得失敗（`unknown`）は隠す（fail-closed）
 * - 機能別キー（GATE_ROUTE_MAP）に当たるパスはそのキーが ON のときだけ出す
 *
 * 閉鎖状態は起動時プラグイン（`plugins/extended-scope-closure.ts`）が SSR・クライアントの両方で取る。
 * 判定は pinia の state を読むので、`computed` やテンプレートの中で呼べば状態の確定に追従する。
 */

/** `https:`・`mailto:`・`//host` のようなアプリ外の URL か。 */
function isExternal(target: string): boolean {
  return /^[a-z][a-z0-9+.-]*:/i.test(target) || target.startsWith('//')
}

/** クエリとハッシュを落としてパス部分だけにする。 */
function stripQueryAndHash(target: string): string {
  const cut = target.search(/[?#]/)
  return cut === -1 ? target : target.slice(0, cut)
}

export function useRouteAvailability() {
  const store = useFeatureFlagStore()

  /**
   * 判定対象のパスを得る。アプリ外の URL は `null`（判定対象外）。
   * 名前付きルート・相対パスはルーターで解決する。
   */
  function resolvePath(to: string | RouteLocationRaw): string | null {
    if (typeof to === 'string') {
      if (isExternal(to)) return null
      if (to.startsWith('/')) return stripQueryAndHash(to)
      return useRouter().resolve(to).path
    }
    if ('path' in to && typeof to.path === 'string' && to.path.startsWith('/')) return to.path
    return useRouter().resolve(to).path
  }

  /**
   * 遷移先への導線を出してよいか。閉鎖中・閉鎖状態が未取得・機能別キーが OFF の先には `false`。
   * アプリ外の URL は対象外なので `true`。
   */
  function isRouteAvailable(to: string | RouteLocationRaw): boolean {
    const path = resolvePath(to)
    if (path === null) return true
    return isLinkTargetOpen({
      path,
      closure: store.closureState,
      enabled: (gateKey) => store.isEnabled(gateKey),
    })
  }

  /** 導線の配列から、出してよい項目だけを順序を保って返す。 */
  function filterAvailable<T>(
    items: readonly T[],
    getPath: (item: T) => string | RouteLocationRaw,
  ): T[] {
    return items.filter((item) => isRouteAvailable(getPath(item)))
  }

  return { isRouteAvailable, filterAvailable }
}

/**
 * 先行リリースの範囲外機能が開いているか（閉鎖キーの状態が `open` のときだけ `true`）。
 *
 * リンク以外の範囲外要素（ボタン・取得処理・部品の出し分け）の判定に使う。未取得・取得失敗・閉は `false`（fail-closed）。
 * 閉鎖状態は匿名で読める公開 API 由来なので、未ログインの画面でも使える。
 */
export function useExtendedScopeOpen(): ComputedRef<boolean> {
  const store = useFeatureFlagStore()
  return computed(() => store.closureState === 'open')
}
