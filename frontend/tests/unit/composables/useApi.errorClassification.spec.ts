/**
 * 陣 A4-7 T8a（CMP-261217-2355）: `useApi` が投げる例外の種類ごとに、読み込みの判定（`isTransientLoadError`。取得済みの
 * 内容を保ってよいか）と、書き込みの結果の分類（`isUnknownWriteOutcome`。サーバーが受け付けたかもしれないか）を固定する。
 * 例外は、本物の `useApi`・`ofetch` の hook から出たものを使う（外部の通信だけを差し替える）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { getAuthSessionContext } from '~/composables/authSessionContext'
import { useAuthStore } from '~/stores/useAuthStore'
import { isTransientLoadError, isUnknownWriteOutcome } from '~/utils/loadError'

const external = vi.hoisted(() => ({ fetch: vi.fn<typeof fetch>() }))
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: original.ofetch.create({}, { fetch: external.fetch }) }
})
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'http://synthetic.invalid' }))
mockNuxtImport('navigateTo', () => vi.fn())
mockNuxtImport('useChatTabsStore', () => () => ({ clearAll: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ capture: vi.fn() }))
mockNuxtImport('useProxyDeskStore', () => () => ({ isPinned: false }))
mockNuxtImport('useGuardianshipSwitchStore', () => () => ({ isActingAs: false }))
mockNuxtImport('useSupportAccessStore', () => () => ({ isActive: false, grantId: null, expiresAt: null }))
const { useApi, disarmProactiveRefresh } = await import('~/composables/useApi')

const user = (id: number) => ({ id, email: 'synthetic@example.invalid', fullName: 'Synthetic', profileImageUrl: null })
const json = (status: number, code = 'X') => new Response(JSON.stringify(status < 300 ? { data: { accessToken: 'new', refreshToken: 'new-r' } } : { error: { code } }), { status, headers: { 'Content-Type': 'application/json' } })
const isRefresh = (request: unknown) => String(request).endsWith('/api/v1/auth/refresh')

async function signIn() {
  const auth = useAuthStore()
  vi.spyOn(auth, 'clearUserCaches').mockResolvedValue()
  await auth.setUser(user(1))
  auth.setTokens('access', 'refresh')
  return auth
}
const switchAccount = async () => {
  const auth = useAuthStore()
  await auth.logout()
  await auth.setUser(user(2))
}
/** 本体の要求には `main`、認証の更新には `refresh` を返す。 */
function transport(main: () => Response | Promise<Response>, refresh: () => Response | Promise<Response> = () => json(200)) {
  external.fetch.mockImplementation(async request => isRefresh(request) ? refresh() : main())
}
const sequence = (...answers: (() => Response | Promise<Response>)[]) => () => (answers.length > 1 ? answers.shift()! : answers[0]!)()
const thrown = (name: string, message: string) => () => Promise.reject(Object.assign(new Error(message), { name }))

interface Scenario {
  arrange: () => unknown
  error: RegExp
}
const controller = () => new AbortController()
const scenarios: Record<string, Scenario> = {
  '401 → 認証更新が一時的に失敗': { arrange: async () => { await signIn(); transport(() => json(401), () => json(500)) }, error: /token_refresh_transient/ },
  '401 → 認証更新が無効': { arrange: async () => { await signIn(); transport(() => json(401), () => json(401)) }, error: /token_refresh_failed/ },
  '401 → 未ログイン': { arrange: () => { transport(() => json(401)) }, error: /not_authenticated/ },
  '401 → 認証更新の間に本人が切り替わる': {
    arrange: async () => { await signIn(); transport(() => json(401), async () => { await switchAccount(); return json(200) }) },
    error: /AUTH_SESSION_CHANGED/,
  },
  '400 の応答の間に本人が切り替わる': { arrange: async () => { await signIn(); transport(async () => { await switchAccount(); return json(400) }) }, error: /AUTH_SESSION_CHANGED/ },
  '500 の応答の間に本人が切り替わる': { arrange: async () => { await signIn(); transport(async () => { await switchAccount(); return json(500) }) }, error: /AUTH_SESSION_CHANGED/ },
  '送る前に中断': {
    arrange: () => { const c = controller(); c.abort(); transport(() => json(200)); return c.signal },
    error: /AUTH_SESSION_CHANGED/,
  },
  '送った後に中断': { arrange: () => { transport(thrown('AbortError', 'aborted')) }, error: /aborted/ },
  'タイムアウト': { arrange: () => { transport(thrown('TimeoutError', 'signal timed out')) }, error: /timed out/ },
  '通信エラー': { arrange: () => { transport(() => Promise.reject(new TypeError('Failed to fetch'))) }, error: /Failed to fetch/ },
  '401 → 認証更新に成功 → 再送が通信エラー': {
    arrange: async () => { await signIn(); transport(sequence(() => json(401), () => Promise.reject(new TypeError('Failed to fetch')))) },
    error: /Failed to fetch/,
  },
  '401 → 認証更新に成功 → 再送も 401': { arrange: async () => { await signIn(); transport(() => json(401)) }, error: /401/ },
  '400': { arrange: () => { transport(() => json(400)) }, error: /400/ },
  '403': { arrange: async () => { await signIn(); transport(() => json(403)) }, error: /403/ },
  '404': { arrange: () => { transport(() => json(404)) }, error: /404/ },
  '408': { arrange: () => { transport(() => json(408)) }, error: /408/ },
  '409': { arrange: () => { transport(() => json(409)) }, error: /409/ },
  '429': { arrange: () => { transport(() => json(429)) }, error: /429/ },
  '500': { arrange: () => { transport(() => json(500)) }, error: /500/ },
  '503': { arrange: () => { transport(() => json(503)) }, error: /503/ },
  '503 閲覧のみ（ADMIN_010）': { arrange: () => { transport(() => json(503, 'ADMIN_010')) }, error: /503/ },
  '503 完全メンテナンス（ADMIN_011）': { arrange: () => { transport(() => json(503, 'ADMIN_011')) }, error: /503/ },
}

/** [例外の種類, 読み込みで一時的か, 書き込みの結果] */
const TABLE = [
  ['401 → 認証更新が一時的に失敗', true, 'rejected'],
  ['401 → 認証更新が無効', false, 'rejected'],
  ['401 → 未ログイン', false, 'rejected'],
  ['401 → 認証更新の間に本人が切り替わる', false, 'rejected'],
  ['400 の応答の間に本人が切り替わる', false, 'rejected'],
  ['500 の応答の間に本人が切り替わる', false, 'unknown'],
  ['送る前に中断', false, 'rejected'],
  ['送った後に中断', false, 'unknown'],
  ['タイムアウト', true, 'unknown'],
  ['通信エラー', true, 'unknown'],
  ['401 → 認証更新に成功 → 再送が通信エラー', true, 'unknown'],
  ['401 → 認証更新に成功 → 再送も 401', false, 'rejected'],
  ['400', false, 'rejected'],
  ['403', false, 'rejected'],
  ['404', false, 'rejected'],
  ['408', true, 'unknown'],
  ['409', false, 'rejected'],
  ['429', true, 'rejected'],
  ['500', true, 'unknown'],
  ['503', true, 'unknown'],
  // 入口の MaintenanceModeFilter が断るので、サーバーは処理していない
  ['503 閲覧のみ（ADMIN_010）', true, 'rejected'],
  ['503 完全メンテナンス（ADMIN_011）', true, 'rejected'],
] as const

beforeEach(() => {
  setActivePinia(createPinia())
  external.fetch.mockReset()
})
afterEach(() => {
  disarmProactiveRefresh(useAuthStore())
  getAuthSessionContext(useAuthStore()).dispose()
  localStorage.removeItem('tokenExpiresAt')
  vi.restoreAllMocks()
})

describe('useApi の例外 × 読み込みの判定・書き込みの分類', () => {
  it.each(TABLE)('%s', async (name, transient, outcome) => {
    const { arrange, error: expected } = scenarios[name]!
    const prepared = await arrange()
    const signal = prepared instanceof AbortSignal ? prepared : undefined
    const error: unknown = await useApi()('/api/v1/teams/a/permission-groups', { method: 'POST', body: {}, signal })
      .then(() => null, (caught: unknown) => caught)
    expect(String((error as Error | null)?.message)).toMatch(expected)
    expect(isTransientLoadError(error)).toBe(transient)
    expect(isUnknownWriteOutcome(error) ? 'unknown' : 'rejected').toBe(outcome)
  })
})
