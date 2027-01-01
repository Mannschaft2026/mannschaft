/**
 * いまの画面の読み込みが失敗したか（F10.1。CMP-261224-2207）。完全メンテナンスから復旧したときに読み直すかの判定に使う。
 * 画面を移るたびに `plugins/maintenance-page-load.ts` が数え直す。
 */

/** SSR で画面の読み込みが失敗した印と、GET が成功した印（payload でクライアントへ引き継ぐ）。 */
export const MAINTENANCE_SSR_FAILED_KEY = 'maintenance-ssr-failed'
export const MAINTENANCE_SSR_SUCCEEDED_KEY = 'maintenance-ssr-succeeded'

/** 停止中も通る GET。成功しても画面を読み込めたことにしない。 */
const ALWAYS_OPEN_PATHS = ['/api/v1/users/me', '/api/v1/public/maintenance-status']

export function isAlwaysOpenRead(url: string): boolean {
  const path = url.split(/[?#]/)[0]!.replace(/\/+$/, '')
  return ALWAYS_OPEN_PATHS.some((open) => path.endsWith(open))
}

/**
 * 読み込みの失敗の種類。'stop' は ADMIN_011 で断られた。'transient' は通信断・502〜504 で、
 * 停止と重なったときだけ、後で成功するまで失敗とみなす。
 */
export type PageReadFailure = 'stop' | 'transient'

/** 'transient' の失敗からこの時間内に停止を知れば、停止と重なったとみなす。 */
const STOP_OVERLAP_MS = 90_000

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
  /** この画面の GET が、一度も成功しないうちに ADMIN_011 で断られた。後で成功しても消さない。 */
  refusedByStop: false,
  /** 一度も成功しないうちの、直近の 'transient' の失敗の時刻。成功したら消す。 */
  failedAt: null as number | null,
  /** その失敗が停止と重なった。成功したら消す。 */
  overlapped: false,
  /** いま停止中と分かっている（画面を移っても変わらない）。 */
  stopped: false,
}

/** いま始まる GET が読み込みに当たる画面。読み込みの時間を過ぎていれば null（数えない）。 */
export function currentMaintenancePage(): number | null {
  return Date.now() - state.openedAt <= PAGE_LOAD_WINDOW_MS ? state.page : null
}

export function hasPageReadFailed(): boolean {
  return state.refusedByStop || state.overlapped
}

export function startMaintenancePage(): void {
  state.page++
  state.openedAt = Date.now()
  state.succeeded = false
  state.refusedByStop = false
  state.failedAt = null
  state.overlapped = false
}

export function notePageReadSucceeded(page: number | null): void {
  if (!import.meta.client || page !== state.page) return
  state.succeeded = true
  state.failedAt = null
  state.overlapped = false
}

/** `at` は失敗した時刻（SSR から引き継ぐ分は、画面を開いた時刻）。 */
export function notePageReadFailed(page: number | null, failure: PageReadFailure, at = Date.now()): void {
  if (!import.meta.client || page !== state.page || state.succeeded) return
  if (failure === 'stop') {
    state.refusedByStop = true
    return
  }
  state.failedAt = at
  if (state.stopped) state.overlapped = true
}

export function pageOpenedAt(): number {
  return state.openedAt
}

/** 停止中かどうかが分かるたびに呼ぶ。 */
export function noteMaintenanceStopped(stopped: boolean): void {
  if (!import.meta.client) return
  state.stopped = stopped
  if (stopped && state.failedAt !== null && Date.now() - state.failedAt <= STOP_OVERLAP_MS) state.overlapped = true
}
