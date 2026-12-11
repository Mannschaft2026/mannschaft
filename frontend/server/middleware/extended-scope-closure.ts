import { createError, defineEventHandler } from 'h3'
import {
  createClosureStateReader,
  isExtendedScopeClosurePageRequest,
} from '../utils/extendedScopeClosure'

/**
 * 先行リリースの範囲外ルート閉鎖（A4-1。CMP-261201-2347）をページ要求の段階で HTTP 404 にする。
 *
 * `ssr: false` の経路（GATE_ROUTE_MAP の静的プレフィクス配下）でも閉鎖中は 404 の閉鎖表示を返すため
 * （詳細は `server/utils/extendedScopeClosure.ts`）。SSR が動く経路でも同じ判定を先にここで行う
 * （Vue 側の feature-gate middleware は SPA 内遷移とクライアント判定を担う）。
 *
 * - 閉鎖状態は公開フラグ API（匿名可）から取り、5 秒だけ使い回す。
 * - 取得失敗は素通し＋サーバーログ（クライアント側の判定に任せる。拒否にも開放にも誤変換しない）。
 */
const CLOSURE_STATE_TTL_MS = 5_000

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
  if (!isExtendedScopeClosurePageRequest(event.method, event.path)) return
  if ((await readClosureState()) !== 'closed') return
  throw createError({ statusCode: 404, data: { reason: 'FEATURE_DISABLED' } })
})
