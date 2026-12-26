import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { clearNuxtState } from '#imports'
import MaintenanceGate from '~/components/maintenance/MaintenanceGate.vue'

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
