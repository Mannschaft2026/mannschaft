import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { clearNuxtState } from '#imports'
import MaintenanceBanner from '~/components/maintenance/MaintenanceBanner.vue'
import { startMaintenancePage } from '~/composables/useMaintenancePageLoad'
import MaintenanceGate from '~/components/maintenance/MaintenanceGate.vue'
import { requestMaintenanceStatusRefresh } from '~/composables/useMaintenanceStatus'

/**
 * CMP-261224-2207 第3陣の裁定 1・2・4 と、案内中に開いた画面の取り直し。
 * 前置きは gate-banner.spec.ts と同じ。
 */
const external = vi.hoisted(() => ({
  fetchStatus: vi.fn(),
  reload: vi.fn(),
  route: { current: null as null | { path: string; fullPath: string; query: Record<string, string>; meta: object } },
}))
mockNuxtImport('useMaintenanceStatusApi', () => () => ({ fetchStatus: external.fetchStatus }))
mockNuxtImport('reloadNuxtApp', () => external.reload)
mockNuxtImport('useRoute', (original) => ((...args: unknown[]) =>
  external.route.current ?? (original as (...a: unknown[]) => unknown)(...args)) as typeof original)

const status = (mode: string, upcoming: object[] = []) => ({ data: { mode, upcoming } })
const respond = (value: ReturnType<typeof status>) => external.fetchStatus.mockResolvedValue(value)
const Page = defineComponent({ setup: () => () => h('input', { 'data-testid': 'page-input' }) })
const Both = defineComponent({
  setup: () => () => h('div', [h(MaintenanceBanner), h(MaintenanceGate, null, { default: () => h(Page) })]),
})
let mounted: { unmount: () => void }[] = []
async function mount() {
  mounted.push(await mountSuspended(Both, { attachTo: document.body }))
  await flushPromises()
}
async function advance(ms: number) {
  await vi.advanceTimersByTimeAsync(ms)
  await flushPromises()
}
const q = (testid: string) => document.querySelector<HTMLElement>(`[data-testid="${testid}"]`)
const login = (systemRole?: string) => {
  useAuthStore().user = { id: 1, timezone: 'Asia/Tokyo', systemRole } as ReturnType<typeof useAuthStore>['user']
}
const link = () => q('maintenance-screen')?.querySelector('a') ?? null

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
  vi.setSystemTime(new Date('2026-12-25T12:00:00Z'))
  external.fetchStatus.mockReset()
  external.reload.mockReset()
  // BE の無いテスト環境では起動時の GET が通信断になる。画面の読み込みの数え直しから始める
  startMaintenancePage()
  respond(status('NORMAL'))
  external.route.current = reactive({ path: '/dashboard', fullPath: '/dashboard', query: {}, meta: {} })
})
afterEach(() => {
  mounted.forEach((w) => w.unmount())
  mounted = []
  clearNuxtState()
  external.route.current = null
  useAuthStore().user = null
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('裁定1 案内画面の導線', () => {
  it('SYSTEM_ADMIN には /admin/maintenance へのリンクを出す', async () => {
    login('SYSTEM_ADMIN')
    respond(status('MAINTENANCE'))
    await mount()
    expect(link()?.getAttribute('href')).toBe('/admin/maintenance')
  })

  it('ほかのロールにはリンクを出さない', async () => {
    login()
    respond(status('MAINTENANCE'))
    await mount()
    expect(q('maintenance-screen')).not.toBeNull()
    expect(link()).toBeNull()
  })

  it('未ログインには /login へのリンクを出す', async () => {
    respond(status('MAINTENANCE'))
    await mount()
    expect(link()?.getAttribute('href')).toBe('/login')
    expect(link()?.textContent).toContain('運営の方はログイン')
  })
})

describe('裁定2 取得失敗が続くとき', () => {
  it('終了時刻を過ぎた予告は隠し、閲覧のみの表示は残す', async () => {
    respond(status('READ_ONLY', [{
      title: '過ぎる予告', mode: 'MAINTENANCE', startsAt: '2026-12-25T12:00:10Z', endsAt: '2026-12-25T12:00:30Z',
    }]))
    await mount()
    expect(q('maintenance-notice')).not.toBeNull()
    external.fetchStatus.mockRejectedValue(new TypeError('network'))
    await advance(31_000)
    expect(q('maintenance-notice')).toBeNull()
    expect(q('maintenance-read-only-banner')).not.toBeNull()
  })
})

describe('裁定4 503 を受けたときの取り直し', () => {
  it('同時に多数でも1本にまとめ、連続しても5秒に1回まで', async () => {
    await mount()
    await advance(6_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(1)
    respond(status('MAINTENANCE'))
    for (let i = 0; i < 20; i++) requestMaintenanceStatusRefresh()
    await flushPromises()
    expect(external.fetchStatus).toHaveBeenCalledTimes(2)
    expect(q('maintenance-screen')).not.toBeNull()
    for (let i = 0; i < 20; i++) requestMaintenanceStatusRefresh()
    await advance(4_999)
    expect(external.fetchStatus).toHaveBeenCalledTimes(2)
    await advance(1)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)
  })

  it('画面が無いときは取得しない', async () => {
    requestMaintenanceStatusRefresh()
    await advance(10_000)
    expect(external.fetchStatus).not.toHaveBeenCalled()
  })
})

describe('案内中の入力と、停止中に開いた画面', () => {
  it('使っている途中の停止では入力内容を残し、読み直さない', async () => {
    await mount()
    q('page-input')!.setAttribute('value', '下書き')
    respond(status('MAINTENANCE'))
    await advance(60_000)
    respond(status('NORMAL'))
    await advance(60_000)
    expect(q('page-input')!.getAttribute('value')).toBe('下書き')
    expect(external.reload).not.toHaveBeenCalled()
  })

  it.each([
    ['通信断', () => Promise.reject(new TypeError('network'))],
    ['壊れた応答', () => Promise.resolve({ data: undefined })],
  ] as const)('最初の取得が%sで失敗した後に停止を知ったら、入力を残し読み直さない', async (_label, fail) => {
    external.fetchStatus.mockImplementationOnce(fail)
    await mount()
    respond(status('MAINTENANCE'))
    await advance(60_000)
    expect(q('maintenance-screen')).not.toBeNull()
    respond(status('NORMAL'))
    await advance(60_000)
    expect(q('maintenance-screen')).toBeNull()
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('覆っていない画面（/admin）は、復旧しても読み直さない', async () => {
    external.route.current!.path = '/admin/maintenance'
    respond(status('MAINTENANCE'))
    await mount()
    respond(status('NORMAL'))
    await advance(60_000)
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('2段階認証の画面は覆わない（運営が入り直せる）', async () => {
    external.route.current!.path = '/2fa-verify'
    respond(status('MAINTENANCE'))
    await mount()
    expect(q('maintenance-screen')).toBeNull()
  })
})
