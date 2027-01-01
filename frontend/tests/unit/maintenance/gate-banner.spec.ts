import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { clearNuxtState } from '#imports'
import MaintenanceBanner from '~/components/maintenance/MaintenanceBanner.vue'
import MaintenanceGate from '~/components/maintenance/MaintenanceGate.vue'

/**
 * CMP-261224-2207 第3陣 AC-28（予告バナー）・AC-29（完全メンテナンスの案内と自動復帰）。
 *
 * 前提とする形:
 * - 状態は useMaintenanceStatusApi().fetchStatus() から取る。60 秒ごとに見直し、ポーリングは部品が何個あっても1本。
 *   使う部品がすべて外れたら止める。取得した状態は useState（または pinia）で共有し、テスト間は clearNuxtState() で消える。
 * - data-testid: maintenance-screen / maintenance-screen-ends-at / maintenance-notice（予告1件ごと）/ maintenance-read-only-banner
 */
const external = vi.hoisted(() => ({
  fetchStatus: vi.fn(),
  route: { current: null as null | { path: string; fullPath: string; query: Record<string, string>; meta: object } },
}))
mockNuxtImport('useMaintenanceStatusApi', () => () => ({ fetchStatus: external.fetchStatus }))
mockNuxtImport('useRoute', (original) => ((...args: unknown[]) =>
  external.route.current ?? (original as (...a: unknown[]) => unknown)(...args)) as typeof original)

const NOW = new Date('2026-12-25T12:00:00Z')
const POLL = 60_000

type Notice = { title: string; message?: string; startsAt: string; endsAt: string; mode: string }
const notice = (over: Partial<Notice> = {}): Notice => ({
  title: '定期メンテナンス', message: '本文あり', mode: 'MAINTENANCE',
  startsAt: '2026-12-25T15:00:00Z', endsAt: '2026-12-25T16:00:00Z', ...over,
})
const status = (mode: string, upcoming: Notice[] = [], endsAt?: string) =>
  ({ data: { mode, upcoming, ...(endsAt ? { endsAt } : {}) } })
const respond = (value: ReturnType<typeof status>) => external.fetchStatus.mockResolvedValue(value)

const Page = defineComponent({ setup: () => () => h('div', { 'data-testid': 'page-body' }, '元の画面') })
const Both = defineComponent({
  setup: () => () => h('div', [h(MaintenanceBanner), h(MaintenanceGate, null, { default: () => h(Page) })]),
})

let mounted: { unmount: () => void; find: (s: string) => { exists: () => boolean } }[] = []

async function mount(component = Both) {
  const wrapper = await mountSuspended(component, { attachTo: document.body })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}
async function advance(ms: number) {
  await vi.advanceTimersByTimeAsync(ms)
  await flushPromises()
}
const q = (testid: string) => document.querySelector<HTMLElement>(`[data-testid="${testid}"]`)
const all = (testid: string) => [...document.querySelectorAll<HTMLElement>(`[data-testid="${testid}"]`)]
/** 元の画面が利用者に見えているか（v-if で外しても v-show で隠しても「見えない」）。 */
function pageVisible() {
  let el = q('page-body')
  if (!el) return false
  for (; el; el = el.parentElement) if (el.style.display === 'none') return false
  return true
}
function expectStopped() {
  expect(q('maintenance-screen')).not.toBeNull()
  expect(pageVisible()).toBe(false)
}
function expectUsable() {
  expect(q('maintenance-screen')).toBeNull()
  expect(pageVisible()).toBe(true)
}
function setRoute(path: string) {
  Object.assign(external.route.current!, { path, fullPath: path })
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
  vi.setSystemTime(NOW)
  external.fetchStatus.mockReset()
  respond(status('NORMAL'))
  external.route.current = reactive({ path: '/dashboard', fullPath: '/dashboard', query: {}, meta: {} })
  useAuthStore().user = { timezone: 'Asia/Tokyo' } as ReturnType<typeof useAuthStore>['user']
})
afterEach(() => {
  mounted.forEach((w) => w.unmount())
  mounted = []
  clearNuxtState()
  external.route.current = null
  useAuthStore().user = null
  vi.useRealTimers()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('AC-29 完全メンテナンスの案内', () => {
  it('MAINTENANCE では元の画面を覆い、ログアウトも遷移もしない', async () => {
    const logout = vi.spyOn(useAuthStore(), 'logout')
    respond(status('MAINTENANCE'))
    await mount()
    expectStopped()
    expect(logout).not.toHaveBeenCalled()
    expect(external.route.current!.path).toBe('/dashboard')
  })

  it('開いたままの画面は次の見直し（60秒）で案内に変わり、復旧後60秒以内に元の画面へ戻る', async () => {
    await mount()
    expectUsable()
    respond(status('MAINTENANCE'))
    await advance(POLL)
    expectStopped()
    respond(status('NORMAL'))
    await advance(POLL)
    expectUsable()
    expect(external.route.current!.path).toBe('/dashboard')
  })

  it.each([
    ['429', () => Promise.reject(Object.assign(new Error('429'), { statusCode: 429 }))],
    ['500', () => Promise.reject(Object.assign(new Error('500'), { statusCode: 500 }))],
    ['通信断', () => Promise.reject(new TypeError('network'))],
    ['data が無い応答', () => Promise.resolve({})],
    ['data が null', () => Promise.resolve({ data: null })],
    ['未知のモード', () => Promise.resolve(status('PARTIAL'))],
    ['HTML が返った', () => Promise.resolve('<html></html>')],
  ] as const)('停止中に %s になっても案内を消さず、直ったら戻る', async (_label, fail) => {
    respond(status('MAINTENANCE'))
    await mount()
    expectStopped()
    external.fetchStatus.mockImplementation(fail)
    await advance(POLL)
    await advance(POLL)
    expectStopped()
    external.fetchStatus.mockReset()
    respond(status('NORMAL'))
    await advance(POLL)
    expectUsable()
  })

  it('通常時の取得失敗では案内を出さず、次の見直しで取れた停止は反映する', async () => {
    external.fetchStatus.mockRejectedValueOnce(new TypeError('network'))
    await mount()
    expectUsable()
    respond(status('MAINTENANCE'))
    await advance(POLL)
    expectStopped()
  })

  it.each([
    '/login', '/admin', '/admin/maintenance', '/system-admin', '/system-admin/users',
  ])('%s は覆わない', async (path) => {
    respond(status('MAINTENANCE'))
    await mount()
    expectStopped()
    setRoute(path)
    await flushPromises()
    expectUsable()
  })

  it.each(['/loginx', '/administrator', '/system-adminx', '/teams/a/admin', '/help/login', '/'])(
    '%s は覆う（除外は区切りの単位で判定する）', async (path) => {
      setRoute(path)
      respond(status('MAINTENANCE'))
      await mount()
      expectStopped()
    })

  it('/login から他の画面へ移ると覆う', async () => {
    setRoute('/login')
    respond(status('MAINTENANCE'))
    await mount()
    expectUsable()
    setRoute('/dashboard')
    await flushPromises()
    expectStopped()
  })

  it('終了予定は利用者のタイムゾーンで出す', async () => {
    useAuthStore().user = { timezone: 'America/New_York' } as ReturnType<typeof useAuthStore>['user']
    respond(status('MAINTENANCE', [], '2026-12-25T16:30:00Z'))
    await mount()
    expectStopped()
    expect(q('maintenance-screen-ends-at')!.textContent).toContain('11:30')
  })

  it('終了予定が無ければ日時の行を出さない', async () => {
    respond(status('MAINTENANCE'))
    await mount()
    expectStopped()
    expect(q('maintenance-screen-ends-at')).toBeNull()
    expect(q('maintenance-screen')!.textContent).not.toMatch(/null|undefined|Invalid|NaN/)
  })

  it('終了予定を過ぎても、サーバーが停止と言う間は覆ったままにする', async () => {
    respond(status('MAINTENANCE', [], '2026-12-25T12:00:30Z'))
    await mount()
    await advance(POLL * 2)
    expectStopped()
  })
})

describe('AC-28 予告と閲覧のみのバナー', () => {
  it('予告の題名・本文・開始と終了を、利用者のタイムゾーンで出す', async () => {
    useAuthStore().user = { timezone: 'America/New_York' } as ReturnType<typeof useAuthStore>['user']
    respond(status('NORMAL', [notice()]))
    await mount()
    const [item] = all('maintenance-notice')
    expect(item).toBeDefined()
    expect(item!.textContent).toContain('定期メンテナンス')
    expect(item!.textContent).toContain('本文あり')
    expect(item!.textContent).toContain('10:00')
    expect(item!.textContent).toContain('11:00')
    expectUsable()
  })

  it.each([['省略', undefined], ['null', null]])('message が%sでも題名と日時を出す', async (_label, message) => {
    respond(status('NORMAL', [notice({ message: message as unknown as string })]))
    await mount()
    const [item] = all('maintenance-notice')
    expect(item).toBeDefined()
    expect(item!.textContent).toContain('定期メンテナンス')
    expect(item!.textContent).toContain('2026/12/26 00:00')
    expect(item!.textContent).not.toMatch(/null|undefined/)
  })

  it.each([
    ['ちょうど24時間後', '2026-12-26T12:00:00Z'],
    ['端末の時計が遅れて24時間より先に見える', '2026-12-26T12:00:30Z'],
  ])('開始が%sでも、サーバーが返した予告は出す（FE で24時間を判定し直さない）', async (_label, startsAt) => {
    respond(status('NORMAL', [notice({ startsAt, endsAt: '2026-12-26T13:00:00Z' })]))
    await mount()
    expect(all('maintenance-notice')).toHaveLength(1)
  })

  it('予告は返った順にすべて出し、0件になったら消す', async () => {
    respond(status('NORMAL', [notice({ title: '一つ目' }), notice({ title: '二つ目', startsAt: '2026-12-25T17:00:00Z', endsAt: '2026-12-25T18:00:00Z' })]))
    await mount()
    expect(all('maintenance-notice').map((e) => /一つ目|二つ目/.exec(e.textContent!)![0])).toEqual(['一つ目', '二つ目'])
    respond(status('NORMAL'))
    await advance(POLL)
    expect(all('maintenance-notice')).toHaveLength(0)
  })

  it('取得に失敗しても出ている予告は消さない', async () => {
    respond(status('NORMAL', [notice()]))
    await mount()
    expect(all('maintenance-notice')).toHaveLength(1)
    external.fetchStatus.mockRejectedValue(Object.assign(new Error('429'), { statusCode: 429 }))
    await advance(POLL)
    expect(all('maintenance-notice')).toHaveLength(1)
  })

  it('READ_ONLY では閲覧のみのバナーを出して画面は使え、復旧で消える', async () => {
    respond(status('READ_ONLY'))
    await mount()
    expect(q('maintenance-read-only-banner')).not.toBeNull()
    expect(q('maintenance-read-only-banner')!.textContent).toContain('閲覧')
    expectUsable()
    respond(status('NORMAL'))
    await advance(POLL)
    expect(q('maintenance-read-only-banner')).toBeNull()
  })
})

describe('ポーリングの多重起動と後始末', () => {
  it('部品が何個あっても取得は60秒に1回で、すべて外れたら止まり、付け直しても1本のまま', async () => {
    const first = await mount()
    const second = await mount()
    expect(external.fetchStatus).toHaveBeenCalledTimes(1)
    await advance(POLL - 1)
    expect(external.fetchStatus).toHaveBeenCalledTimes(1)
    await advance(1)
    expect(external.fetchStatus).toHaveBeenCalledTimes(2)

    // 片方が外れても、残った側の見直しは続く
    first.unmount()
    mounted = mounted.filter((w) => w !== first)
    await advance(POLL)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)

    second.unmount()
    mounted = []
    await advance(POLL * 3)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)

    await mount()
    const calls = external.fetchStatus.mock.calls.length
    await advance(POLL)
    expect(external.fetchStatus).toHaveBeenCalledTimes(calls + 1)
  })

  it('取得の途中で画面を離れたら、応答が届いても見直しを始めない', async () => {
    let finish!: (v: unknown) => void
    external.fetchStatus.mockReturnValue(new Promise((r) => { finish = r }))
    const wrapper = await mount()
    expect(external.fetchStatus).toHaveBeenCalledTimes(1)
    wrapper.unmount()
    mounted = []
    finish(status('MAINTENANCE'))
    await advance(POLL * 3)
    expect(external.fetchStatus).toHaveBeenCalledTimes(1)
  })
})
