// @vitest-environment node
// 戦役Z-B 実機E2E SA-12（試練）: 閲覧中（許可ヘッダー付き）の要求に BE が「許可が無効」（SUPPORT_ACCESS_002、
// 運営者に見えない許可の 001）を返したら、useApi は手元の閲覧を終え（expireLocally）、利用者に伝える。
// 許可ヘッダーを付けていない要求（運営画面の操作など）の 001/002 では閲覧状態に触れない。
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'

type FetchOptions = { method?: string; headers?: HeadersInit }
type OnRequest = (context: { request: string; options: FetchOptions }) => void
type OnResponseError = (context: {
  request: string
  options: FetchOptions
  response: { status: number; _data?: unknown; headers: Headers }
}) => Promise<void>

const captured = vi.hoisted(() => ({
  onRequest: undefined as undefined | OnRequest,
  onResponseError: undefined as undefined | OnResponseError,
  toastAdd: vi.fn(),
  expireLocally: vi.fn(),
}))
const auth = { accessToken: null, isAuthenticated: true, user: { id: 5 } }
const desk = { isPinned: false }
const guardian = { isActingAs: false }
const support = { isActive: true, grantId: '0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b', expiresAt: null, expireLocally: captured.expireLocally }
const nuxtApp = () => ({
  $i18n: { t: (key: string) => key },
  $toast: { add: captured.toastAdd },
  vueApp: { onUnmount: vi.fn() },
  hook: vi.fn(),
})
vi.mock('ofetch', () => ({
  ofetch: {
    create: vi.fn((options) => {
      captured.onRequest = options.onRequest
      captured.onResponseError = options.onResponseError
      return vi.fn()
    }),
  },
}))
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'http://localhost:8081' }))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => auth }))
vi.mock('~/stores/useProxyDeskStore', () => ({ useProxyDeskStore: () => desk }))
vi.mock('~/stores/useGuardianshipSwitchStore', () => ({ useGuardianshipSwitchStore: () => guardian }))
vi.mock('~/stores/useSupportAccessStore', () => ({ useSupportAccessStore: () => support }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ capture: vi.fn() }) }))
vi.mock('#app/nuxt', () => ({ useRuntimeConfig: () => ({ public: {} }), useNuxtApp: nuxtApp }))
const { useApi } = await import('./useApi')

const GRANT_HEADER = 'X-Support-Access-Grant-Id'

beforeEach(() => {
  captured.toastAdd.mockReset()
  captured.expireLocally.mockReset()
  vi.stubGlobal('useRuntimeConfig', () => ({ public: {} }))
  vi.stubGlobal('useAuthStore', () => auth)
  vi.stubGlobal('useProxyDeskStore', () => desk)
  vi.stubGlobal('useGuardianshipSwitchStore', () => guardian)
  vi.stubGlobal('useSupportAccessStore', () => support)
  vi.stubGlobal('useNuxtApp', nuxtApp)
  vi.stubGlobal('useErrorReport', () => ({ capture: vi.fn() }))
  vi.stubGlobal('navigateTo', vi.fn())
  vi.stubGlobal('usePaywallStore', () => ({ open: vi.fn() }))
  captured.onRequest = undefined
  captured.onResponseError = undefined
})
afterEach(() => vi.unstubAllGlobals())

/**
 * 実際の流れどおり onRequest（閲覧中は本人向け API に許可ヘッダーを付ける。/system-admin には付けない）を通してから、
 * BE の拒否応答を onResponseError に渡す。
 */
async function respond(status: number, code: string, request: string) {
  useApi()
  const options: FetchOptions = { method: 'GET' }
  captured.onRequest!({ request, options })
  await captured.onResponseError!({
    request,
    options,
    response: { status, _data: { error: { code, message: 'x' } }, headers: new Headers() },
  })
  return new Headers(options.headers).has(GRANT_HEADER)
}

const OWN_API = '/api/v1/me/schedules'
const OPERATOR_API = '/api/v1/system-admin/support-access/grants'

describe('戦役Z-B SA-12 useApi: 閲覧中に許可が無効と返ったら手元の閲覧を終える', () => {
  it('SA-12 許可ヘッダー付きの要求が 403 SUPPORT_ACCESS_002 なら expireLocally し、「閲覧を終了します」を伝える', async () => {
    expect(await respond(403, 'SUPPORT_ACCESS_002', OWN_API)).toBe(true)
    expect(captured.expireLocally).toHaveBeenCalledTimes(1)
    expect(captured.toastAdd).toHaveBeenCalledWith(expect.objectContaining({ summary: 'supportAccess.error.notActive' }))
  })

  it('SA-12 許可ヘッダー付きの要求が 404 SUPPORT_ACCESS_001（運営者に見えない許可）でも同じく終える', async () => {
    expect(await respond(404, 'SUPPORT_ACCESS_001', OWN_API)).toBe(true)
    expect(captured.expireLocally).toHaveBeenCalledTimes(1)
    expect(captured.toastAdd).toHaveBeenCalledWith(expect.objectContaining({ summary: 'supportAccess.error.notActive' }))
  })

  it('SA-12 許可ヘッダーを付けていない要求の 001/002（運営画面の操作）では閲覧状態に触れない', async () => {
    expect(await respond(403, 'SUPPORT_ACCESS_002', OPERATOR_API)).toBe(false)
    expect(await respond(404, 'SUPPORT_ACCESS_001', OPERATOR_API)).toBe(false)
    expect(captured.expireLocally).not.toHaveBeenCalled()
  })

  it('SA-12 閲覧のみの拒否（003）では閲覧を終えない', async () => {
    expect(await respond(403, 'SUPPORT_ACCESS_003', OWN_API)).toBe(true)
    expect(captured.expireLocally).not.toHaveBeenCalled()
  })
})
