import { matchesExtendedScopeClosure, type ClosureState } from '../../app/constants/featureGates'

/**
 * 先行リリースの範囲外ルート閉鎖（A4-1。CMP-261201-2347）のサーバー側判定（純関数部分）。
 *
 * ## なぜサーバー middleware が要るのか
 * 閉鎖表のうち `GATE_ROUTE_MAP` の静的プレフィクス配下（`/jobs`・`/market`・`/billing/plans` など）は、
 * `buildGateRouteRules()` の `ssr: false` で SSR が動かない（開状態で未公開機能の枠を HTML に出さないため。Issue #2888）。
 * SSR が動かないと Vue 側の feature-gate middleware はサーバーで走らず、閉鎖中に直打ちしても HTTP 200 の SPA 殻が返る。
 * `ssr: false` を外すと開状態で枠が露出するので外さず、Nitro のサーバー middleware で
 * 「閉鎖表に当たるページ要求」だけを先に判定し、閉鎖中は 404（`data.reason = 'FEATURE_DISABLED'`）を投げる。
 * Nuxt のエラーハンドラがこれを error.vue の閉鎖表示として描く（`experimental.parseErrorData` で data を復元）。
 */

/** ページ要求とみなさない接頭辞（API・Nuxt の内部・ビルド成果物）。 */
const NON_PAGE_PREFIXES = ['/api/', '/_nuxt/', '/__nuxt', '/_ipx/', '/_i18n/', '/ws/']

/**
 * 閉鎖判定の対象になるページ要求か。GET/HEAD で、API・内部パス・静的資産（拡張子付き）でなく、閉鎖表に当たるもの。
 * 大文字小文字は `matchesExtendedScopeClosure` 側で正規化する（vue-router と同じく区別しない）。
 */
export function isExtendedScopeClosurePageRequest(method: string, rawPath: string): boolean {
  if (method !== 'GET' && method !== 'HEAD') return false
  const path = rawPath.split('?')[0]!.split('#')[0]!
  const lower = path.toLowerCase()
  if (
    NON_PAGE_PREFIXES.some(
      (prefix) => lower === prefix.replace(/\/$/, '') || lower.startsWith(prefix),
    )
  )
    return false
  const lastSegment =
    lower
      .split('/')
      .filter((s) => s.length > 0)
      .pop() ?? ''
  if (lastSegment.includes('.')) return false
  return matchesExtendedScopeClosure(path)
}

/** 公開フラグ API の応答（`ApiResponse<List<{flagKey, enabled}>>`）から閉鎖状態を決める。行が無ければ閉（BE と同じ fail-closed）。 */
export function closureStateFromFlags(
  flags: ReadonlyArray<{ flagKey?: string; enabled?: boolean }> | undefined,
): ClosureState {
  const entry = (flags ?? []).find((f) => f.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED')
  return entry?.enabled === true ? 'open' : 'closed'
}

/**
 * 閉鎖状態の読み取り器を作る。取得結果は `ttlMs` だけ使い回す（管理画面で切り替えても数秒で反映させるため短くする）。
 * 取得失敗は `unknown` を返してログに残す（素通しにしてクライアント側の判定に任せる。失敗は使い回さない）。
 */
export function createClosureStateReader(deps: {
  fetchFlags: () => Promise<ReadonlyArray<{ flagKey?: string; enabled?: boolean }> | undefined>
  now: () => number
  ttlMs: number
  logFailure: (error: unknown) => void
}): () => Promise<ClosureState> {
  let cached: { state: ClosureState; at: number } | null = null
  let inFlight: Promise<ClosureState> | null = null

  return async () => {
    if (cached && deps.now() - cached.at < deps.ttlMs) return cached.state
    if (inFlight) return inFlight
    inFlight = (async () => {
      try {
        const state = closureStateFromFlags(await deps.fetchFlags())
        cached = { state, at: deps.now() }
        return state
      } catch (error) {
        deps.logFailure(error)
        return 'unknown' as const
      } finally {
        inFlight = null
      }
    })()
    return inFlight
  }
}
