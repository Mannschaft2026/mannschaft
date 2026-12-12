import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useFeatureFlagsApi } from '~/composables/useFeatureFlagsApi'

/**
 * 先行リリース A4-1（CMP-261201-2347）: 匿名の公開フラグ API 呼び出し（getAnonymousFlags）。
 * URL と、生成型（項目が省略可能）から画面用の形への変換を固定する。
 */

const apiMock = vi.fn()
mockNuxtImport('useApi', () => () => apiMock)

describe('useFeatureFlagsApi.getAnonymousFlags', () => {
  beforeEach(() => apiMock.mockReset())

  it('GET /api/v1/public/feature-flags を叩き、flagKey 欠落は空文字・enabled は true のときだけ true にする', async () => {
    apiMock.mockResolvedValue({
      data: [
        { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true },
        { flagKey: 'FEATURE_X_ENABLED', enabled: false },
        { flagKey: 'FEATURE_Y_ENABLED' },
        { enabled: true },
      ],
    })

    const flags = await useFeatureFlagsApi().getAnonymousFlags()

    expect(apiMock).toHaveBeenCalledTimes(1)
    expect(apiMock.mock.calls[0]![0]).toBe('/api/v1/public/feature-flags')
    expect(apiMock.mock.calls[0]![1]).toMatchObject({ signal: expect.any(AbortSignal) })
    expect(flags).toEqual([
      { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true },
      { flagKey: 'FEATURE_X_ENABLED', enabled: false },
      { flagKey: 'FEATURE_Y_ENABLED', enabled: false },
      { flagKey: '', enabled: true },
    ])
  })

  it('data が無い応答は空配列（閉鎖判定側で閉に倒す）', async () => {
    apiMock.mockResolvedValue({})
    expect(await useFeatureFlagsApi().getAnonymousFlags()).toEqual([])
  })
})
