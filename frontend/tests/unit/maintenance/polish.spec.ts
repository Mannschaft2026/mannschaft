import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { defineComponent, h, reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { clearNuxtState } from '#imports'
import MaintenanceBanner from '~/components/maintenance/MaintenanceBanner.vue'
import MaintenanceGate from '~/components/maintenance/MaintenanceGate.vue'
import { requestMaintenanceStatusRefresh } from '~/composables/useMaintenanceStatus'

/** CMP-261224-2207 第3陣の検分指摘（覆わない画面のバナー・操作の遮断・取り直し・読み上げ・時刻・SW）。 */
const external = vi.hoisted(() => ({
  fetchStatus: vi.fn(),
  route: { current: null as null | { path: string; fullPath: string; query: object; meta: object } },
}))
mockNuxtImport('useMaintenanceStatusApi', () => () => ({ fetchStatus: external.fetchStatus }))
mockNuxtImport('useRoute', (original) => ((...args: unknown[]) =>
  external.route.current ?? (original as (...a: unknown[]) => unknown)(...args)) as typeof original)

const status = (mode: string, endsAt?: string) => ({ data: { mode, endsAt, upcoming: [] } })
const respond = (value: ReturnType<typeof status>) => external.fetchStatus.mockResolvedValue(value)
const Both = defineComponent({
  setup: () => () => h('div', [
    h(MaintenanceBanner),
    h(MaintenanceGate, null, { default: () => h('button', { 'data-testid': 'page-button' }, '保存') }),
  ]),
})
let mounted: { unmount: () => void }[] = []
let extra: HTMLElement[] = []
async function mount() {
  mounted.push(await mountSuspended(Both, { attachTo: document.body, route: false }))
  await flushPromises()
}
async function advance(ms: number) {
  await vi.advanceTimersByTimeAsync(ms)
  await flushPromises()
}
const q = (testid: string) => document.querySelector<HTMLElement>(`[data-testid="${testid}"]`)
function appendToBody(className: string) {
  const element = document.createElement('div')
  element.className = className
  element.innerHTML = '<button>x</button>'
  document.body.appendChild(element)
  extra.push(element)
  return element
}
function press(target: Element, key: string) {
  target.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true }))
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
  vi.setSystemTime(new Date('2026-12-25T12:00:00Z'))
  external.fetchStatus.mockReset()
  respond(status('NORMAL'))
  external.route.current = reactive({ path: '/dashboard', fullPath: '/dashboard', query: {}, meta: {} })
})
afterEach(() => {
  mounted.forEach((w) => w.unmount())
  mounted = []
  extra.forEach((e) => e.remove())
  extra = []
  clearNuxtState()
  external.route.current = null
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('覆わない画面の停止中バナー', () => {
  it('覆わない画面ではバナーを出し、覆う画面では案内だけを出す', async () => {
    external.route.current!.path = '/admin/maintenance'
    respond(status('MAINTENANCE'))
    await mount()
    const banner = q('maintenance-stopped-banner')!.textContent
    expect(banner).toContain(useNuxtApp().$i18n.t('maintenance_mode.screen.title'))
    expect(banner).toContain('運営の操作を除き、現在サービスを利用できません。')
    expect(banner).not.toContain('自動で元に戻ります')
    external.route.current!.path = '/dashboard'
    await flushPromises()
    expect(q('maintenance-screen')).not.toBeNull()
    expect(q('maintenance-stopped-banner')).toBeNull()
  })
})

describe('案内中の操作の遮断', () => {
  it('body 直下のダイアログを操作できなくし、Esc・Enter を裏へ届けず、復旧で戻す', async () => {
    await mount()
    const dialog = appendToBody('p-dialog-mask')
    const toast = appendToBody('p-toast')
    q('page-button')!.focus()
    const keys: string[] = []
    const listen = (event: KeyboardEvent) => keys.push(event.key)
    document.addEventListener('keydown', listen)
    try {
      respond(status('MAINTENANCE'))
      await advance(60_000)
      expect(dialog.hasAttribute('inert')).toBe(true)
      expect(toast.hasAttribute('inert')).toBe(false)
      expect(q('maintenance-screen')!.contains(document.activeElement)).toBe(true)
      const later = appendToBody('p-dialog-mask')
      await flushPromises()
      expect(later.hasAttribute('inert')).toBe(true)
      press(document.body, 'Escape')
      press(dialog, 'Enter')
      press(document.activeElement!, 'Escape')
      expect(keys).toEqual([])

      respond(status('NORMAL'))
      await advance(60_000)
      expect(dialog.hasAttribute('inert')).toBe(false)
      expect(later.hasAttribute('inert')).toBe(false)
      expect(document.activeElement).toBe(q('page-button'))
      press(document.body, 'Escape')
      expect(keys).toEqual(['Escape'])
    } finally {
      document.removeEventListener('keydown', listen)
    }
  })
})

describe('503 の直後の取り直し', () => {
  it('NORMAL が返ったら約5秒後にもう一度だけ取り直す', async () => {
    await mount()
    await advance(6_000)
    requestMaintenanceStatusRefresh()
    await flushPromises()
    expect(external.fetchStatus).toHaveBeenCalledTimes(2)
    respond(status('MAINTENANCE'))
    await advance(5_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)
    expect(q('maintenance-screen')).not.toBeNull()
  })

  it('NORMAL が続いても繰り返さない', async () => {
    await mount()
    await advance(6_000)
    requestMaintenanceStatusRefresh()
    await advance(30_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)
  })

  it('取得中に受けた依頼は捨てずに約5秒後に取り直す', async () => {
    let finish: (value: unknown) => void = () => {}
    external.fetchStatus.mockImplementationOnce(() => new Promise((resolve) => { finish = resolve }))
    await mount()
    requestMaintenanceStatusRefresh()
    respond(status('MAINTENANCE'))
    finish(status('READ_ONLY'))
    await advance(5_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(2)
    expect(q('maintenance-screen')).not.toBeNull()
  })

  it('切替後は、期待したモードでなければ取り直す', async () => {
    respond(status('MAINTENANCE'))
    await mount()
    await advance(6_000)
    requestMaintenanceStatusRefresh('NORMAL')
    await flushPromises()
    respond(status('NORMAL'))
    await advance(5_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)
    expect(q('maintenance-screen')).toBeNull()
  })
})

describe('503 のコードに合う状態になるまでの取り直し（裁定21）', () => {
  it('後ろへまとめた取り直しでも、期待と違えばもう一度だけ取り直す', async () => {
    respond(status('READ_ONLY'))
    await mount()
    requestMaintenanceStatusRefresh('MAINTENANCE')
    await advance(5_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(2)
    respond(status('MAINTENANCE'))
    await advance(5_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)
    expect(q('maintenance-screen')).not.toBeNull()
  })

  it('期待と違い続けても、まとめた取り直しは2回で止める', async () => {
    respond(status('READ_ONLY'))
    await mount()
    requestMaintenanceStatusRefresh('MAINTENANCE')
    await advance(30_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)
  })

  it('取り直しを待つ間に届いた別のコードは、期待するモードを置き換える', async () => {
    respond(status('READ_ONLY'))
    await mount()
    requestMaintenanceStatusRefresh('READ_ONLY')
    requestMaintenanceStatusRefresh('MAINTENANCE')
    await advance(30_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(3)
  })
})

describe('案内の目印と終了予定', () => {
  it('main を持ち、読み上げは見出しと説明だけにする', async () => {
    respond(status('MAINTENANCE', '2026-12-25T12:00:30Z'))
    await mount()
    const screen = q('maintenance-screen')!
    expect(screen.querySelector('main')).not.toBeNull()
    const alert = screen.querySelector('[role="alert"]')!
    expect(screen.getAttribute('role')).toBeNull()
    expect(alert.querySelector('h1')).not.toBeNull()
    expect(alert.querySelector('[data-testid="maintenance-screen-ends-at"]')).toBeNull()
    expect(q('maintenance-screen-ends-at')).not.toBeNull()
    await advance(31_000)
    expect(q('maintenance-screen-ends-at')).toBeNull()
  })

  it('閲覧のみのバナーも、過ぎた終了予定は出さない', async () => {
    const label = useNuxtApp().$i18n.t('maintenance_mode.screen.ends_at', { time: '' }).trim()
    respond(status('READ_ONLY', '2026-12-25T12:00:30Z'))
    await mount()
    expect(q('maintenance-read-only-banner')!.textContent).toContain(label)
    await advance(31_000)
    expect(q('maintenance-read-only-banner')!.textContent).not.toContain(label)
  })
})

describe('Service Worker', () => {
  it('メンテナンス状態はキャッシュしない規則を、公開 API の規則より前に置く', () => {
    const config = readFileSync(resolve(__dirname, '../../../nuxt.config.ts'), 'utf-8')
    const own = config.indexOf('urlPattern: /\\/api\\/v1\\/public\\/maintenance-status')
    expect(own).toBeGreaterThan(-1)
    expect(own).toBeLessThan(config.indexOf('urlPattern: /\\/api\\/v1\\/public\\//'))
    expect(config.slice(own, own + 200)).toContain("handler: 'NetworkOnly'")
  })
})
