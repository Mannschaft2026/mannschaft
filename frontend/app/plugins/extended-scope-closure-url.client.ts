import { createClosedRouteUrlKeeper } from '~/utils/closedRouteUrl'

/**
 * 先行リリースの範囲外ルート閉鎖（A4-1。CMP-261201-2347）: SPA 内遷移の閉鎖表示中、アドレスバーの URL を
 * 閉鎖したページに合わせる。理由と方式は `~/utils/closedRouteUrl` を参照。
 *
 * 戻る／進むは 2 段で受ける。
 * - 前段: vue-router の履歴リスナー（`router.options.history.listen`）。vue-router 自身の遷移開始と同じ同期処理の中で
 *   呼ばれるので、guard の失敗（マイクロタスク）より必ず先に来る。window の popstate リスナーでは、capture 指定でも
 *   vue-router の処理と guard の失敗の後になる（実機で観測）ため使えない。巻き戻し（listeners を止めた go）では呼ばれない。
 * - 後段: window の popstate リスナー（vue-router の window リスナーより後に登録されるので、その後に走る）。
 */
export default defineNuxtPlugin(() => {
  const router = useRouter()
  const keeper = createClosedRouteUrlKeeper(router.options.history)

  router.options.history.listen(() => keeper.onPopStateStart())
  window.addEventListener('popstate', () => keeper.onPopStateEnd())
  router.afterEach(() => keeper.onNavigationSettled())
  router.onError((error, to) => keeper.onNavigationError(error, to.fullPath))
})
