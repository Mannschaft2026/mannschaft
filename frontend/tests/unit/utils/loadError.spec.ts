// @vitest-environment node

import { describe, expect, it } from 'vitest'
import { classifyLoadError, getLoadErrorHttpStatus, isTransientLoadError } from '~/utils/loadError'

describe('loadError', () => {
  it.each([
    [{ statusCode: 403 }, 403],
    [{ status: 404 }, 404],
    [{ response: { status: 503 } }, 503],
  ])('HTTP ステータスの表現差を吸収する', (error, expected) => {
    expect(getLoadErrorHttpStatus(error)).toBe(expected)
  })

  it.each([
    [{ statusCode: 403 }, 'forbidden'],
    [{ response: { status: 404 } }, 'notFoundOrForbidden'],
    [{ status: 503 }, 'server'],
    [{ status: 422 }, 'generic'],
    [{ name: 'FetchError', message: 'fetch failed' }, 'network'],
    [new TypeError('Failed to fetch'), 'network'],
    [new Error('unexpected response shape'), 'generic'],
  ] as const)('取得失敗を表示種別へ変換する', (error, expected) => {
    expect(classifyLoadError(error)).toBe(expected)
  })
})

describe('isTransientLoadError（取得済みの内容を保ってよい失敗。許可リスト）', () => {
  const named = (name: string, message: string, extra: Record<string, unknown> = {}) =>
    Object.assign(new Error(message), { name, ...extra })
  it.each<[string, unknown]>([
    ['500', { statusCode: 500 }],
    ['503', { status: 503 }],
    ['408', { statusCode: 408 }],
    ['429', { response: { status: 429 } }],
    ['fetch の通信エラー(FetchError・応答なし)', named('FetchError', '[GET] "/x": <no response> fetch failed')],
    ['タイムアウト由来の FetchError', named('FetchError', 'aborted', { cause: named('TimeoutError', 'timeout') })],
    ['TimeoutError', named('TimeoutError', 'signal timed out')],
    ['Chrome の通信エラー', new TypeError('Failed to fetch')],
    ['Safari の通信エラー', new TypeError('Load failed')],
    ['Firefox の通信エラー', new TypeError('NetworkError when attempting to fetch resource.')],
    ['useApi: 認証更新の一時的な失敗', new Error('token_refresh_transient')],
  ])('%s は一時的', (_, error) => {
    expect(isTransientLoadError(error)).toBe(true)
  })
  it.each<[string, unknown]>([
    ['400', { statusCode: 400 }],
    ['401', { statusCode: 401 }],
    ['403', { statusCode: 403 }],
    ['404', { statusCode: 404 }],
    ['useApi: セッション変更', new Error('AUTH_SESSION_CHANGED')],
    ['useApi: 認証更新の失敗', new Error('token_refresh_failed')],
    ['useApi: 未ログイン', new Error('not_authenticated')],
    ['未知の Error', new Error('unexpected')],
    ['プログラムの TypeError', new TypeError('Cannot read properties of undefined')],
    ['呼び出し側の中断', named('AbortError', 'aborted')],
    ['呼び出し側の中断の FetchError', named('FetchError', 'aborted', { cause: named('AbortError', 'aborted') })],
    ['文字列', 'fetch failed'],
    ['null', null],
    ['undefined', undefined],
  ])('%s は一時的ではない', (_, error) => {
    expect(isTransientLoadError(error)).toBe(false)
  })
})
