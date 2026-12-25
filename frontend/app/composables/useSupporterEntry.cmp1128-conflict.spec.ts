// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, nextTick, onBeforeUnmount, ref, shallowRef, toValue, watch, type Ref } from 'vue'
import { useSupporterEntry } from './useSupporterEntry'

/**
 * CMP-261010-1128 アリシゼーション #3（低・FE 試練）: 古いタブで申請して 409 `SUPPORTER_001`（既に申請済み）が返ったら、
 * 文言を出すだけでなく、本人の申請状態（`GET …/follow/status`）と入口（`GET …/supporter-entry`）を取り直して表示を合わせる。
 *
 * 現状（`useSupporterEntry.ts:175`）は文言を出すだけで状態を取り直さないため、別タブで申請済みでもカードは申請前（NONE）のまま
 * 申請ボタンが残り、承認待ち・取消・状態更新が出ない（再読み込みするまで取り消せない）。
 *
 * 試練が定める契約:
 * - 申請 POST が 409 `SUPPORTER_001` なら、その後に入口 GET と状態 GET を（少なくとも 1 回ずつ）取り直す。
 *   - 入口 200 → view 'entry'、followStatus は取り直した値（PENDING なら承認待ちと取消を出せる）。
 *   - 入口 404 で本人が PENDING → view 'pendingCancel'（受け入れ OFF の後など。入口の資格を失っていても取り消せる）。
 *   - 取り直した状態が APPROVED → apply() は true（呼び出し側が詳細を取り直す。apply の戻り値の既存の契約）。
 *   - 文言 `common.supporterEntry.alreadyApplied` は残す（なぜ表示が変わったかを伝える）。
 * - 取り直しの失敗は既存の「状態を更新」（refresh）の流儀に合わせる: view は 'entry' のまま（'error' に落とさない）、
 *   文言は 429 なら `rateLimited`、それ以外は `loadFailed`。送信中は解除する。
 * - 閉鎖中（開放→閉鎖が申請の応答待ちの間に起きた）・slug の切替後は取り直さない（以後 API を呼ばない）。
 */

const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  captureQuiet: vi.fn(),
  auth: { isAuthenticated: true },
  gateOpen: null as unknown as Ref<boolean>,
}))
mocks.gateOpen = ref(true)
vi.mock('~/composables/useApi', () => ({ useApi: () => mocks.api }))
vi.mock('~/composables/useRouteAvailability', async () => {
  const { computed } = await import('vue')
  return { useExtendedScopeOpen: () => computed(() => mocks.gateOpen.value) }
})
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => mocks.auth }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: mocks.captureQuiet }) }))
vi.stubGlobal('useApi', () => mocks.api)
vi.stubGlobal('useAuthStore', () => mocks.auth)
vi.stubGlobal('useExtendedScopeOpen', () => computed(() => mocks.gateOpen.value))
vi.stubGlobal('useErrorReport', () => ({ captureQuiet: mocks.captureQuiet }))
vi.stubGlobal('ref', ref)
vi.stubGlobal('shallowRef', shallowRef)
vi.stubGlobal('computed', computed)
vi.stubGlobal('watch', watch)
vi.stubGlobal('toValue', toValue)
vi.stubGlobal('onBeforeUnmount', onBeforeUnmount)

type Scope = 'TEAM' | 'ORGANIZATION'
type Status = 'NONE' | 'PENDING' | 'APPROVED'
type Entry = ReturnType<typeof useSupporterEntry>
const SLUG = 'secret'
const base = (scope: Scope) => `/api/v1/${scope === 'TEAM' ? 'teams' : 'organizations'}/${SLUG}`

function apiError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status, status, response: { status }, data: code ? { error: { code } } : undefined,
  })
}

/** 応答の表（メソッド+URL → 呼ばれた順に使う応答の列。最後の応答を使い回す）。表に無い要求は 500。 */
type Handler = () => Promise<unknown>
let routes: Map<string, Handler[]>
function on(method: string, url: string, ...handlers: Handler[]) {
  routes.set(`${method} ${url}`, handlers)
}
const ok = (data: unknown): Handler => async () => ({ data })
const fail = (status: number, code?: string): Handler => async () => { throw apiError(status, code) }
const entryOk = (scope: Scope, followStatus: Status): Handler => ok({ scopeType: scope, name: 'Hidden', followStatus })
const conflict = fail(409, 'SUPPORTER_001')

interface Call { method: string, url: string }
function calls(): Call[] {
  return mocks.api.mock.calls.map(c => ({
    method: String((c[1] as { method?: string } | undefined)?.method ?? 'GET').toUpperCase(),
    url: String(c[0]).split('?')[0]!,
  }))
}
/** 申請 POST より後の要求。 */
function callsAfterApply(scope: Scope): Call[] {
  const all = calls()
  const i = all.findIndex(c => c.method === 'POST' && c.url === `${base(scope)}/follow`)
  expect(i, '申請 POST が送られている').toBeGreaterThanOrEqual(0)
  return all.slice(i + 1)
}

function setup(scope: Scope, slug: Ref<string> = ref(SLUG)): Entry {
  let out!: Entry
  mount(defineComponent({
    setup() {
      out = useSupporterEntry({ scopeType: scope, slug })
      return () => h('div')
    },
  }))
  return out
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.gateOpen.value = true
  mocks.auth.isAuthenticated = true
  routes = new Map()
  const used = new Map<string, number>()
  mocks.api.mockImplementation(async (url: unknown, opts?: { method?: string }) => {
    const key = `${String(opts?.method ?? 'GET').toUpperCase()} ${String(url).split('?')[0]}`
    const list = routes.get(key)
    if (!list || list.length === 0) throw apiError(500)
    const n = used.get(key) ?? 0
    used.set(key, n + 1)
    return list[Math.min(n, list.length - 1)]!()
  })
})

describe.each(['TEAM', 'ORGANIZATION'] as const)('useSupporterEntry 申請の 409 SUPPORTER_001 の後の取り直し（%s）', (scope) => {
  it('入口と状態を取り直し、承認待ち（entry・PENDING）に移る。文言 alreadyApplied は残す', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'PENDING'))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('POST', `${base(scope)}/follow`, conflict)
    const e = setup(scope)
    await flushPromises()
    expect(e.view.value).toBe('entry')
    expect(e.followStatus.value).toBe('NONE')

    await expect(e.apply()).resolves.toBe(false)
    await flushPromises()

    const after = callsAfterApply(scope)
    expect(after.filter(c => c.method === 'GET' && c.url === `${base(scope)}/follow/status`).length,
      '状態 GET を取り直す').toBeGreaterThanOrEqual(1)
    expect(after.filter(c => c.method === 'GET' && c.url === `${base(scope)}/supporter-entry`).length,
      '入口 GET を取り直す').toBeGreaterThanOrEqual(1)
    expect(after.filter(c => c.method !== 'GET'), '申請・取消を重ねて送らない').toEqual([])
    expect(e.view.value).toBe('entry')
    expect(e.followStatus.value).toBe('PENDING')
    expect(e.messageKey.value).toBe('common.supporterEntry.alreadyApplied')
    expect(e.submitting.value).toBe(false)
  })

  it('入口の資格を失っていても（入口 404）本人が PENDING なら取消カード（pendingCancel）に移る', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), fail(404))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('POST', `${base(scope)}/follow`, conflict)
    const e = setup(scope)
    await flushPromises()

    await e.apply()
    await flushPromises()

    expect(e.view.value).toBe('pendingCancel')
    expect(e.followStatus.value).toBe('PENDING')
    expect(e.messageKey.value).toBe('common.supporterEntry.alreadyApplied')
  })

  it('取り直した状態が APPROVED（別タブで承認済み）なら apply() は true（呼び出し側が詳細を取り直す）', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'APPROVED'))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'APPROVED' }))
    on('POST', `${base(scope)}/follow`, conflict)
    const e = setup(scope)
    await flushPromises()

    const approved = await e.apply()
    await flushPromises()

    expect(approved).toBe(true)
    expect(e.followStatus.value).toBe('APPROVED')
  })

  it.each([
    ['5xx', 500, 'common.supporterEntry.loadFailed'],
    ['429', 429, 'common.supporterEntry.rateLimited'],
  ] as const)('取り直しの %s は「状態を更新」の失敗と同じ流儀（entry のまま・理由の文言・送信中を解除）', async (_label, code, key) => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), fail(code))
    on('GET', `${base(scope)}/follow/status`, fail(code))
    on('POST', `${base(scope)}/follow`, conflict)
    const e = setup(scope)
    await flushPromises()

    await e.apply()
    await flushPromises()

    const after = callsAfterApply(scope)
    expect(after.filter(c => c.method === 'GET').length, '取り直しを試みている（失敗の扱いの前提）').toBeGreaterThanOrEqual(1)
    expect(e.view.value).toBe('entry')
    expect(e.followStatus.value).toBe('NONE')
    expect(e.messageKey.value).toBe(key)
    expect(e.submitting.value).toBe(false)
  })

  it('申請の応答待ちの間に閉鎖されたら、409 の後に入口・状態を取り直さない（notFound のまま、以後 API を呼ばない）', async () => {
    let rejectPost!: (e: unknown) => void
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'PENDING'))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('POST', `${base(scope)}/follow`, () => new Promise((_resolve, reject) => { rejectPost = reject }))
    const e = setup(scope)
    await flushPromises()

    const pending = e.apply()
    await flushPromises()
    mocks.gateOpen.value = false
    await nextTick()
    await flushPromises()
    expect(e.view.value).toBe('notFound')

    rejectPost(apiError(409, 'SUPPORTER_001'))
    await pending
    await flushPromises()

    expect(callsAfterApply(scope), '閉鎖後は何も呼ばない').toEqual([])
    expect(e.view.value).toBe('notFound')
  })

  it('対照: 申請の 409 が SUPPORTER_001 以外（403 など）なら取り直さず applyFailed の文言だけ', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, fail(403, 'MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN'))
    const e = setup(scope)
    await flushPromises()

    await e.apply()
    await flushPromises()

    expect(callsAfterApply(scope)).toEqual([])
    expect(e.view.value).toBe('entry')
    expect(e.messageKey.value).toBe('common.supporterEntry.applyFailed')
  })
})
