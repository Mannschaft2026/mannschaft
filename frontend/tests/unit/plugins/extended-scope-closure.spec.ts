import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { startClosureStateLoading, type ClosureLoadingApp } from '~/plugins/extended-scope-closure'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * 先行リリース A4-2 T1（CMP-261201-2347）: 起動時に閉鎖状態を取るプラグイン。
 *
 * - SSR で取得し、pinia の state としてハイドレーションへ引き継ぐ（クライアントで二重取得しない）
 * - SSR で取れなかった（unknown のまま）ならクライアントがハイドレーション後に取り直す
 * - 失敗は握りつぶさずログに出し、unknown（= 範囲外への導線を隠す fail-closed）のまま保持する。次の画面遷移で再試行する
 */

const apiMock = {
  getPublicFlags: vi.fn(),
  getAnonymousFlags: vi.fn(),
}

vi.mock('~/composables/useFeatureFlagsApi', () => ({
  useFeatureFlagsApi: () => apiMock,
}))

const KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'

function fakeApp(isHydrating: boolean) {
  const hooks = new Map<string, Array<() => void>>()
  const app: ClosureLoadingApp = {
    isHydrating,
    hook: (name: string, fn: () => void) => {
      hooks.set(name, [...(hooks.get(name) ?? []), fn])
      return () => {}
    },
  }
  const fire = (name: string) => (hooks.get(name) ?? []).forEach((fn) => fn())
  return { app, fire }
}

describe('extended-scope-closure プラグイン', () => {
  let errorSpy: ReturnType<typeof vi.spyOn>

  beforeEach(() => {
    setActivePinia(createPinia())
    apiMock.getAnonymousFlags.mockReset()
    apiMock.getPublicFlags.mockReset()
    errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
  })

  afterEach(() => {
    errorSpy.mockRestore()
  })

  it('SSR では取得を待ってから描画へ進む（閉鎖表に当たらない範囲内ページでも取る）', async () => {
    apiMock.getAnonymousFlags.mockResolvedValue([{ flagKey: KEY, enabled: false }])
    const { app } = fakeApp(false)
    await startClosureStateLoading(app, { isServer: true })
    expect(useFeatureFlagStore().closureState).toBe('closed')
    expect(apiMock.getAnonymousFlags).toHaveBeenCalledTimes(1)
    // 認証必須の API は叩かない。
    expect(apiMock.getPublicFlags).not.toHaveBeenCalled()
  })

  it('SSR の取得失敗は SSR を落とさずログに残し、unknown のまま保持する', async () => {
    apiMock.getAnonymousFlags.mockRejectedValue(new Error('boom'))
    const { app } = fakeApp(false)
    await expect(startClosureStateLoading(app, { isServer: true })).resolves.toBeUndefined()
    expect(useFeatureFlagStore().closureState).toBe('unknown')
    expect(errorSpy).toHaveBeenCalled()
  })

  it('SSR で取った値をハイドレーションで引き継いだら、クライアントは取り直さない', async () => {
    const pinia = createPinia()
    pinia.state.value.featureFlags = { closureState: 'open' }
    setActivePinia(pinia)
    const { app, fire } = fakeApp(true)
    await startClosureStateLoading(app, { isServer: false })
    fire('app:mounted')
    fire('page:finish')
    await flushPromises()
    expect(useFeatureFlagStore().closureState).toBe('open')
    expect(apiMock.getAnonymousFlags).not.toHaveBeenCalled()
  })

  it('SSR で取れずに unknown で引き継いだら、ハイドレーション後（app:mounted）に取り直す', async () => {
    apiMock.getAnonymousFlags.mockResolvedValue([{ flagKey: KEY, enabled: true }])
    const { app, fire } = fakeApp(true)
    await startClosureStateLoading(app, { isServer: false })
    // ハイドレーション前には状態を変えない（SSR 出力と食い違わせない）。
    expect(apiMock.getAnonymousFlags).not.toHaveBeenCalled()
    fire('app:mounted')
    await flushPromises()
    expect(useFeatureFlagStore().closureState).toBe('open')
    expect(apiMock.getAnonymousFlags).toHaveBeenCalledTimes(1)
  })

  it('SSR を経ない起動（ハイドレーションなし）では即座に取得する', async () => {
    apiMock.getAnonymousFlags.mockResolvedValue([{ flagKey: KEY, enabled: false }])
    const { app } = fakeApp(false)
    await startClosureStateLoading(app, { isServer: false })
    await flushPromises()
    expect(useFeatureFlagStore().closureState).toBe('closed')
  })

  it('クライアントの取得失敗はログに出して unknown を保持し、次の画面遷移で再試行する', async () => {
    apiMock.getAnonymousFlags
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce([{ flagKey: KEY, enabled: false }])
    const { app, fire } = fakeApp(false)
    await startClosureStateLoading(app, { isServer: false })
    await flushPromises()
    expect(useFeatureFlagStore().closureState).toBe('unknown')
    expect(errorSpy).toHaveBeenCalled()

    fire('page:finish')
    await flushPromises()
    expect(useFeatureFlagStore().closureState).toBe('closed')
    expect(apiMock.getAnonymousFlags).toHaveBeenCalledTimes(2)

    // 確定後の遷移では取り直さない。
    fire('page:finish')
    await flushPromises()
    expect(apiMock.getAnonymousFlags).toHaveBeenCalledTimes(2)
  })
})
