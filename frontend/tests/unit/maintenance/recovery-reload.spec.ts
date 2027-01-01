import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { clearNuxtState, useState } from '#imports'
import MaintenanceGate from '~/components/maintenance/MaintenanceGate.vue'
import pageLoadPlugin from '~/plugins/maintenance-page-load'

/**
 * CMP-261224-2207 第3陣: 復旧したときに読み直すのは、いまの画面の読み込みが停止で失敗したときだけ
 * （エラーページ、または画面を開いてから GET が一度も成功しないうちに ADMIN_011 で断られた）。
 */
const external = vi.hoisted(() => ({
  fetchStatus: vi.fn(),
  reload: vi.fn(),
  fetch: vi.fn<typeof fetch>(),
}))
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: original.ofetch.create({}, { fetch: external.fetch }) }
})
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'http://synthetic.invalid' }))
mockNuxtImport('useMaintenanceStatusApi', () => () => ({ fetchStatus: external.fetchStatus }))
mockNuxtImport('reloadNuxtApp', () => external.reload)

const respond = (mode: string) => external.fetchStatus.mockResolvedValue({ data: { mode, upcoming: [] } })
const json = (status: number, body: object) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
const apiOk = () => external.fetch.mockImplementation(async () => json(200, { data: [] }))
const apiStopped = () => external.fetch.mockImplementation(async () => json(503, { error: { code: 'ADMIN_011' } }))

let api: ReturnType<typeof useApi>
let mounted: { unmount: () => void }[] = []
async function mount(errorPage = false) {
  const Host = defineComponent({
    setup: () => {
      api = useApi()
      return () => h(MaintenanceGate, { errorPage }, { default: () => h('input') })
    },
  })
  mounted.push(await mountSuspended(Host, { attachTo: document.body, route: false }))
  await flushPromises()
}
async function advance(ms: number) {
  await vi.advanceTimersByTimeAsync(ms)
  await flushPromises()
}
async function get() {
  await api('/api/v1/things').catch(() => 'failed')
  await flushPromises()
}
/** 停止を知ってから復旧するまで。 */
async function stopAndRecover() {
  respond('MAINTENANCE')
  await advance(60_000)
  expect(document.querySelector('[data-testid="maintenance-screen"]')).not.toBeNull()
  apiOk()
  respond('NORMAL')
  await advance(60_000)
  expect(document.querySelector('[data-testid="maintenance-screen"]')).toBeNull()
}

let page = 0
async function openPage() {
  const done = useRouter().push(`/maintenance-spec-${++page}`)
  if (vi.isFakeTimers()) await vi.advanceTimersByTimeAsync(100)
  await done
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)
beforeEach(async () => {
  external.fetchStatus.mockReset()
  external.reload.mockReset()
  external.fetch.mockReset()
  respond('NORMAL')
  apiOk()
  await openPage()
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
})
afterEach(() => {
  mounted.forEach((w) => w.unmount())
  mounted = []
  clearNuxtState()
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('復旧時の読み直し', () => {
  it('停止を知る前に画面を移り、その画面の GET が断られたら、復旧で読み直す', async () => {
    await mount()
    await get()
    await openPage()
    apiStopped()
    await get()
    await stopAndRecover()
    expect(external.reload).toHaveBeenCalledTimes(1)
  })

  it('一度読み込めた画面は、定期取得が断られても入力を残す', async () => {
    await mount()
    await get()
    apiStopped()
    await get()
    await stopAndRecover()
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('開いて60秒後の定期取得が断られても、画面の読み込みの失敗とはみなさない', async () => {
    await mount()
    await advance(60_000)
    apiStopped()
    await get()
    await stopAndRecover()
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('開いた直後の GET が断られたら、復旧で読み直す', async () => {
    await mount()
    apiStopped()
    await get()
    await stopAndRecover()
    expect(external.reload).toHaveBeenCalledTimes(1)
  })

  it('GET をしていない画面は読み直さない', async () => {
    await mount()
    await stopAndRecover()
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('エラーページは復旧で読み直す', async () => {
    await mount(true)
    await stopAndRecover()
    expect(external.reload).toHaveBeenCalledTimes(1)
  })
})

/** 停止中も通る GET・通信の失敗（裁定19・20）。 */
describe('画面の読み込みの数え方', () => {
  const offline = () => external.fetch.mockImplementation(async () => { throw new TypeError('Failed to fetch') })
  const gatewayDown = (status: number) => external.fetch.mockImplementation(async () => json(status, {}))
  async function read(url: string) {
    await api(url).catch(() => 'failed')
    await flushPromises()
  }

  it.each(['/api/v1/users/me', '/api/v1/public/maintenance-status'])(
    '停止中も通る %s の成功は、画面を読み込めたことにしない', async (url) => {
      await mount()
      await read(url)
      apiStopped()
      await get()
      await stopAndRecover()
      expect(external.reload).toHaveBeenCalledTimes(1)
    })

  it.each([
    ['通信断', offline],
    ['502', () => gatewayDown(502)],
    ['503', () => gatewayDown(503)],
    ['504', () => gatewayDown(504)],
  ])('開いた直後の GET が%sで失敗した画面は、完全メンテナンスからの復旧で読み直す', async (_label, fail) => {
    await mount()
    fail()
    await get()
    await stopAndRecover()
    expect(external.reload).toHaveBeenCalledTimes(1)
  })

  it('通常時に通信断で失敗した画面は読み直さない', async () => {
    await mount()
    offline()
    await get()
    await advance(120_000)
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('通常時に一度でも読み込めた画面は、停止中に失敗しても読み直さない', async () => {
    await mount()
    await get()
    offline()
    await get()
    gatewayDown(502)
    await get()
    await stopAndRecover()
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('呼び出し側が中断した GET は、失敗に数えない', async () => {
    await mount()
    const controller = new AbortController()
    external.fetch.mockImplementation(async () => {
      controller.abort()
      throw new DOMException('aborted', 'AbortError')
    })
    await api('/api/v1/things', { signal: controller.signal }).catch(() => 'aborted')
    await stopAndRecover()
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('通信断のあと再取得で成功した画面は、後の停止から復旧しても読み直さない', async () => {
    await mount()
    offline()
    await get()
    apiOk()
    await get()
    await stopAndRecover()
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('通信断のまま10分後に停止しても、停止と重ならない失敗なので読み直さない', async () => {
    await mount()
    offline()
    await get()
    await advance(600_000)
    await stopAndRecover()
    expect(external.reload).not.toHaveBeenCalled()
  })

  it('停止中と分かってからの通信断は、復旧で読み直す', async () => {
    await mount()
    respond('MAINTENANCE')
    await advance(60_000)
    await openPage()
    offline()
    await get()
    respond('NORMAL')
    await advance(60_000)
    expect(external.reload).toHaveBeenCalledTimes(1)
  })

  it('ADMIN_011 で断られた印は、後で成功しても消さない', async () => {
    await mount()
    apiStopped()
    await get()
    apiOk()
    await get()
    await stopAndRecover()
    expect(external.reload).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['停止で断られた印', 'stop', 0, 1],
    ['停止で断られた印（10分後に停止）', 'stop', 600_000, 1],
    ['通信の失敗の印', 'transient', 0, 1],
    ['通信の失敗の印（10分後に停止）', 'transient', 600_000, 0],
    ['印なし', null, 0, 0],
  ] as const)('SSR の%sを、クライアントの画面に引き継ぐ', async (_label, mark, wait, reloads) => {
    useState<string | null>('maintenance-ssr-failed').value = mark
    await useNuxtApp().runWithContext(() => (pageLoadPlugin as unknown as (app: unknown) => void)(useNuxtApp()))
    await mount()
    await advance(wait)
    await stopAndRecover()
    expect(external.reload).toHaveBeenCalledTimes(reloads)
  })
})
