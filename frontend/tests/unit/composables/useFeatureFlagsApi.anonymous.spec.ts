import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useFeatureFlagsApi } from '~/composables/useFeatureFlagsApi'

/**
 * 先行リリース A4-1（CMP-261201-2347）: 匿名の公開フラグ API 呼び出し（getAnonymousFlags）。
 * URL と、生成型（項目が省略可能）から画面用の形への変換を固定する。
 *
 * A4-2 検分指摘 2: この要求は起動時プラグインが全画面で裏で取るので、共通クライアント useApi を通さず、
 * 認証不要の公開 API 用の薄い ofetch 呼び出しにする（5xx の共通「サーバーエラー」トースト・エラー報告ダイアログを出さない。
 * 失敗は呼び出し元へ伝え、プラグインが console.error に記録する）。
 */

const { ofetchMock } = vi.hoisted(() => ({ ofetchMock: vi.fn() }))
vi.mock('ofetch', async (importOriginal) => {
  const actual = await importOriginal<typeof import('ofetch')>()
  return { ...actual, ofetch: Object.assign(ofetchMock, { create: actual.ofetch.create }) }
})

const apiMock = vi.fn()
mockNuxtImport('useApi', () => () => apiMock)

describe('useFeatureFlagsApi.getAnonymousFlags', () => {
  beforeEach(() => {
    apiMock.mockReset()
    ofetchMock.mockReset()
  })

  it('GET /api/v1/public/feature-flags を useApi を通さずに叩き、flagKey 欠落は空文字・enabled は true のときだけ true にする', async () => {
    ofetchMock.mockResolvedValue({
      data: [
        { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true },
        { flagKey: 'FEATURE_X_ENABLED', enabled: false },
        { flagKey: 'FEATURE_Y_ENABLED' },
        { enabled: true },
      ],
    })

    const flags = await useFeatureFlagsApi().getAnonymousFlags()

    expect(apiMock).not.toHaveBeenCalled()
    expect(ofetchMock).toHaveBeenCalledTimes(1)
    expect(ofetchMock.mock.calls[0]![0]).toBe('/api/v1/public/feature-flags')
    expect(ofetchMock.mock.calls[0]![1]).toMatchObject({
      signal: expect.any(AbortSignal),
      baseURL: expect.any(String),
    })
    expect(flags).toEqual([
      { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true },
      { flagKey: 'FEATURE_X_ENABLED', enabled: false },
      { flagKey: 'FEATURE_Y_ENABLED', enabled: false },
      { flagKey: '', enabled: true },
    ])
  })

  it('data が無い応答は空配列（閉鎖判定側で閉に倒す）', async () => {
    ofetchMock.mockResolvedValue({})
    expect(await useFeatureFlagsApi().getAnonymousFlags()).toEqual([])
  })

  it('取得失敗は握りつぶさず呼び出し元へ伝える', async () => {
    ofetchMock.mockRejectedValue(new Error('503'))
    await expect(useFeatureFlagsApi().getAnonymousFlags()).rejects.toThrow('503')
  })
})
