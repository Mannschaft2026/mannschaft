/**
 * 陣 A4-7 T8b（CMP-261217-2355）: ルートガードが初回の閉鎖状態の取得（A）を待つ間に、公開フラグが閉鎖を返して
 * 取り直し（B）が始まる。完了順序がどうであれ、ガードは B の結果で判定する（実際のストアを使う）。
 * 通信障害（B の失敗）は 503 で、閉鎖表示（404）に誤変換しない。表は featureFlags.closureTable.spec.ts の O1〜O8。
 */
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { RouteLocationNormalized } from 'vue-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { runFeatureGate } from '~/middleware/feature-gate.global'
import { useFeatureFlagStore } from '~/stores/featureFlags'

const { getAnonymousFlags, getPublicFlags } = vi.hoisted(() => ({ getAnonymousFlags: vi.fn(), getPublicFlags: vi.fn() }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags, getPublicFlags }))
mockNuxtImport('useAuthStore', () => () => ({ isAuthenticated: false }))

type Flags = Array<{ flagKey: string; enabled: boolean }>
const flag = (enabled: boolean): Flags => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled }]
function deferred() {
  let resolve!: (value: Flags) => void
  let reject!: (reason: Error) => void
  const promise = new Promise<Flags>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

type Result = '閉鎖' | '開放' | '失敗'
const CASES = (['A', 'B'] as const).flatMap(first =>
  (['成功', '失敗'] as const).flatMap(resultA =>
    (['閉鎖', '開放', '失敗'] as const).map(resultB => [first, resultA, resultB as Result] as const)))

describe('ルートガードと閉鎖状態の取得の完了順序', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    getAnonymousFlags.mockReset()
    getPublicFlags.mockReset()
    vi.spyOn(console, 'error').mockImplementation(() => {})
  })

  it.each(CASES)('先に %s が確定（A %s・B %s）', async (first, resultA, resultB) => {
    const a = deferred()
    const b = deferred()
    getAnonymousFlags.mockReturnValueOnce(a.promise).mockReturnValueOnce(b.promise)
    getPublicFlags.mockResolvedValue(flag(false))
    const outcome = runFeatureGate({ path: '/jobs' } as unknown as RouteLocationNormalized, { isServer: false })
      .then(() => ({ statusCode: 200 }), (error: { statusCode?: number }) => error)
    await flushPromises()
    const publics = useFeatureFlagStore().loadPublicFlags()
    await flushPromises()

    const settleA = () => resultA === '成功' ? a.resolve(flag(true)) : a.reject(new Error('A'))
    const settleB = () => resultB === '失敗' ? b.reject(new Error('B')) : b.resolve(flag(resultB === '開放'))
    for (const step of first === 'A' ? [settleA, settleB] : [settleB, settleA]) {
      step()
      await flushPromises()
    }

    await publics
    const status = resultB === '閉鎖' ? 404 : resultB === '開放' ? 200 : 503
    expect((await outcome).statusCode).toBe(status)
  })
})
