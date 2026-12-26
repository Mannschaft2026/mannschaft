/**
 * いまの画面の読み込みが停止で失敗したか（F10.1。CMP-261224-2207）。復旧時に読み直すかの判定に使う。
 * 画面を移るたびに `plugins/maintenance-page-load.ts` が数え直す。
 */

/** SSR で GET が停止により断られた印（payload でクライアントへ引き継ぐ）。 */
export const MAINTENANCE_SSR_REFUSED_KEY = 'maintenance-ssr-refused'

/** 画面を開いてからこの時間内に始まった GET だけを、画面の読み込みとみなす（後の定期取得は数えない）。 */
const PAGE_LOAD_WINDOW_MS = 10_000

// クライアントだけで書き換える（SSR の要求間で共有しないため、サーバー側は payload の印を使う）。
const state = {
  /** 画面を移るたびに増える。移る前の要求の結果を数えないため。 */
  page: 0,
  /** この画面を開いた時刻。 */
  openedAt: Date.now(),
  /** この画面を開いてから GET が一度でも成功した。 */
  succeeded: false,
  /** この画面の GET が、一度も成功しないうちに ADMIN_011 で断られた。 */
  failedByStop: false,
}

/** いま始まる GET が読み込みに当たる画面。読み込みの時間を過ぎていれば null（数えない）。 */
export function currentMaintenancePage(): number | null {
  return Date.now() - state.openedAt <= PAGE_LOAD_WINDOW_MS ? state.page : null
}

export function hasPageFailedByStop(): boolean {
  return state.failedByStop
}

export function startMaintenancePage(): void {
  state.page++
  state.openedAt = Date.now()
  state.succeeded = false
  state.failedByStop = false
}

export function notePageReadSucceeded(page: number | null): void {
  if (import.meta.client && page === state.page) state.succeeded = true
}

export function notePageReadRefused(page: number | null): void {
  if (import.meta.client && page === state.page && !state.succeeded) state.failedByStop = true
}
