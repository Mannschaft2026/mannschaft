/**
 * S11（陣 A4-7 T8b。CMP-261217-2355）: `refreshClosureState()` は取得済みでも取り直し、同時の呼び出しを束ね、失敗すると unknown。
 */
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useExtendedScope } from '~/composables/useExtendedScope'
import { useFeatureFlagStore } from '~/stores/featureFlags'

const { getAnonymousFlags, getPublicFlags } = vi.hoisted(() => ({ getAnonymousFlags: vi.fn(), getPublicFlags: vi.fn() }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags, getPublicFlags }))

const flag = (enabled: boolean) => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled }]

describe('featureFlags.refreshClosureState', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    getAnonymousFlags.mockReset()
    getPublicFlags.mockReset()
  })

  const KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'

  it.each([true, false])('認証側の公開フラグ（useExtendedScope が読む）も %s に追従する', async (enabled) => {
    getPublicFlags.mockResolvedValue(flag(!enabled))
    getAnonymousFlags.mockResolvedValue(flag(enabled))
    const store = useFeatureFlagStore()
    await store.loadPublicFlags()
    await store.refreshClosureState()
    expect(store.isEnabled(KEY)).toBe(enabled)
  })

  it('再取得に失敗したら認証側の公開フラグも閉鎖側にする', async () => {
    getPublicFlags.mockResolvedValue(flag(true))
    getAnonymousFlags.mockRejectedValue(new Error('offline'))
    const store = useFeatureFlagStore()
    await store.loadPublicFlags()
    await expect(store.refreshClosureState()).rejects.toThrow('offline')
    expect(store.isEnabled(KEY)).toBe(false)
  })

  it('再取得に失敗した後、通常の取得で開放に戻れば useExtendedScope の側も戻る（再検分 P2）', async () => {
    getPublicFlags.mockResolvedValue(flag(true))
    getAnonymousFlags.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(flag(true))
    const store = useFeatureFlagStore()
    await store.loadPublicFlags()
    await expect(store.refreshClosureState()).rejects.toThrow('offline')
    expect(store.isEnabled(KEY)).toBe(false)
    await store.loadClosureState()
    expect(store.publicLoaded).toBe(true)
    expect(store.isEnabled(KEY)).toBe(true)
  })

  it('閉鎖状態が確定していれば、useExtendedScope の側はそれに従う', async () => {
    getPublicFlags.mockResolvedValue(flag(true))
    getAnonymousFlags.mockResolvedValue(flag(false))
    const store = useFeatureFlagStore()
    await store.loadClosureState()
    await store.loadPublicFlags()
    expect(store.isEnabled(KEY)).toBe(false)
  })

  it('再取得より前に始まった公開フラグの取得は、開閉を古い値に戻さない', async () => {
    let finishOld!: (v: ReturnType<typeof flag>) => void
    getPublicFlags.mockImplementation(() => new Promise((resolve) => { finishOld = resolve }))
    getAnonymousFlags.mockResolvedValue(flag(false))
    const store = useFeatureFlagStore()
    const old = store.loadPublicFlags()
    await store.refreshClosureState()
    finishOld([...flag(true), { flagKey: 'OTHER', enabled: true }])
    await old
    expect(store.isEnabled(KEY)).toBe(false)
    expect(store.isEnabled('OTHER')).toBe(true)
  })

  it('取得済みでも取り直して開閉を更新する', async () => {
    getAnonymousFlags.mockResolvedValueOnce(flag(false)).mockResolvedValueOnce(flag(true))
    const store = useFeatureFlagStore()
    await store.loadClosureState()
    expect(store.closureState).toBe('closed')
    await store.refreshClosureState()
    expect(store.closureState).toBe('open')
    expect(getAnonymousFlags).toHaveBeenCalledTimes(2)
  })

  it('同時の呼び出しは 1 本に束ねる', async () => {
    let finish!: (v: ReturnType<typeof flag>) => void
    getAnonymousFlags.mockImplementation(() => new Promise((resolve) => { finish = resolve }))
    const store = useFeatureFlagStore()
    const a = store.refreshClosureState()
    const b = store.refreshClosureState()
    finish(flag(true))
    await Promise.all([a, b])
    expect(getAnonymousFlags).toHaveBeenCalledTimes(1)
    expect(store.closureState).toBe('open')
  })

  it('失敗したら unknown にして失敗を伝え、次は再試行する', async () => {
    getAnonymousFlags.mockResolvedValueOnce(flag(true)).mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(flag(false))
    const store = useFeatureFlagStore()
    await store.loadClosureState()
    await expect(store.refreshClosureState()).rejects.toThrow('offline')
    expect(store.closureState).toBe('unknown')
    await store.refreshClosureState()
    expect(store.closureState).toBe('closed')
  })

  it('先に始まった古い取得の応答は、強制の再取得を上書きしない', async () => {
    let finishOld!: (v: ReturnType<typeof flag>) => void
    getAnonymousFlags
      .mockImplementationOnce(() => new Promise((resolve) => { finishOld = resolve }))
      .mockResolvedValueOnce(flag(false))
    const store = useFeatureFlagStore()
    const old = store.loadClosureState()
    await store.refreshClosureState()
    finishOld(flag(true))
    await old
    expect(store.closureState).toBe('closed')
  })

  // 3 回目の再検分 P2: SSR のキャッシュから引き継いだ古い開閉より、後から届いた公開フラグを放置しない
  it.each([
    ['open', false, 'closed'],
    ['closed', true, 'open'],
  ] as const)('引き継いだ %s と公開フラグ %s が食い違えば閉鎖状態を取り直す', async (carried, now, expected) => {
    getPublicFlags.mockResolvedValue(flag(now))
    getAnonymousFlags.mockResolvedValue(flag(now))
    const store = useFeatureFlagStore()
    store.closureState = carried
    const scope = useExtendedScope()
    await scope.ensureLoaded()
    expect(getAnonymousFlags).toHaveBeenCalledTimes(1)
    expect(store.closureState).toBe(expected)
    expect(scope.isOpen.value).toBe(now)
  })

  it('取り直しの結果が出るまでと、取り直しに失敗したときは閉鎖側にする', async () => {
    getPublicFlags.mockResolvedValue(flag(false))
    let fail!: (reason: Error) => void
    getAnonymousFlags.mockImplementation(() => new Promise((_resolve, reject) => { fail = reject }))
    const logged = vi.spyOn(console, 'error').mockImplementation(() => {})
    const store = useFeatureFlagStore()
    store.closureState = 'open'
    const loading = store.loadPublicFlags()
    await vi.waitFor(() => expect(getAnonymousFlags).toHaveBeenCalled())
    expect(store.isEnabled(KEY)).toBe(false)
    expect(store.closureState).toBe('unknown')
    fail(new Error('offline'))
    await loading
    expect(store.publicLoaded).toBe(true)
    expect(store.isEnabled(KEY)).toBe(false)
    expect(logged).toHaveBeenCalled()
    logged.mockRestore()
  })

  it('公開フラグより前に始まった閉鎖状態の取得が古い開放を返しても、取り直す', async () => {
    let finishOld!: (v: ReturnType<typeof flag>) => void
    getAnonymousFlags
      .mockImplementationOnce(() => new Promise((resolve) => { finishOld = resolve }))
      .mockResolvedValue(flag(false))
    getPublicFlags.mockResolvedValue(flag(false))
    const store = useFeatureFlagStore()
    const closure = store.loadClosureState()
    const publics = store.loadPublicFlags()
    await Promise.resolve()
    finishOld(flag(true))
    await Promise.all([closure, publics])
    expect(store.closureState).toBe('closed')
    expect(store.isEnabled(KEY)).toBe(false)
  })

  it('一致していれば取り直さない', async () => {
    getPublicFlags.mockResolvedValue(flag(true))
    const store = useFeatureFlagStore()
    store.closureState = 'open'
    await store.loadPublicFlags()
    expect(getAnonymousFlags).not.toHaveBeenCalled()
    expect(store.isEnabled(KEY)).toBe(true)
  })
})
