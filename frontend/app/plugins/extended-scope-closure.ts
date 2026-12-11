/**
 * 起動時に先行リリースの閉鎖状態（閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED`）を取るプラグイン（先行リリース A4-2。CMP-261201-2347）。
 *
 * ## なぜ起動時に取るのか
 * A4-1 までは閉鎖状態を feature-gate ミドルウェアが「閉鎖表に当たるパスを開いたとき」にしか取らなかった。
 * 範囲内の画面ではずっと `unknown` のまま残り、範囲内の画面に並ぶ範囲外への導線（`useRouteAvailability` /
 * `<GuardedLink>`）を出すか隠すかを決められない。よってどの画面でも起動時に 1 回取る。
 *
 * ## SSR とハイドレーション
 * - SSR: 取得を待ってから描画へ進む（範囲外への導線を SSR 出力の段階で正しく出し分けるため）。値は pinia の state として
 *   クライアントへ引き継がれる。
 * - クライアント: 引き継いだ値が確定済みなら取り直さない（1 セッション 1 回。store 側も確定済みなら API を叩かない）。
 *   SSR で取れずに `unknown` で引き継いだときは、**ハイドレーションの後**（`app:mounted`）に取り直す。ハイドレーション前に
 *   状態を変えると SSR 出力と食い違うため。SSR を経ない起動（`ssr: false` のルート）では即座に取る。
 *
 * ## 取得失敗
 * 握りつぶさず console.error に出し、`unknown` のまま保持する。`unknown` は導線側では「隠す」（fail-closed。
 * マスター御裁可 2026-12-11）。アプリの起動・SSR は妨げない。次の画面遷移（`page:finish`）で取り直す。
 * 閉鎖表に当たるパスを開いたときの判定（閉鎖表示・503）は従来どおり feature-gate ミドルウェアが担う。
 */
export interface ClosureLoadingApp {
  isHydrating?: boolean
  hook: (name: 'app:mounted' | 'page:finish', fn: () => void) => unknown
}

/**
 * 本体。`import.meta.server` をテストから切り替えられないため、SSR かどうかを引数で受ける
 * （default export はこれに `import.meta.server` を渡すだけ）。
 */
export async function startClosureStateLoading(
  nuxtApp: ClosureLoadingApp,
  env: { isServer: boolean },
): Promise<void> {
  const store = useFeatureFlagStore()

  async function load(): Promise<void> {
    try {
      await store.loadClosureState()
    } catch (error) {
      // 握りつぶさず正直に出力する。状態は unknown（導線は隠す側）のまま保持し、起動・描画は妨げない。
      console.error('[extended-scope-closure] 先行リリースの閉鎖状態を取得できませんでした', error)
    }
  }

  if (env.isServer) {
    await load()
    return
  }

  // 取得に失敗して未確定のままなら、画面遷移を契機に取り直す（処理中の取得には store 側で相乗りする）。
  nuxtApp.hook('page:finish', () => {
    if (store.closureState === 'unknown') void load()
  })

  // SSR から確定値を引き継いだ: 取り直さない。
  if (store.closureState !== 'unknown') return

  if (nuxtApp.isHydrating) {
    nuxtApp.hook('app:mounted', () => {
      if (store.closureState === 'unknown') void load()
    })
    return
  }
  void load()
}

export default defineNuxtPlugin({
  name: 'extended-scope-closure',
  async setup(nuxtApp) {
    await startClosureStateLoading(nuxtApp, { isServer: import.meta.server === true })
  },
})
