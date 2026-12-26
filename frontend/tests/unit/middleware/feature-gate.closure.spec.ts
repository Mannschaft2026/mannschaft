import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { RouteLocationNormalized } from 'vue-router'
import featureGateMiddleware, { runFeatureGate } from '~/middleware/feature-gate.global'
import { GATE_FALLBACK_PATH } from '~/constants/featureGates'

/**
 * 先行リリース A4-1 T4（CMP-261201-2347）: 範囲外ルートの閉鎖（middleware）の試練（red 先行）。
 *
 * AC-7  どちらにも当たらないパスではストアに触れない
 * AC-9  閉で直打ち → 未ログイン／一般／保護者同意待ち／SYSTEM_ADMIN／他テナント slug／存在しない slug で同一の 404 閉鎖
 * AC-12 開では機能別キー OFF は従来のトースト＋/dashboard、両方 ON なら表示
 * AC-13 SPA 内遷移でも閉鎖。取得済み（SSR 引き継ぎ含む）なら取り直さない
 * AC-14 取得失敗: SSR は defer＋ログ、クライアントは 503（閉鎖にも素通しにも誤変換しない）
 *
 * `import.meta.server` は vitest では切り替えられないため、SSR の分岐は middleware 本体
 * `runFeatureGate(to, { isServer })` を直接呼んで検証する（default export はこれに `import.meta.server` を渡すだけ）。
 */

const mockNavigateTo = vi.fn()
mockNuxtImport(
  'navigateTo',
  () =>
    (...args: unknown[]) =>
      mockNavigateTo(...args),
)

type ClosureState = 'open' | 'closed' | 'unknown'

interface StoreStub {
  publicLoaded: boolean
  isEnabled: (key: string) => boolean
  loadPublicFlags: () => Promise<void>
  closureState: ClosureState
  loadClosureState: () => Promise<void>
}

let storeStub: StoreStub
mockNuxtImport('useFeatureFlagStore', () => () => storeStub)

interface AuthStub {
  isAuthenticated: boolean
  isPendingParentalConsent?: boolean
  isSystemAdmin?: boolean
}
let authStub: AuthStub
mockNuxtImport('useAuthStore', () => () => authStub)

function route(path: string): RouteLocationNormalized {
  return { path, fullPath: path } as unknown as RouteLocationNormalized
}

function makeStore(overrides: Partial<StoreStub> = {}): StoreStub {
  return {
    publicLoaded: true,
    isEnabled: vi.fn(() => true),
    loadPublicFlags: vi.fn(async () => {}),
    closureState: 'closed',
    loadClosureState: vi.fn(async () => {}),
    ...overrides,
  }
}

let sharedToastAdd: ReturnType<typeof vi.fn> | undefined
function installToast(): ReturnType<typeof vi.fn> {
  const nuxtApp = useNuxtApp()
  const holder = nuxtApp as unknown as Record<string, unknown>
  if (!sharedToastAdd) {
    sharedToastAdd = vi.fn()
    const existing = holder.$toast as { add?: unknown } | undefined
    if (existing && typeof existing.add === 'function') {
      ;(existing as { add: unknown }).add = sharedToastAdd
    } else {
      nuxtApp.provide('toast', { add: sharedToastAdd })
    }
  }
  sharedToastAdd.mockReset()
  return sharedToastAdd
}

async function captureThrown(
  run: () => Promise<unknown>,
): Promise<{ statusCode?: number; fatal?: boolean; data?: unknown } | undefined> {
  try {
    await run()
  } catch (error) {
    return error as { statusCode?: number; fatal?: boolean; data?: unknown }
  }
  return undefined
}

const CLOSED_PAYLOAD = { statusCode: 404, fatal: true, data: { reason: 'FEATURE_DISABLED' } }

describe('feature-gate.global ミドルウェアの範囲外ルート閉鎖', () => {
  let toastAdd: ReturnType<typeof vi.fn>

  beforeEach(() => {
    mockNavigateTo.mockReset()
    storeStub = makeStore()
    authStub = { isAuthenticated: true }
    toastAdd = installToast()
  })

  afterEach(() => {
    sharedToastAdd?.mockReset()
    vi.restoreAllMocks()
  })

  it('default export は runFeatureGate と同じ判定をする（クライアント）', async () => {
    const thrown = await captureThrown(() =>
      Promise.resolve(featureGateMiddleware(route('/pricing'), route('/'))),
    )
    expect(thrown).toMatchObject(CLOSED_PAYLOAD)
  })

  it.each<[string, AuthStub, string]>([
    ['未ログイン', { isAuthenticated: false }, '/teams/my-team/shifts'],
    ['一般（権限あり）', { isAuthenticated: true }, '/teams/my-team/shifts'],
    [
      '一般（権限なし・他テナントの slug）',
      { isAuthenticated: true },
      '/teams/other-tenant-team/shifts',
    ],
    ['存在しない slug', { isAuthenticated: true }, '/teams/no-such-team-zzz/shifts'],
    [
      '保護者同意待ち',
      { isAuthenticated: true, isPendingParentalConsent: true },
      '/teams/my-team/shifts',
    ],
    ['SYSTEM_ADMIN', { isAuthenticated: true, isSystemAdmin: true }, '/teams/my-team/shifts'],
    ['未ログインの公開 LP 系（/pricing）', { isAuthenticated: false }, '/pricing'],
    ['具体値の閉鎖（/features/shift）', { isAuthenticated: false }, '/features/shift'],
  ])(
    '(AC-9) 閉で %s が直打ち → 同一の 404 閉鎖（遷移・トーストなし）',
    async (_label, auth, path) => {
      authStub = auth
      for (const isServer of [true, false]) {
        const thrown = await captureThrown(() => runFeatureGate(route(path), { isServer }))
        expect(thrown).toMatchObject(CLOSED_PAYLOAD)
        // reason 以外の情報を data に載せない（画面から区別できる材料を作らない）。
        expect(thrown?.data).toEqual({ reason: 'FEATURE_DISABLED' })
      }
      expect(mockNavigateTo).not.toHaveBeenCalled()
      expect(toastAdd).not.toHaveBeenCalled()
      // 機能別キー（認証必須の API）は評価・取得しない。
      expect(storeStub.isEnabled).not.toHaveBeenCalled()
      expect(storeStub.loadPublicFlags).not.toHaveBeenCalled()
    },
  )

  it('(AC-7) どちらにも当たらないパスはストアに触れない（閉鎖状態も取得しない）', async () => {
    storeStub = makeStore({ closureState: 'unknown' })
    for (const isServer of [true, false]) {
      expect(await runFeatureGate(route('/dashboard'), { isServer })).toBeUndefined()
    }
    expect(storeStub.loadClosureState).not.toHaveBeenCalled()
    expect(storeStub.isEnabled).not.toHaveBeenCalled()
    expect(mockNavigateTo).not.toHaveBeenCalled()
  })

  it('(AC-12) 開で機能別キー OFF は従来どおりトースト＋/dashboard', async () => {
    storeStub = makeStore({ closureState: 'open', isEnabled: vi.fn(() => false) })
    await runFeatureGate(route('/teams/my-team/shifts'), { isServer: false })
    expect(storeStub.isEnabled).toHaveBeenCalledWith('FEATURE_SHIFT_ENABLED')
    expect(mockNavigateTo).toHaveBeenCalledWith(GATE_FALLBACK_PATH, { replace: true })
    expect(toastAdd).toHaveBeenCalledTimes(1)
  })

  it('(AC-12) 開で機能別キー ON なら表示（AND の両方 ON）', async () => {
    storeStub = makeStore({ closureState: 'open', isEnabled: vi.fn(() => true) })
    expect(
      await runFeatureGate(route('/teams/my-team/shifts'), { isServer: false }),
    ).toBeUndefined()
    expect(mockNavigateTo).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it('(AC-12) 開でも SSR・未ログインの機能別キー判定は従来どおり（defer / pass）', async () => {
    storeStub = makeStore({ closureState: 'open', isEnabled: vi.fn(() => false) })
    expect(await runFeatureGate(route('/teams/my-team/shifts'), { isServer: true })).toBeUndefined()
    authStub = { isAuthenticated: false }
    expect(
      await runFeatureGate(route('/teams/my-team/shifts'), { isServer: false }),
    ).toBeUndefined()
    expect(storeStub.isEnabled).not.toHaveBeenCalled()
    expect(mockNavigateTo).not.toHaveBeenCalled()
  })

  it('(AC-13) 未取得なら取得してから判定する（未ログインでも公開 API で取得）', async () => {
    authStub = { isAuthenticated: false }
    const loadClosureState = vi.fn(async () => {
      storeStub.closureState = 'closed'
    })
    storeStub = makeStore({ closureState: 'unknown', loadClosureState })

    const thrown = await captureThrown(() =>
      runFeatureGate(route('/teams/my-team/shifts'), { isServer: false }),
    )

    expect(loadClosureState).toHaveBeenCalledTimes(1)
    expect(thrown).toMatchObject(CLOSED_PAYLOAD)
  })

  it('(AC-13) SPA 内遷移を重ねても、取得済み（SSR 引き継ぎ含む）なら取り直さず毎回閉鎖する', async () => {
    storeStub = makeStore({ closureState: 'closed' })
    for (const path of ['/teams/my-team/shifts', '/pricing', '/shift/1', '/teams/my-team/shifts']) {
      const thrown = await captureThrown(() => runFeatureGate(route(path), { isServer: false }))
      expect(thrown).toMatchObject(CLOSED_PAYLOAD)
    }
    expect(storeStub.loadClosureState).not.toHaveBeenCalled()
  })

  it('(AC-14) クライアントで取得失敗 → 503 fatal（404 閉鎖にも素通しにもしない）', async () => {
    const loadClosureState = vi.fn(async () => {
      throw new Error('network error')
    })
    storeStub = makeStore({ closureState: 'unknown', loadClosureState })

    const thrown = await captureThrown(() => runFeatureGate(route('/pricing'), { isServer: false }))

    expect(thrown?.statusCode).toBe(503)
    expect(thrown?.fatal).toBe(true)
    expect(mockNavigateTo).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it('(AC-14) SSR で取得失敗 → 判定をクライアントへ持ち越し（defer）、サーバーログに残す', async () => {
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
    const loadClosureState = vi.fn(async () => {
      throw new Error('network error')
    })
    storeStub = makeStore({
      closureState: 'unknown',
      loadClosureState,
      isEnabled: vi.fn(() => false),
    })

    const result = await runFeatureGate(route('/teams/my-team/shifts'), { isServer: true })

    expect(result).toBeUndefined()
    expect(consoleError).toHaveBeenCalledTimes(1)
    expect(storeStub.isEnabled).not.toHaveBeenCalled()
    expect(mockNavigateTo).not.toHaveBeenCalled()
  })

  it('待っていた取得の解決直後に取り直しが始まって未確定に戻っても、その結果を待ってから判定する', async () => {
    const loadClosureState = vi.fn(async () => {
      if (loadClosureState.mock.calls.length === 2) storeStub.closureState = 'open'
    })
    storeStub = makeStore({ closureState: 'unknown', loadClosureState, publicLoaded: true, isEnabled: vi.fn(() => true) })
    expect(await runFeatureGate(route('/pricing'), { isServer: false })).toBeUndefined()
    expect(loadClosureState).toHaveBeenCalledTimes(2)
  })

  it('取得が解決しても閉鎖状態が確定しない異常系は fail-closed（閉鎖表示）', async () => {
    storeStub = makeStore({ closureState: 'unknown', loadClosureState: vi.fn(async () => {}) })
    const thrown = await captureThrown(() => runFeatureGate(route('/pricing'), { isServer: false }))
    expect(thrown).toMatchObject(CLOSED_PAYLOAD)
  })
})
