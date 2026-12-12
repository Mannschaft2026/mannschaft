import {
  EXTENDED_SCOPE_CLOSURE_CONTEXT_KEY,
  matchesExtendedScopeClosure,
  type ClosureState,
} from '../../app/constants/featureGates'

export { EXTENDED_SCOPE_CLOSURE_CONTEXT_KEY }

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
 * ページ要求か。GET/HEAD で、API・内部パス・静的資産（拡張子付き）でないもの。
 * 閉鎖状態を `event.context` に置く対象（先行リリース A4-2）と、閉鎖判定の対象（{@link isExtendedScopeClosurePageRequest}）の土台。
 */
export function isPageRequest(method: string, rawPath: string): boolean {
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
  return !lastSegment.includes('.')
}

/**
 * 閉鎖判定の対象になるページ要求か。{@link isPageRequest} のうち閉鎖表に当たるもの。
 * 大文字小文字は `matchesExtendedScopeClosure` 側で正規化する（vue-router と同じく区別しない）。
 */
export function isExtendedScopeClosurePageRequest(method: string, rawPath: string): boolean {
  if (!isPageRequest(method, rawPath)) return false
  return matchesExtendedScopeClosure(rawPath.split('?')[0]!.split('#')[0]!)
}

/** 公開フラグ API の応答（`ApiResponse<List<{flagKey, enabled}>>`）から閉鎖状態を決める。行が無ければ閉（BE と同じ fail-closed）。 */
export function closureStateFromFlags(
  flags: ReadonlyArray<{ flagKey?: string; enabled?: boolean }> | undefined,
): ClosureState {
  const entry = (flags ?? []).find((f) => f.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED')
  return entry?.enabled === true ? 'open' : 'closed'
}

/**
 * 閉鎖状態の読み取り器。呼ぶと TTL 内の値を使い回し、過ぎていれば取り直して待つ。
 * `peek()` は待たずに最後に取れた値を返す（下の {@link createClosureStateReader} を参照）。
 */
export type ClosureStateReader = (() => Promise<ClosureState>) & { peek: () => ClosureState }

/**
 * 閉鎖状態の読み取り器を作る。取得結果は `ttlMs` だけ使い回す（管理画面で切り替えても数秒で反映させるため短くする）。
 * 取得失敗は `unknown` を返してログに残す（素通しにしてクライアント側の判定に任せる。失敗は使い回さない）。
 *
 * `peek()`（先行リリース A4-2）: 範囲内ページの SSR を取得で待たせないための入口。最後に取れた値を TTL を問わず即座に返し、
 * TTL を過ぎていれば裏で取り直しを始める（待たない）。一度も取れていない・直近の取得が失敗したときは `unknown`
 * （導線は隠す側。古い値を使い続けない）。閉鎖表に当たるページの 404 判定は従来どおり待つ方（呼び出し）を使う。
 */
export function createClosureStateReader(deps: {
  fetchFlags: () => Promise<ReadonlyArray<{ flagKey?: string; enabled?: boolean }> | undefined>
  now: () => number
  ttlMs: number
  logFailure: (error: unknown) => void
}): ClosureStateReader {
  let cached: { state: ClosureState; at: number } | null = null
  let inFlight: Promise<ClosureState> | null = null

  const read = async (): Promise<ClosureState> => {
    if (cached && deps.now() - cached.at < deps.ttlMs) return cached.state
    if (inFlight) return inFlight
    inFlight = (async () => {
      try {
        const state = closureStateFromFlags(await deps.fetchFlags())
        cached = { state, at: deps.now() }
        return state
      } catch (error) {
        deps.logFailure(error)
        // 直近が失敗なら古い値を peek で使い続けない（fail-closed）。
        cached = null
        return 'unknown' as const
      } finally {
        inFlight = null
      }
    })()
    return inFlight
  }

  const peek = (): ClosureState => {
    if (!cached || deps.now() - cached.at >= deps.ttlMs) {
      // 待たずに裏で取り直す。失敗は read の中でログに残り unknown になる（reject しない）。
      void read()
    }
    return cached?.state ?? 'unknown'
  }

  return Object.assign(read, { peek })
}

/**
 * ページ要求ごとに、`event.context` に置く閉鎖状態と 404 にするかを決める（先行リリース A4-1・A4-2）。
 *
 * - ページ要求でなければ `null`（何もしない・取得しない）
 * - 閉鎖表に当たるページは取得を待ち（最大でも取得のタイムアウトまで）、閉なら拒否する（A4-1 の 404）
 * - それ以外のページ（範囲内）は取得を待たず {@link ClosureStateReader.peek} の値を置く（SSR を止めない）
 */
export async function decideClosureContext(
  method: string,
  path: string,
  read: ClosureStateReader,
): Promise<{ state: ClosureState; deny: boolean } | null> {
  if (!isPageRequest(method, path)) return null
  if (!isExtendedScopeClosurePageRequest(method, path)) return { state: read.peek(), deny: false }
  const state = await read()
  return { state, deny: state === 'closed' }
}
