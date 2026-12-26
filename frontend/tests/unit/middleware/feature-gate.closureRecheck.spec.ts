/**
 * 陣 A4-7 T8b（CMP-261217-2355）: ルートガードは、取得のたびに閉鎖を最優先で判定し直す。
 * 閉鎖表と機能別ゲートの両方に当たる `/jobs`・`/shift` で、公開フラグの取得中に閉鎖状態が変わる場合の表。
 *
 * | 公開フラグ取得後の閉鎖状態 | 取り直し（loadClosureState） | 結果 |
 * |----------------------------|------------------------------|------|
 * | open                       | -                            | 機能別キーの判定（ON は表示、OFF は /dashboard） |
 * | closed                     | -                            | 閉鎖表示（404） |
 * | unknown                    | closed になる                | 閉鎖表示（404） |
 * | unknown                    | open になる                  | 機能別キーの判定 |
 * | unknown                    | 失敗                         | 503 |
 * | unknown                    | 確定しないまま解決           | 閉鎖表示（404） |
 *
 * 未ログインは公開フラグを取得せず、取得前の閉鎖判定だけで 404 になる（feature-gate.closure.spec.ts）。
 */
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { RouteLocationNormalized } from 'vue-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { runFeatureGate } from '~/middleware/feature-gate.global'
import { GATE_FALLBACK_PATH, matchesExtendedScopeClosure, requiredGateKeys, type ClosureState } from '~/constants/featureGates'

const mockNavigateTo = vi.fn()
mockNuxtImport('navigateTo', () => (...args: unknown[]) => mockNavigateTo(...args))

let storeStub: {
  publicLoaded: boolean
  closureState: ClosureState
  isEnabled: (key: string) => boolean
  loadPublicFlags: () => Promise<void>
  loadClosureState: () => Promise<void>
}
mockNuxtImport('useFeatureFlagStore', () => () => storeStub)
mockNuxtImport('useAuthStore', () => () => ({ isAuthenticated: true }))

function makeStore(after: ClosureState, retry: ClosureState | 'fail', gateOn = true) {
  const store = {
    publicLoaded: false,
    closureState: 'open' as ClosureState,
    isEnabled: () => gateOn && store.closureState !== 'closed',
    loadPublicFlags: vi.fn(async () => {
      store.publicLoaded = true
      store.closureState = after
    }),
    loadClosureState: vi.fn(async () => {
      if (retry === 'fail') throw new Error('offline')
      store.closureState = retry
    }),
  }
  return store
}

const run = async (path: string) => {
  try {
    await runFeatureGate({ path } as unknown as RouteLocationNormalized, { isServer: false })
  } catch (error) {
    return error as { statusCode?: number; data?: unknown }
  }
  return undefined
}
const CLOSED = { statusCode: 404, fatal: true, data: { reason: 'FEATURE_DISABLED' } }

describe.each(['/jobs', '/shift'])('公開フラグ取得後の閉鎖の再判定 %s', (path) => {
  beforeEach(() => mockNavigateTo.mockReset())

  it('前提: 閉鎖表と機能別ゲートの両方に当たる', () => {
    expect(matchesExtendedScopeClosure(path)).toBe(true)
    expect(requiredGateKeys(path)).not.toHaveLength(0)
  })

  it.each<[ClosureState, ClosureState | 'fail']>([
    ['closed', 'closed'],
    ['unknown', 'closed'],
    ['unknown', 'unknown'],
  ])('取得後 %s（取り直し %s）は閉鎖表示で、ダッシュボードへ戻さない', async (after, retry) => {
    storeStub = makeStore(after, retry)
    expect(await run(path)).toMatchObject(CLOSED)
    expect(mockNavigateTo).not.toHaveBeenCalled()
  })

  it('取り直しに失敗したら 503', async () => {
    storeStub = makeStore('unknown', 'fail')
    expect(await run(path)).toMatchObject({ statusCode: 503 })
    expect(mockNavigateTo).not.toHaveBeenCalled()
  })

  it.each<[ClosureState, ClosureState]>([['open', 'open'], ['unknown', 'open']])(
    '取得後 %s（取り直し %s）で機能別キー ON なら表示する', async (after, retry) => {
      storeStub = makeStore(after, retry)
      expect(await run(path)).toBeUndefined()
      expect(mockNavigateTo).not.toHaveBeenCalled()
    })

  it('取得後 open で機能別キー OFF は従来どおり /dashboard へ戻す', async () => {
    storeStub = makeStore('open', 'open', false)
    expect(await run(path)).toBeUndefined()
    expect(mockNavigateTo).toHaveBeenCalledWith(GATE_FALLBACK_PATH, { replace: true })
  })
})
