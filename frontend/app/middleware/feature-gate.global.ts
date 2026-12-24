import type { RouteLocationNormalized } from 'vue-router'
import { GATE_FALLBACK_PATH, decideGate, type GateDecision } from '~/constants/featureGates'

/**
 * 未公開機能の route 層隔離（Gate 基盤工事②）と、先行リリースの範囲外ルートの閉鎖（A4-1。CMP-261201-2347）。
 *
 * ## 範囲外ルートの閉鎖（A4-1）
 * 閉鎖表（`~/constants/extendedScopeRoutes.generated` の `EXTENDED_SCOPE_CLOSED_ROUTES`）に当たるパスは、
 * 閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` が閉なら **SSR・未ログイン・保護者同意待ち・SYSTEM_ADMIN を問わず**
 * `createError({ statusCode: 404, fatal: true, data: { reason: 'FEATURE_DISABLED' } })` で全画面の閉鎖表示
 * （`error.vue`）にする。閉鎖状態は匿名で読める公開 API から取り（`loadClosureState`）、pinia の SSR state で
 * クライアントへ引き継ぐ。
 * - 実行順: Nuxt はグローバル middleware をすべて実行してからページの named middleware（`auth` 等）を実行する。
 *   よって本 middleware の閉鎖は `auth` の /login 誘導より先に効き、未ログインでもログインさせずに閉鎖表示になる。
 * - 取得失敗: SSR では判定をクライアントへ持ち越し（サーバーログに残す。クライアントの初回ナビゲーションで
 *   本 middleware が再実行される）、クライアントでは 503（閉鎖にも素通しにも誤変換しない）。
 * - 閉鎖表に当たらないパスでは閉鎖状態に触れない。閉鎖が開なら、以下の機能別キーの判定は従来どおり。
 *
 * 設計: Gate 基盤の4層（ナビ／route／API／バックグラウンド）のうち **route 層**を担う。
 * 対応表は `~/constants/featureGates` の `GATE_ROUTE_MAP`（gate_key の発行元は棚卸し台帳）。
 *
 * ## なぜ global middleware なのか
 * named middleware ＋ `definePageMeta` の自己申告方式は、宣言忘れが即 fail-open
 * （= 未公開機能の漏洩）になり本工事の目的と利害が逆になる。global なら漏れは
 * 「余計に弾く」側へ倒れる。
 *
 * ## slug-redirect との実行順（slug パスを束縛したうえでの結論）
 * 実行順はファイル名のアルファベット順で `feature-gate` < `slug-redirect`。
 * 本工事で `/teams/{slug}/**`・`/organizations/{slug}/**` も束縛したため前提が変わったが、
 * **両者は実行フェーズが排他なので干渉しない**:
 * - SSR: `slug-redirect` のみ動作する（feature-gate は `ssr-defer` で何も判定せず抜けるため、
 *   旧 slug → 新 slug の本物の HTTP 301 を邪魔しない）。
 * - クライアント: feature-gate のみ動作する（`slug-redirect` は `!import.meta.server` で即 return）。
 *
 * さらに `buildGateRouteRules()` は動的セグメントを含むプレフィクスを routeRules に出さない
 * （理由と、その結果 SSR 抑止が及ばない範囲については下の「SSR」節を参照）。
 *
 * ## 拒否時の挙動（「伝えて戻す」）
 * `navigateTo` で {@link GATE_FALLBACK_PATH} へ戻し、`$toast` でエラーを伝える。
 * **404 による存在秘匿はしない**（`admin-console.ts` に明文化済みのプロジェクト慣習）。
 *
 * ## 未認証は（機能別キーについては）判定せず auth に委ねる
 * 機能別キーの公開フラグ API は認証必須のため、未ログインで取得を試みると 401 → 503 フルページになり、
 * 「/login へ誘導して復帰」という既存導線を壊す。未認証時は `pass` して named `auth` に任せる。
 *
 * ## 取得失敗は拒否に誤変換しない
 * 公開フラグの取得失敗は 503（fatal）で正直に伝播する。`admin-console.ts` の
 * 「権限不足（正常な false）と取得失敗を厳格に区別する」作法に倣う。
 * 「未公開扱いで弾く」も「公開扱いで通す」もしない（症状を隠さない）。
 *
 * ## SSR — 抑止は「静的プレフィクスのみ」であり全域ではない
 * SSR ではフラグを取得できない（公開フラグ API は localStorage のトークンに依存し、
 * ①の plugin は `.client` 限定）。よってここでは判定せず `ssr-defer` として抜ける。
 * 素通り（fail-open）でも全機能未公開扱い（コアページまで弾く fail-closed の誤爆）でもない
 * 三値判定になっている。
 *
 * <b>ただし SSR 出力の抑止は全域には掛かっていない。</b>
 * `buildGateRouteRules()` が `ssr: false` を出せるのは<b>動的セグメントを含まない
 * 静的プレフィクスのみ</b>（100 中 48 件）。残る 52 件（`/teams/{slug}/…`・
 * `/organizations/{slug}/…` 系）は Nitro が `[slug]` を解さないため routeRules に出しておらず、
 * <b>SSR 抑止の対象外</b>である。この 52 経路は
 * <b>routeRules による SSR 抑止も middleware 判定も掛からず、
 * ハイドレーション後のクライアント側判定だけに依存する。</b>
 *
 * 帰結として、<b>フラグを閉じた状態では未公開機能の「画面の外枠」（見出し・ラベル・空の表）が
 * SSR 出力に露出しうる</b>。該当ページは `middleware: 'auth'` を持ちデータ取得も
 * `onMounted` のクライアント限定なので、載るのはデータではなく枠に留まる。
 * seed 済みフラグが全て有効な現時点では実際に漏れるものは無く、
 * <b>この穴が効いてくるのは β公開時にフラグを閉じた後</b>である。
 * 追跡: docs/inventory/feature-inventory.yaml の各対象行の blockers と Issue #2888。
 *
 * なぜ `/teams/**` まで広げないか: 広げると `slug-redirect.global.ts` が SSR 実行時にのみ
 * 返せる本物の HTTP 301（旧 slug → 新 slug）が丸ごと壊れる。SEO・ブックマーク継承という
 * 出荷済みの契約を壊す代償の方が、枠の露出より大きいと判断した（判断であり、防げているという
 * 主張ではない）。
 */
/**
 * 本体。`import.meta.server` をテストから切り替えられないため、SSR かどうかを引数で受ける
 * （default export はこれに `import.meta.server` を渡すだけ）。
 */
export async function runFeatureGate(
  to: Pick<RouteLocationNormalized, 'path'>,
  env: { isServer: boolean },
): Promise<Awaited<ReturnType<typeof navigateTo>> | undefined> {
  const store = useFeatureFlagStore()
  const authStore = useAuthStore()

  const evaluate = () =>
    decideGate({
      path: to.path,
      closure: store.closureState,
      isServer: env.isServer,
      isAuthenticated: authStore.isAuthenticated === true,
      publicLoaded: store.publicLoaded === true,
      enabled: (gateKey: string) => store.isEnabled(gateKey),
    })

  let decision = evaluate()

  // 閉鎖表・機能別キーのどちらにも当たらないパスは即通過（ストアに触れない = happy-path 非干渉）。
  if (decision.action === 'pass') return

  const nuxtApp = useNuxtApp()
  const t = (key: string): string => nuxtApp.$i18n.t(key)

  /**
   * 閉鎖の判定を最優先で片付ける。閉鎖状態が未取得なら取り直し、閉鎖中なら 404 を投げる。
   * 取得を挟むたびに呼ぶ（取得の途中で閉鎖状態が変わりうる）。`defer` は SSR で判定を持ち越すとき。
   */
  async function settleClosure(current: GateDecision): Promise<GateDecision | 'defer'> {
    // 範囲外ルートの閉鎖状態が未取得: 匿名で読める公開 API から取得する（SSR・未ログインでも）。
    // 2 回まで: 解決直後に取り直しが始まって未確定に戻ったら、その取得を待ち直す。
    for (let attempt = 0; attempt < 2 && current.action === 'ensure-closure'; attempt++) {
      try {
        await store.loadClosureState()
      } catch (error) {
        if (env.isServer) {
          // SSR では判定をクライアントへ持ち越す（ハイドレーション時に本 middleware が再実行され、そこで取り直す）。
          // 握りつぶさずサーバーログに残す。
          console.error(
            '[feature-gate] 先行リリースの閉鎖状態を SSR で取得できなかったため、判定をクライアントへ持ち越します',
            error,
          )
          return 'defer'
        }
        // クライアントでは取得失敗を閉鎖にも素通しにも倒さず、503 で正直に伝播する。
        throw createError({
          statusCode: 503,
          statusMessage: t('featureGate.error.fetchFailedTitle'),
          data: { body: t('featureGate.error.fetchFailedBody') },
          cause: error,
          fatal: true,
        })
      }
      current = evaluate()
    }
    // 取得が解決したのに閉鎖状態が確定しない異常系は fail-closed（閉鎖表示）で扱う。
    if (current.action === 'ensure-closure') current = { action: 'deny-closed' }

    // 閉鎖中: ロールの抜け道なく全画面の閉鎖表示（HTTP 404）。reason 以外の情報は載せない。
    if (current.action === 'deny-closed') {
      throw createError({
        statusCode: 404,
        fatal: true,
        data: { reason: 'FEATURE_DISABLED' },
      })
    }
    return current
  }

  const first = await settleClosure(decision)
  if (first === 'defer') return
  decision = first

  // ここから先は機能別キーの判定（従来どおり）。
  // 保護者同意待ちは公開フラグ API（BE ゲートで AUTH_070）を叩かず、未公開扱いの戻し・トーストもしない。
  // 遷移の制御は auth ミドルウェアが担う。
  if (authStore.isPendingParentalConsent) return

  // 閉鎖が開で機能別キーに当たらない・SSR・未認証は即通過。
  if (decision.action === 'pass' || decision.action === 'ssr-defer') return

  // 公開フラグ未取得（unknown）: ここで遅延取得する。素通りさせない（fail-open 禁止）。
  if (decision.action === 'ensure') {
    try {
      await store.loadPublicFlags()
    } catch (error) {
      // 取得失敗を「未公開」に倒さない。503 で正直に伝播する（握りつぶさない）。
      throw createError({
        statusCode: 503,
        statusMessage: t('featureGate.error.fetchFailedTitle'),
        data: { body: t('featureGate.error.fetchFailedBody') },
        cause: error,
        // fatal: true = Nuxt フルページエラーに落とす。
        fatal: true,
      })
    }
    // 公開フラグの取得中に閉鎖状態が変わったら、未公開の戻しより閉鎖表示を優先する。
    const rechecked = await settleClosure(evaluate())
    if (rechecked === 'defer') return
    decision = rechecked
    if (decision.action === 'pass') return
    // 取得が解決したのにフラグが確定しない異常系は fail-closed（戻す）で扱う。
  }

  // 未公開: プロジェクト慣習に従い戻り先へ戻す（404 にしない）＋エラートースト。
  const toast = nuxtApp.$toast as { add: (opts: Record<string, unknown>) => void } | undefined
  if (toast) {
    toast.add({
      severity: 'error',
      summary: t('featureGate.blocked.title'),
      detail: t('featureGate.blocked.body'),
      life: 5000,
    })
  }
  return navigateTo(GATE_FALLBACK_PATH, { replace: true })
}

// `import.meta.server` は Nuxt の型定義上 `boolean | undefined`（省略可）なので、
// 純関数の boolean 契約へ渡す前にここで確定させる（undefined は「サーバーではない」）。
export default defineNuxtRouteMiddleware((to) =>
  runFeatureGate(to, { isServer: import.meta.server === true }),
)
