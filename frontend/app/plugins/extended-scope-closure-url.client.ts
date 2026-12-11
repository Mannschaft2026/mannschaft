import { START_LOCATION } from 'vue-router'
import { createClosedRouteUrlKeeper, createRouteFullPathNormalizer } from '~/utils/closedRouteUrl'

/**
 * 先行リリースの範囲外ルート閉鎖（A4-1。CMP-261201-2347）: SPA 内遷移の閉鎖表示中、アドレスバーの URL を
 * 閉鎖したページに合わせる。理由と方式は `~/utils/closedRouteUrl` を参照。
 *
 * 配線の前提（崩すと戻る／進むの判定がずれる）:
 * - 前段 `onPopStateStart` は必ず `router.options.history.listen` で受ける。vue-router の popstate ハンドラ
 *   （`createWebHistory` 時に window へ登録済み）は、listen に登録された関数を同期の forEach で順に呼ぶ。
 *   vue-router 自身の遷移開始もその 1 つで、guard はその後のマイクロタスクで走るので、この listener は vue-router の
 *   listener の前後どちらに登録されても guard の失敗（onError）より先に呼ばれる。window の popstate リスナーは
 *   capture 指定でも vue-router のハンドラと guard の失敗の後になる（実機で観測）ので前段には使えない。
 *   vue-router が listeners を止めて行う巻き戻し（`go(-delta, false)`）と keeper 自身の go では呼ばれない。
 * - 後段 `onPopStateEnd` は window の popstate リスナー。vue-router のハンドラは router プラグイン（全プラグインより前）で
 *   登録済みなので、これはその後に走り、vue-router が更新した location・state を読める。巻き戻しでも呼ばれる。
 * - 比較は `createRouteFullPathNormalizer` で正規化した値どうしで行う。文字列の `router.resolve(path).fullPath` は
 *   正規化しない（`%20` のまま）ので使わない。生の URL と、オブジェクトで遷移した to.fullPath（`+`）がずれるため。
 * - 初回ナビゲーション（from が START_LOCATION）の閉鎖は URL が既に遷移先を指しているので触らない。直打ちでは
 *   Nuxt が app:created で `router.replace({ ...初回ルート, force: true })` をやり直し、こちらは from が START_LOCATION
 *   でないまま閉鎖するが、URL が既に遷移先なので正規化した比較で積まない。
 */
export default defineNuxtPlugin(() => {
  const router = useRouter()
  const keeper = createClosedRouteUrlKeeper({
    history: router.options.history,
    normalize: createRouteFullPathNormalizer(router),
  })

  router.options.history.listen((to) => keeper.onPopStateStart(to))
  window.addEventListener('popstate', () => keeper.onPopStateEnd())
  router.afterEach(() => keeper.onNavigationSettled())
  router.onError((error, to, from) =>
    keeper.onNavigationError(error, { toFullPath: to.fullPath, initial: from === START_LOCATION }),
  )
})
