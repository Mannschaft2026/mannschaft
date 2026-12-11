import { describe, it, expect, beforeEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * 先行リリース A4-1 T4（CMP-261201-2347）: 閉鎖状態（closureState）の取得（試練・red 先行）。
 *
 * AC-13 取得は 1 セッション 1 回（同時呼び出しは 1 本に束ねる）。SSR の pinia state を引き継いだら 0 回
 * AC-14 取得失敗は unknown のまま呼び出し元へ伝える（閉鎖とも表示とも誤変換しない）。次回の再試行は封じない
 */

const apiMock = {
  getPublicFlags: vi.fn(),
  getAnonymousFlags: vi.fn(),
}

vi.mock('~/composables/useFeatureFlagsApi', () => ({
  useFeatureFlagsApi: () => apiMock,
}))

const KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'

describe('useFeatureFlagStore の閉鎖状態', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    apiMock.getPublicFlags.mockReset()
    apiMock.getAnonymousFlags.mockReset()
  })

  it('取得前は unknown', () => {
    expect(useFeatureFlagStore().closureState).toBe('unknown')
  })

  it.each([
    [[{ flagKey: KEY, enabled: false }], 'closed'],
    [[{ flagKey: KEY, enabled: true }], 'open'],
    // 行が無い応答は BE と同じ向きで閉鎖に倒す（fail-closed）。
    [[], 'closed'],
    [[{ flagKey: 'FEATURE_OTHER_ENABLED', enabled: true }], 'closed'],
  ])('公開 API の応答 %j → %s', async (flags, expected) => {
    apiMock.getAnonymousFlags.mockResolvedValue(flags)
    const store = useFeatureFlagStore()
    await store.loadClosureState()
    expect(store.closureState).toBe(expected)
    // 認証必須の API は叩かない（未ログインでも取得できる公開 API だけを使う）。
    expect(apiMock.getPublicFlags).not.toHaveBeenCalled()
  })

  it('(AC-13) 同時多重呼び出しは 1 本に束ね、取得後の呼び出しは API を叩かない', async () => {
    let resolveFetch: ((v: { flagKey: string; enabled: boolean }[]) => void) | undefined
    apiMock.getAnonymousFlags.mockReturnValue(
      new Promise((r) => {
        resolveFetch = r
      }),
    )
    const store = useFeatureFlagStore()

    const calls = [store.loadClosureState(), store.loadClosureState(), store.loadClosureState()]
    resolveFetch!([{ flagKey: KEY, enabled: false }])
    await Promise.all(calls)
    await store.loadClosureState()
    await store.loadClosureState()

    expect(apiMock.getAnonymousFlags).toHaveBeenCalledTimes(1)
    expect(store.closureState).toBe('closed')
  })

  it('(AC-13) SSR の pinia state を引き継いだら 0 回', async () => {
    const pinia = createPinia()
    pinia.state.value.featureFlags = { closureState: 'closed' }
    setActivePinia(pinia)
    const store = useFeatureFlagStore()

    await store.loadClosureState()

    expect(store.closureState).toBe('closed')
    expect(apiMock.getAnonymousFlags).not.toHaveBeenCalled()
  })

  it('(AC-14) 失敗は握りつぶさず reject し、unknown のまま。次回は再試行する', async () => {
    apiMock.getAnonymousFlags.mockRejectedValueOnce(new Error('network error'))
    const store = useFeatureFlagStore()

    await expect(store.loadClosureState()).rejects.toThrow('network error')
    expect(store.closureState).toBe('unknown')

    apiMock.getAnonymousFlags.mockResolvedValueOnce([{ flagKey: KEY, enabled: true }])
    await store.loadClosureState()
    expect(store.closureState).toBe('open')
    expect(apiMock.getAnonymousFlags).toHaveBeenCalledTimes(2)
  })
})
