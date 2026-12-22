import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, ref } from 'vue'
import type { EffectScope } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'

/**
 * 先行リリース A4-5 T9（CMP-261201-2347）: account の印鑑節の取得。
 *
 * AC-3l 閉鎖中（未取得・失敗を含む）は一覧だけを取り、スコープ別の既定（範囲外）は取りに行かない。開放中は各 1 回
 * AC-3m 一覧と既定は独立に取得する（既定だけ失敗しても一覧は出る。一覧の失敗は黙らずに通知する）
 * AC-1k 未取得→開放の確定で、既定の取得を 1 回だけ始める
 */
const mocks = vi.hoisted(() => ({
  getSeals: vi.fn(),
  getScopeDefaults: vi.fn(),
  error: vi.fn(),
  success: vi.fn(),
}))
const scopeOpen = ref(false)

mockNuxtImport('useSealApi', () => () => ({
  getSeals: mocks.getSeals,
  getScopeDefaults: mocks.getScopeDefaults,
  regenerateSeals: vi.fn(),
  updateScopeDefaults: vi.fn(),
}))
mockNuxtImport('useNotification', () => () => ({ error: mocks.error, success: mocks.success }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useExtendedScopeOpen', () => () => scopeOpen)

const { useAccountSeals: useAccountSealsRaw } = await import('~/composables/useAccountSeals')

/** 各テストの watch を後始末するため、effectScope の中で作る（前のテストの監視が残らないように）。 */
let scope: EffectScope | undefined
function useAccountSeals() {
  scope = effectScope()
  return scope.run(() => useAccountSealsRaw())!
}
afterEach(() => {
  scope?.stop()
  scope = undefined
})

const SEAL = { sealId: 1, userId: 7, variant: 'LAST_NAME', displayText: '山田', svgData: '<svg/>', sealHash: 'h', generationVersion: 1, createdAt: '', updatedAt: '' }
const DEFAULT = { scopeType: 'DEFAULT', scopeId: null, sealId: 1, variant: 'LAST_NAME' }

describe('useAccountSeals（A4-5 T9）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    scopeOpen.value = false
    mocks.getSeals.mockResolvedValue([SEAL])
    mocks.getScopeDefaults.mockResolvedValue([DEFAULT])
  })

  it('AC-3l 閉鎖中は一覧だけを取り、既定（scope-defaults）は要求 0 件', async () => {
    const s = useAccountSeals()
    await s.loadSeals(7)

    expect(mocks.getSeals).toHaveBeenCalledTimes(1)
    expect(mocks.getScopeDefaults).not.toHaveBeenCalled()
    expect(s.seals.value).toEqual([SEAL])
    expect(mocks.error).not.toHaveBeenCalled()
  })

  it('AC-3l 開放中は一覧と既定を各 1 回取得する', async () => {
    scopeOpen.value = true
    const s = useAccountSeals()
    await s.loadSeals(7)

    expect(mocks.getSeals).toHaveBeenCalledTimes(1)
    expect(mocks.getScopeDefaults).toHaveBeenCalledTimes(1)
    expect(s.scopeDefaults.value).toEqual([DEFAULT])
  })

  it('AC-3m 開放中に既定だけ失敗しても一覧は表示され、既定の失敗だけを通知する', async () => {
    scopeOpen.value = true
    mocks.getScopeDefaults.mockRejectedValue(new Error('403'))
    const s = useAccountSeals()
    await s.loadSeals(7)

    expect(s.seals.value).toEqual([SEAL])
    expect(mocks.error).toHaveBeenCalledTimes(1)
    expect(mocks.error).toHaveBeenCalledWith('settings.seal.toast.load_defaults_error')
  })

  it('AC-3m 一覧の取得失敗は握りつぶさず通知する', async () => {
    mocks.getSeals.mockRejectedValue(new Error('500'))
    const s = useAccountSeals()
    await s.loadSeals(7)

    expect(s.seals.value).toEqual([])
    expect(mocks.error).toHaveBeenCalledWith('settings.seal.toast.load_error')
  })

  it('AC-1k 未取得→開放の確定で既定を 1 回だけ取得し、閉鎖の確定では取らない', async () => {
    const s = useAccountSeals()
    await s.loadSeals(7)
    expect(mocks.getScopeDefaults).not.toHaveBeenCalled()

    scopeOpen.value = true
    await flushPromises()
    expect(mocks.getScopeDefaults).toHaveBeenCalledTimes(1)
    expect(mocks.getScopeDefaults).toHaveBeenCalledWith(7)
    expect(s.scopeDefaults.value).toEqual([DEFAULT])

    scopeOpen.value = false
    await flushPromises()
    scopeOpen.value = true
    await flushPromises()
    expect(mocks.getScopeDefaults).toHaveBeenCalledTimes(1)
  })

  it('userId が無ければ何も取得しない', async () => {
    scopeOpen.value = true
    const s = useAccountSeals()
    await s.loadSeals(undefined)
    await flushPromises()
    expect(mocks.getSeals).not.toHaveBeenCalled()
    expect(mocks.getScopeDefaults).not.toHaveBeenCalled()
  })
})
