import { setResponseHeader, setResponseStatus, type H3Event } from 'h3'
import { isMaintenanceExemptPath } from '../../app/utils/maintenance'
import { isPageRequest } from './extendedScopeClosure'
import type { PublicMaintenanceStatus } from './maintenanceStatus'

const ERROR_RENDER_PATH = '/__nuxt_error'
const DEFAULT_RETRY_AFTER_SECONDS = 60
const MAX_RETRY_AFTER_SECONDS = 3600

/**
 * メンテナンス状態を扱うページ要求なら、その画面のパスを返す。ページがエラーになった場合の描画
 * （`/__nuxt_error?url=…`）も対象で、パスは元の画面のもの。それ以外は null。
 */
export function maintenancePagePath(method: string, rawPath: string): string | null {
  const url = new URL(rawPath.startsWith('/') ? `http://page.invalid${rawPath}` : rawPath)
  if (url.pathname === ERROR_RENDER_PATH) {
    // 外から直接要求されると url は任意の値になる。解釈できなければトップとみなす
    const original = `http://page.invalid${url.searchParams.get('url') || '/'}`
    return URL.canParse(original) ? new URL(original).pathname : '/'
  }
  return isPageRequest(method, rawPath) ? url.pathname : null
}

function retryAfterSeconds(endsAt: string | undefined, now: number): number {
  const seconds = Math.ceil((Date.parse(endsAt ?? '') - now) / 1000)
  if (!(seconds > 0)) return DEFAULT_RETRY_AFTER_SECONDS
  return Math.min(seconds, MAX_RETRY_AFTER_SECONDS)
}

/** 完全メンテナンス中に覆う画面は、一時停止として返す（検索エンジンやキャッシュに案内を残さない）。 */
export function applyMaintenanceResponse(
  event: H3Event,
  status: PublicMaintenanceStatus | null,
  pagePath: string,
  now: number,
): void {
  if (status?.mode !== 'MAINTENANCE' || isMaintenanceExemptPath(pagePath)) return
  setResponseStatus(event, 503)
  setResponseHeader(event, 'Retry-After', retryAfterSeconds(status.endsAt, now))
  setResponseHeader(event, 'Cache-Control', 'no-store')
}
