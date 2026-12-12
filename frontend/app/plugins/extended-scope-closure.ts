import { EXTENDED_SCOPE_CLOSURE_CONTEXT_KEY, type ClosureState } from '~/constants/featureGates'

/**
 * 起動時に先行リリースの閉鎖状態（閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED`）を確定させるプラグイン（先行リリース A4-2。CMP-261201-2347）。
 *
 * ## なぜ起動時に取るのか
 * A4-1 までは閉鎖状態を feature-gate ミドルウェアが「閉鎖表に当たるパスを開いたとき」にしか取らなかった。
 * 範囲内の画面ではずっと `unknown` のまま残り、範囲内の画面に並ぶ範囲外への導線（`useRouteAvailability` /
 * `<GuardedLink>`）を出すか隠すかを決められない。よってどの画面でも起動時に確定させる。
 *
 * ## SSR — 取得で待たせない・二重に取らない
 * SSR では API を叩かない。Nitro のサーバー middleware（`server/middleware/extended-scope-closure.ts`）がページ要求ごとに
 * 閉鎖状態を `event.context` に置いているので、それを読んで pinia に入れる（値は pinia の state でクライアントへ引き継ぐ）。
 * middleware は範囲内ページでは取得を待たず、最後に取れた値（5 秒 TTL。古ければ裏で取り直す）を置く。値が無い・未確定なら
 * `unknown`（導線は隠す = fail-closed）のまま描画し、BE が遅くても LP を含む SSR を止めない。
 *
 * ## クライアント
 * - 引き継いだ値が確定済みなら取り直さない（1 セッション 1 回。store 側も確定済みなら API を叩かない）。
 * - SSR で確定しなかった（`unknown` で引き継いだ）ときは、**ハイドレーションの後**（`app:mounted`）に取り直す。
 *   ハイドレーション前に状態を変えると SSR 出力と食い違うため。SSR を経ない起動（`ssr: false` のルート）では即座に取る。
 *
 * ## 取得失敗
 * 握りつぶさず console.error に出し、`unknown`（導線は隠す。マスター御裁可 2026-12-11）のまま保持する。アプリの起動は妨げない。
 * 再試行は次の画面遷移（`page:finish`）で、直前の試行から {@link CLOSURE_RETRY_INTERVAL_MS} 以上空いたときだけ行う
 * （失敗が続く間に遷移のたびに叩かない）。この取得は利用者の操作ではないので、5xx でも共通の「サーバーエラー」トーストは出さない
 * （`useFeatureFlagsApi().getAnonymousFlags` は共通クライアント `useApi` を通さない公開 API 用の呼び出し。失敗はここで console.error に残す）。
 * 閉鎖表に当たるパスを開いたときの判定（閉鎖表示・503）は従来どおり feature-gate ミドルウェアが担う。
 */

/** 取得失敗後の再試行の最短間隔。 */
export const CLOSURE_RETRY_INTERVAL_MS = 30_000

export interface ClosureLoadingApp {
  isHydrating?: boolean
  hook: (name: 'app:mounted' | 'page:finish', fn: () => void) => unknown
}

function isSettled(value: unknown): value is Exclude<ClosureState, 'unknown'> {
  return value === 'open' || value === 'closed'
}

/**
 * 本体。`import.meta.server` とリクエストの `event.context` をテストから切り替えられないため引数で受ける
 * （default export はこれに実値を渡すだけ）。
 */
export async function startClosureStateLoading(
  nuxtApp: ClosureLoadingApp,
  env: { isServer: boolean; ssrClosureState?: unknown; now?: () => number },
): Promise<void> {
  const store = useFeatureFlagStore()

  if (env.isServer) {
    // Nitro の middleware が置いた値だけを使う。無い・未確定なら unknown のまま（取得で SSR を待たせない）。
    if (isSettled(env.ssrClosureState)) store.closureState = env.ssrClosureState
    return
  }

  const now = env.now ?? (() => Date.now())
  let lastAttemptAt: number | null = null

  async function load(): Promise<void> {
    lastAttemptAt = now()
    try {
      await store.loadClosureState()
    } catch (error) {
      // 握りつぶさず正直に出力する。状態は unknown（導線は隠す側）のまま保持し、起動・描画は妨げない。
      console.error('[extended-scope-closure] 先行リリースの閉鎖状態を取得できませんでした', error)
    }
  }

  // 取得に失敗して未確定のままなら、間隔を空けて画面遷移を契機に取り直す（処理中の取得には store 側で相乗りする）。
  nuxtApp.hook('page:finish', () => {
    if (store.closureState !== 'unknown') return
    if (lastAttemptAt !== null && now() - lastAttemptAt < CLOSURE_RETRY_INTERVAL_MS) return
    void load()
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
    const isServer = import.meta.server === true
    await startClosureStateLoading(nuxtApp, {
      isServer,
      ssrClosureState: isServer
        ? useRequestEvent()?.context[EXTENDED_SCOPE_CLOSURE_CONTEXT_KEY]
        : undefined,
    })
  },
})
