/**
 * 永続シェル（チーム／組織の親ルート）が子ページ（`<NuxtPage/>`）を描かずに遷移を終えたとき、
 * ページ遷移の読み込み表示（`useLoadingIndicator`。`NavigationLoading` の全画面スピナー）を終わらせる
 * （CMP-261124-0159 PR-E2EFIX・実機 E2E #5901 の欠陥①）。
 *
 * # なぜ要るか
 *  Nuxt は遷移の開始（router の beforeEach）で `page:loading:start` を撃ち、終わりの `page:loading:end` は
 *  **末端のページ**を描いた `<NuxtPage>` の Suspense 解決で撃つ。親ルートの `<NuxtPage>` は「子ルートを描く予定」
 *  （willRenderAnotherChild）のとき自分では終えず、子の `<NuxtPage>` に任せる。
 *  ところがシェルは、拒否（403/404 の「見つかりません」）・取得失敗の表示のとき子の `<NuxtPage>` を描かない
 *  （子の API を呼ばせないため）。すると誰も `page:loading:end` を撃たず、スピナーが残り続ける。
 *  子を描かないと決めたのはシェルなので、その遷移の終わりもシェルが知らせる。
 *
 * # 使い方
 *  `childPageSkipped` は「シェルが子ページの代わりに最終的な表示（見つかりません・取得失敗）を出している」ときだけ true。
 *  読み込み中（判定待ち）は false にする（判定が終わって子ページを描けば、子の Suspense が終える）。
 *  true になったとき、または true のまま遷移（fullPath の変化）したときに終える。
 *  既に終わっている読み込み表示に重ねて撃っても状態は変わらない（`finish` は冪等）。
 */
export function useSettleNavigationWithoutChildPage(childPageSkipped: () => boolean) {
  if (import.meta.server) return
  // Nuxt アプリの外（Nuxt を立てない単体テストでシェルを直接マウントしたとき）には読み込み表示が無いので何もしない
  const nuxtApp = tryUseNuxtApp()
  if (!nuxtApp) return
  const route = useRoute()
  watch(
    [childPageSkipped, () => route.fullPath],
    ([skipped]) => {
      if (skipped) void nuxtApp.callHook('page:loading:end')
    },
    { immediate: true, flush: 'post' },
  )
}
