import { describe, expect, it } from 'vitest'
import { extractVillageApiError } from './villageApiError'

describe('extractVillageApiError', () => {
  it.each([null, undefined, 'error', 403, false, () => undefined])('オブジェクト以外はnullを返す: %s', (error) => {
    expect(extractVillageApiError(error)).toEqual({ code: null, status: null })
  })

  it.each([
    [{}, { code: null, status: null }],
    [{ data: { errorCode: 123, code: 'IGNORED' }, status: '403', statusCode: 500 }, { code: 123, status: '403' }],
    [{ data: { errorCode: 'VILLAGE_024', code: 'OTHER' }, status: 403, statusCode: 400, response: { status: 500, _data: { code: 'RESPONSE' } } }, { code: 'VILLAGE_024', status: 403 }],
    [{ data: { code: 'VILLAGE_001' }, statusCode: 409, response: { status: 500 } }, { code: 'VILLAGE_001', status: 409 }],
    [{ response: { status: 404, _data: { errorCode: 'VILLAGE_002' } } }, { code: 'VILLAGE_002', status: 404 }],
    [{ data: {}, response: { _data: { code: 'IGNORED' } } }, { code: null, status: null }],
    [{ data: null, status: null, statusCode: null, response: { status: 404, _data: { code: 'FALLBACK' } } }, { code: 'FALLBACK', status: 404 }],
    [{ data: { errorCode: '', code: 'IGNORED' }, status: 0, statusCode: 500 }, { code: '', status: 0 }],
    [{ data: { error: { code: 'NESTED' } } }, { code: null, status: null }],
  ])('村のエラー形式と優先順を維持する: %j', (error, expected) => {
    expect(extractVillageApiError(error)).toEqual(expected)
  })

  it('プロパティ取得の例外をそのまま伝搬する', () => {
    const failure = new Error('エラー本文の取得失敗')
    const error = { get data() { throw failure } }

    expect(() => extractVillageApiError(error)).toThrow(failure)
  })

  it('入力を変更しない', () => {
    const error = Object.freeze({ data: Object.freeze({ code: 'VILLAGE_001' }), status: 400 })

    expect(extractVillageApiError(error)).toEqual({ code: 'VILLAGE_001', status: 400 })
    expect(error).toEqual({ data: { code: 'VILLAGE_001' }, status: 400 })
  })
})
