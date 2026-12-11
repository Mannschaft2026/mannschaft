/**
 * 先行リリースの範囲外ルート閉鎖（A4-1。CMP-261201-2347）で、SPA 内遷移の閉鎖表示中にアドレスバーの URL を
 * 閉鎖したページに合わせる（T5 の実機 E2E で見つけた URL と画面の食い違いの根治）。
 *
 * ## なぜ要るのか
 * 閉鎖は `feature-gate.global.ts` が fatal エラー（`data.reason = 'FEATURE_DISABLED'`）を投げて出す。
 * クライアント遷移の middleware で fatal エラーが出ると、Nuxt（`nuxt/dist/pages/runtime/plugins/router.js`）は
 * ルーターの遷移を中断したまま表示だけをエラーにする。ルーターの現在地は遷移元のままで、URL は次のようにずれる。
 * - クリック（push）: Nuxt の `pushErroredRoute` が URL を遷移先へ書き換える。ただし `nuxtApp.isHydrating` の間は
 *   書き換えないので、ハイドレーション完了前のクリックでは URL が遷移元のまま残る。
 * - 戻る／進む（popstate）: ブラウザは遷移先の履歴へ移っているが、vue-router は中断を受けて `go(-delta, false)` で
 *   遷移元へ巻き戻す（`setupListeners`）。閉鎖表示のまま URL だけが遷移元に戻る。
 *
 * ## 方式
 * 遷移後にエラー表示を出し直す（ルートを確定させる）方式は採らない。Nuxt の `afterEach` がエラーを消し、
 * 後続の named middleware（`auth` の /login 誘導）も走ってしまい、「未ログインでもログインさせず閉鎖」を崩すため。
 * 中断はそのままにし、URL だけを vue-router の履歴 API（`router.options.history`）で閉鎖したページへ合わせる。
 * - クリックで URL が遷移元のまま: 閉鎖したページを積む（Nuxt の `pushErroredRoute` と同じ操作。Nuxt が既に積んでいれば何もしない）。
 * - 戻る／進むで巻き戻された: 巻き戻しの popstate を待ち、同じ距離だけ `go(delta, false)` で戻す
 *   （履歴を積み増さず、リスナーを止めて vue-router に再遷移させない）。
 * 「ホームへ戻る」は error.vue の閉鎖表示が `router.replace({ path: '/', force: true })` で URL ごと置き換える
 * （ルーターの現在地が / のままでも同一地点として無視されない）。
 */

/** keeper が使う vue-router の RouterHistory の部分（`router.options.history`）。 */
export interface ClosedRouteHistory {
  /** 現在の URL（base を除く fullPath）。push・popstate のたびに vue-router が更新する。 */
  readonly location: string
  /** 現在の履歴エントリの state（vue-router が position を入れる）。 */
  readonly state: { position?: unknown } | null | undefined
  push(to: string): void
  go(delta: number, triggerListeners?: boolean): void
}

/** 範囲外ルートの閉鎖エラー（`data.reason === 'FEATURE_DISABLED'`）か。 */
export function isExtendedScopeClosureError(error: unknown): boolean {
  if (typeof error !== 'object' || error === null) return false
  const data = (error as { data?: unknown }).data
  return (
    typeof data === 'object' &&
    data !== null &&
    (data as { reason?: unknown }).reason === 'FEATURE_DISABLED'
  )
}

function positionOf(history: ClosedRouteHistory): number | null {
  const position = history.state?.position
  return typeof position === 'number' ? position : null
}

/**
 * popstate は 2 段で受ける。
 * - `onPopStateStart`: vue-router の履歴リスナー（`router.options.history.listen`。vue-router が遷移を始めた直後、
 *   同じ同期処理の中）。戻る／進むが始まった印を付ける。閉鎖状態が取得済みだと guard はその直後のマイクロタスクで失敗し、
 *   onError が window の popstate リスナーより先に来るため、window 側で印を付けたのでは間に合わない（実機で観測）。
 *   vue-router が listeners を止めて行う巻き戻し（go(-delta, false)）では呼ばれない。
 * - `onPopStateEnd`: window の popstate リスナー（vue-router の処理の後。巻き戻しでも呼ばれる）。vue-router が更新した location・position で巻き戻しを直す。
 *   巻き戻しを直す go は、vue-router が巻き戻しの popstate を読み飛ばした後でないと、vue-router に新しい遷移として
 *   扱われて閉鎖・巻き戻しが繰り返すので、後段で行う。
 */
export function createClosedRouteUrlKeeper(history: ClosedRouteHistory) {
  /** 戻る／進むによる遷移の途中か。遷移が終わる（afterEach）かエラーになる（onError）まで保つ。 */
  let popping = false
  /**
   * 戻る／進むで閉鎖したとき、vue-router の巻き戻しの後に戻すべき位置。
   * armed は「巻き戻しの popstate を待つ状態か」。閉鎖が popstate の処理中に起きたときは、その popstate の後段では
   * まだ巻き戻しが起きていないので、後段で armed にしてから次の popstate（巻き戻し）で直す。
   */
  let pendingRestore: { target: string; position: number; armed: boolean } | null = null
  /** popstate の前段と後段の間（vue-router の処理中）か。 */
  let inPopState = false
  /** keeper 自身の go による popstate を読み飛ばす。 */
  let ownPop = false

  return {
    onPopStateStart(): void {
      inPopState = true
      if (ownPop || pendingRestore) return
      popping = true
    },

    onPopStateEnd(): void {
      inPopState = false
      if (ownPop) {
        ownPop = false
        return
      }
      if (!pendingRestore) return
      if (!pendingRestore.armed) {
        pendingRestore.armed = true
        return
      }
      const { target, position } = pendingRestore
      pendingRestore = null
      const current = positionOf(history)
      if (history.location !== target && current !== null && current !== position) {
        ownPop = true
        history.go(position - current, false)
      }
    },

    /** 遷移が完了した（router.afterEach。中断・取り消しを含む）。 */
    onNavigationSettled(): void {
      popping = false
    },

    /** 遷移がエラーで中断した（router.onError）。toFullPath は遷移先。 */
    onNavigationError(error: unknown, toFullPath: string): void {
      const wasPop = popping
      popping = false
      if (!isExtendedScopeClosureError(error)) return
      if (wasPop) {
        // vue-router がこの直前に go(-delta, false) で遷移元への巻き戻しを始めている（popstate はこの後に来る）。
        const position = positionOf(history)
        if (position !== null && history.location === toFullPath)
          pendingRestore = { target: toFullPath, position, armed: !inPopState }
        return
      }
      if (history.location !== toFullPath) history.push(toFullPath)
    },
  }
}
