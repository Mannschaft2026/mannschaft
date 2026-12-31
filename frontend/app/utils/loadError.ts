import { isMaintenanceRejection } from '~/utils/maintenance'

export type LoadErrorKind =
  | 'generic'
  | 'forbidden'
  | 'featureDisabled'
  | 'notFoundOrForbidden'
  | 'network'
  | 'server'

type ErrorWithHttpStatus = {
  status?: number
  statusCode?: number
  response?: { status?: number }
  name?: string
  message?: string
}

/** ofetch 等が投げるエラーから HTTP ステータスを取り出す。 */
export function getLoadErrorHttpStatus(error: unknown): number | undefined {
  if (!error || typeof error !== 'object') return undefined
  const candidate = error as ErrorWithHttpStatus
  return candidate.statusCode ?? candidate.status ?? candidate.response?.status
}

/** BE のエラー応答（`data.error.code`）から業務エラーコード（例: ORG_065）を取り出す。 */
export function getApiErrorCode(error: unknown): string | undefined {
  if (!error || typeof error !== 'object') return undefined
  const candidate = error as { data?: { error?: { code?: string } } }
  return candidate.data?.error?.code
}

/**
 * 権限グループの割当を持つメンバーの除名・ロール変更・ブロックを、スコープの ADMIN 本人以外が試みたときに BE が返す
 * 業務エラーコード（403。CMP-261211-1354）。他の権限不足（COMMON_002 など）とは別物として扱う。
 */
export const ASSIGNED_MEMBER_ADMIN_ONLY_CODE = 'ROLE_021'

/** 割当を持つメンバーの操作が ADMIN 本人だけに限られるための拒否（403 ROLE_021）か。 */
export function isAssignedMemberAdminOnlyError(error: unknown): boolean {
  return getLoadErrorHttpStatus(error) === 403 && getApiErrorCode(error) === ASSIGNED_MEMBER_ADMIN_ONLY_CODE
}

/**
 * 副管理者が、管理者・自分以外の副管理者を除名・降格しようとしたときに BE が返す業務エラーコード（403。CMP-261225-1332）。
 */
export const PEER_ADMIN_ONLY_CODE = 'ROLE_022'

/** 管理者・副管理者の除名・降格が管理者だけに限られるための拒否（403 ROLE_022）か。 */
export function isPeerAdminOnlyError(error: unknown): boolean {
  return getLoadErrorHttpStatus(error) === 403 && getApiErrorCode(error) === PEER_ADMIN_ONLY_CODE
}

/** 最後の管理者を除名・変更しようとしたときに BE が返す業務エラーコード（409）。 */
export const LAST_ADMIN_CODE = 'ROLE_004'

/** 最後の管理者を外せないための拒否（409 ROLE_004）か。 */
export function isLastAdminError(error: unknown): boolean {
  return getLoadErrorHttpStatus(error) === 409 && getApiErrorCode(error) === LAST_ADMIN_CODE
}

/** 同じ立場以上の人をブロックしようとしたときに BE が返す業務エラーコード（403）。 */
export const HIGHER_ROLE_BLOCK_CODE = 'ROLE_005'

/** 同じ立場以上の人をブロックできないための拒否（403 ROLE_005）か。 */
export function isHigherRoleBlockError(error: unknown): boolean {
  return getLoadErrorHttpStatus(error) === 403 && getApiErrorCode(error) === HIGHER_ROLE_BLOCK_CODE
}

/** 範囲外機能の閉鎖キーが閉じているときに BE が返す業務エラーコード（403）。 */
export const FEATURE_GATE_CLOSED_CODE = 'FEATURE_GATE_001'

/** 機能の閉鎖（FEATURE_GATE_001）による拒否か。権限拒否（他の 403）とは別物として扱う。 */
export function isFeatureDisabledError(error: unknown): boolean {
  return getLoadErrorHttpStatus(error) === 403 && getApiErrorCode(error) === FEATURE_GATE_CLOSED_CODE
}

/**
 * 取得失敗を利用者向けの表示種別へ変換する。
 * 404 はリソース存在の漏えいを避けるため、常に「不存在または表示範囲外」として扱う。
 */
export function classifyLoadError(error: unknown): LoadErrorKind {
  const status = getLoadErrorHttpStatus(error)
  if (status === 403) return getApiErrorCode(error) === FEATURE_GATE_CLOSED_CODE ? 'featureDisabled' : 'forbidden'
  if (status === 404) return 'notFoundOrForbidden'
  if (status !== undefined && status >= 500) return 'server'
  if (status !== undefined) return 'generic'

  if (error && typeof error === 'object') {
    const candidate = error as ErrorWithHttpStatus
    if (
      candidate.name === 'FetchError'
      || candidate.name === 'TypeError'
      || /failed to fetch|fetch failed|network|internet|offline/i.test(candidate.message ?? '')
    ) {
      return 'network'
    }
  }

  return 'generic'
}

/**
 * `useApi` が認証の段階で投げる例外のうち、401 の後（再送していない）にしか出ないもの。サーバーは要求を処理していない。
 */
const REJECTED_AUTH_MESSAGES = ['token_refresh_failed', 'token_refresh_transient', 'not_authenticated']

/**
 * サーバーが要求を処理していないと分かる例外を作る（同じ文言が、処理したかもしれない場面でも出る場合に区別する印）。
 */
export function unprocessedRequestError(message: string): Error {
  return Object.assign(new Error(message), { unprocessed: true })
}

/**
 * 送った書き込みの結果が分からないか（サーバーが受け付けたかもしれないか）。応答が無い・タイムアウト・408・5xx・
 * HTTP 応答を持たない例外が当てはまる。4xx は確定した拒否、401 の後の認証更新の失敗と `unprocessedRequestError` は
 * 未処理で、どちらも反映されていない。メンテナンスの 503（ADMIN_010・011）も入口で断られた未処理。読み込みの失敗の判定（`isTransientLoadError`）とは目的が違うので、流用しない。
 */
export function isUnknownWriteOutcome(error: unknown): boolean {
  if (error && typeof error === 'object') {
    const { message, unprocessed } = error as { message?: string, unprocessed?: boolean }
    if (unprocessed || REJECTED_AUTH_MESSAGES.includes(message ?? '')) return false
  }
  if (isMaintenanceRejection(error)) return false
  const status = getLoadErrorHttpStatus(error)
  return status === undefined || status === 408 || status >= 500
}

/** ブラウザ・実行環境の fetch が通信できないときに投げる TypeError のメッセージ。 */
const FETCH_NETWORK_MESSAGE = /failed to fetch|fetch failed|networkerror|load failed/i

/**
 * 一時的な失敗か（取得済みの内容を保ってよいのはこのときだけ）。許可リスト方式で、次に当てはまるものだけを一時的とする。
 * - HTTP 408・429・5xx
 * - 応答の無い通信エラー（ofetch の FetchError、fetch の TypeError）とタイムアウト。呼び出し側の中断は含めない
 * - `useApi` の `token_refresh_transient`（認証の更新が通信エラー・5xx 等で終わらなかった）
 * それ以外（`useApi` の `AUTH_SESSION_CHANGED`・`token_refresh_failed`・`not_authenticated`、未知の例外を含む）は
 * 一時的ではない。認証の例外の誘導は `useApi` 側の処理に任せる。
 */
export function isTransientLoadError(error: unknown): boolean {
  const status = getLoadErrorHttpStatus(error)
  if (status !== undefined) return status === 408 || status === 429 || status >= 500
  if (!error || typeof error !== 'object') return false
  const { name, message, cause } = error as { name?: string, message?: string, cause?: { name?: string } }
  if (name === 'FetchError') return cause?.name !== 'AbortError'
  if (name === 'TimeoutError') return true
  if (name === 'TypeError') return FETCH_NETWORK_MESSAGE.test(message ?? '')
  return message === 'token_refresh_transient'
}

/**
 * 主 API の失敗を共通の「見つかりません」表示へ置き換えるか（CMP-261125-1108）。
 * 403/404（非所属・権限なし・不存在）だけ true。ただし閉鎖の 403（FEATURE_GATE_001）は false。5xx・通信断・ステータス無しは従来の汎用エラーへ残す。
 */
export function isScopeNotFound(error: unknown): boolean {
  // 機能の閉鎖（FEATURE_GATE_001）は「見つかりません」にせず、共通の閉鎖表示（featureDisabled）へ流す。
  if (isFeatureDisabledError(error)) return false
  const status = getLoadErrorHttpStatus(error)
  return status === 403 || status === 404
}
