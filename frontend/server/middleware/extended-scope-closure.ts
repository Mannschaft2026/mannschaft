import { createError, defineEventHandler, sendRedirect } from 'h3'
import type { SlugResolveResponse } from '../../app/types/slug'
import { resolveSlugRedirectPath } from '../../app/utils/slugRedirect'
import {
  EXTENDED_SCOPE_CLOSURE_CONTEXT_KEY,
  createClosureStateReader,
  decideClosureContext,
} from '../utils/extendedScopeClosure'

/**
 * 先行リリースの範囲外ルート閉鎖（A4-1。CMP-261201-2347）をページ要求の段階で HTTP 404 にする。
 *
 * `ssr: false` の経路（GATE_ROUTE_MAP の静的プレフィクス配下）でも閉鎖中は 404 の閉鎖表示を返すため
 * （詳細は `server/utils/extendedScopeClosure.ts`）。SSR が動く経路でも同じ判定を先にここで行う
 * （Vue 側の feature-gate middleware は SPA 内遷移とクライアント判定を担う）。
 *
 * - 閉鎖状態は公開フラグ API（匿名可）から取り、5 秒だけ使い回す（タイムアウト 5 秒）。
 * - 取得失敗は素通し＋サーバーログ（クライアント側の判定に任せる。拒否にも開放にも誤変換しない）。
 * - 先行リリース A4-2: ページ要求ごとに閉鎖状態を `event.context` に置き、Vue 側の起動時プラグイン
 *   （`app/plugins/extended-scope-closure.ts`）が SSR でそれを読む（Nitro と Vue で二重に取得しない）。
 *   範囲内ページは取得を待たず、最後に取れた値を置く（古ければ裏で取り直す。未取得・直近失敗なら unknown = 導線は隠す）。
 */
const CLOSURE_STATE_TTL_MS = 5_000
const TEAM_BILLING_PATH = /^\/teams\/[^/]+\/settings\/billing\/?$/i

const readClosureState = createClosureStateReader({
  fetchFlags: async () => {
    const config = useRuntimeConfig()
    const base = (config.internalApiBase as string | undefined) || (config.public.apiBase as string)
    const res = await $fetch<{ data?: { flagKey?: string; enabled?: boolean }[] }>(
      '/api/v1/public/feature-flags',
      { baseURL: base, timeout: 5_000 },
    )
    return res.data
  },
  now: () => Date.now(),
  ttlMs: CLOSURE_STATE_TTL_MS,
  logFailure: (error) => {
    console.error(
      '[extended-scope-closure] 閉鎖状態を取得できなかったため、判定をクライアントへ持ち越します',
      error,
    )
  },
})

export default defineEventHandler(async (event) => {
  const decision = await decideClosureContext(event.method, event.path, readClosureState)
  if (decision === null) return
  event.context[EXTENDED_SCOPE_CLOSURE_CONTEXT_KEY] = decision.state
  if (decision.deny) throw createError({ statusCode: 404, data: { reason: 'FEATURE_DISABLED' } })

  const path = event.path.split('?', 1)[0]!
  if (!TEAM_BILLING_PATH.test(path)) return

  // 認証後に描画する請求設定の文書応答を Vue SSR の初回コンパイルで待たせない。
  // 旧 slug のリダイレクトは閉鎖の判定後、SSR より手前で返す。
  const config = useRuntimeConfig(event)
  const baseURL = config.internalApiBase || config.public.apiBase
  const target = await resolveSlugRedirectPath(path.replace(/^\/teams/i, '/teams'), (entity, slug) =>
    $fetch<SlugResolveResponse>(`/api/v1/public/${entity}/slug-resolve`, {
      baseURL, query: { slug }, timeout: 5_000, retry: 0,
    }),
  )
  if (target) return sendRedirect(event, target + event.path.slice(path.length), 301)

  event.context.nuxt ??= {}
  event.context.nuxt.noSSR = true
})
