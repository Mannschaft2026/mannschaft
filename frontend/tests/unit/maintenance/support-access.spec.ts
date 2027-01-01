import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { clearNuxtState } from '#imports'
import SupportAccessBanner from '~/components/admin/SupportAccessBanner.vue'
import MaintenanceGate from '~/components/maintenance/MaintenanceGate.vue'

/**
 * CMP-261224-2207 第3陣: サポート閲覧中（F10.9）の運営者に、停止・閲覧のみが重なった場合。
 * 許可ヘッダー・許可が無効になったときの終了と、停止の検知（取り直し・読み込みの成否・知らせ）が両方働く。
 */
const external = vi.hoisted(() => ({
  fetchStatus: vi.fn(),
  reload: vi.fn(),
  fetch: vi.fn<typeof fetch>(),
  toastAdd: vi.fn<(opts: Record<string, unknown>) => void>(),
}))
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: original.ofetch.create({}, { fetch: external.fetch }) }
})
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'http://synthetic.invalid' }))
mockNuxtImport('useMaintenanceStatusApi', () => () => ({ fetchStatus: external.fetchStatus }))
mockNuxtImport('reloadNuxtApp', () => external.reload)

const GRANT_HEADER = 'X-Support-Access-Grant-Id'
const GRANT_ID = '0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b'
const respond = (mode: string) => external.fetchStatus.mockResolvedValue({ data: { mode, upcoming: [] } })
const json = (status: number, body: object) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
const answer = (status: number, code?: string) =>
  external.fetch.mockImplementation(async () => json(status, code ? { error: { code } } : { data: [] }))
const tr = (key: string) => useNuxtApp().$i18n.t(key)
const q = (testid: string) => document.querySelector<HTMLElement>(`[data-testid="${testid}"]`)
const summaries = () => external.toastAdd.mock.calls.map((c) => c[0].summary)
/** 周辺の部品の取得を除き、試験が送った要求の許可ヘッダー。 */
const sentGrants = () => external.fetch.mock.calls
  .filter(([request]) => String(request).endsWith('/api/v1/things'))
  .map(([, init]) => new Headers(init?.headers).get(GRANT_HEADER))

let api: ReturnType<typeof useApi>
let mounted: { unmount: () => void }[] = []
let page = 0
async function advance(ms: number) {
  await vi.advanceTimersByTimeAsync(ms)
  await flushPromises()
}
async function openPage() {
  const done = useRouter().push(`/maintenance-support-spec-${++page}`)
  if (vi.isFakeTimers()) await vi.advanceTimersByTimeAsync(100)
  await done
}
async function mount() {
  const Host = defineComponent({
    setup: () => {
      api = useApi()
      return () => h(MaintenanceGate, null, { default: () => [h('input'), h(SupportAccessBanner)] })
    },
  })
  mounted.push(await mountSuspended(Host, { attachTo: document.body, route: false }))
  await flushPromises()
}
async function send(url = '/api/v1/things', method: 'GET' | 'POST' = 'GET') {
  const error = await api(url, { method }).then(() => null, (e: unknown) => e as { statusCode?: number, message?: string })
  await flushPromises()
  return error
}
async function recover() {
  answer(200)
  respond('NORMAL')
  await advance(60_000)
  expect(q('maintenance-screen')).toBeNull()
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)
beforeEach(async () => {
  setActivePinia(createPinia())
  for (const mock of Object.values(external)) mock.mockReset()
  respond('NORMAL')
  answer(200)
  await openPage()
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
  const toast = useNuxtApp().$toast as { add: (opts: unknown) => void, remove: (opts: unknown) => void }
  vi.spyOn(toast, 'add').mockImplementation((opts) => external.toastAdd(opts as Record<string, unknown>))
  vi.spyOn(toast, 'remove').mockImplementation(() => undefined)
  vi.spyOn(console, 'error').mockImplementation(() => undefined)
  useAuthStore().user = { id: 5, systemRole: 'SYSTEM_ADMIN' } as ReturnType<typeof useAuthStore>['user']
  useSupportAccessStore().startSession({
    grantId: GRANT_ID, targetUserId: 9, targetDisplayName: '山田 花子',
    expiresAt: new Date(Date.now() + 3_600_000).toISOString(), remainingSeconds: 3600,
  })
})
afterEach(() => {
  mounted.forEach((w) => w.unmount())
  mounted = []
  useSupportAccessStore().expireLocally()
  clearNuxtState()
  vi.useRealTimers()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('サポート閲覧中の停止・閲覧のみ', () => {
  it('許可ヘッダー付きの GET が ADMIN_011 で断られたら、閲覧は続けたまま案内を出し、復旧で読み直す', async () => {
    // 停止を知る前に移った画面。遷移中の取得も含めて、開いてからの GET はすべて断られる
    await mount()
    answer(503, 'ADMIN_011')
    await openPage()
    respond('MAINTENANCE')
    expect((await send())?.statusCode).toBe(503)
    await advance(5_000)
    expect(sentGrants()).toEqual([GRANT_ID])
    expect(q('maintenance-screen')).not.toBeNull()
    expect(useSupportAccessStore().isActive).toBe(true)
    expect(summaries()).toEqual([])
    await recover()
    expect(external.reload).toHaveBeenCalledTimes(1)
  })

  it('ADMIN_010 の書き込みは閲覧のみの知らせを1枚だけ出し、閲覧は続ける', async () => {
    await mount()
    answer(503, 'ADMIN_010')
    await send('/api/v1/things', 'POST')
    await advance(600)
    expect(sentGrants()).toEqual([GRANT_ID])
    expect(summaries()).toEqual([tr('maintenance_mode.toast.read_only')])
    expect(useSupportAccessStore().isActive).toBe(true)
  })

  it('許可が無効と返ったら閲覧を終え、停止とも読み込みの失敗ともみなさない', async () => {
    await mount()
    answer(403, 'SUPPORT_ACCESS_002')
    const before = external.fetchStatus.mock.calls.length
    await send()
    expect(useSupportAccessStore().isActive).toBe(false)
    expect(summaries()).toContain(tr('supportAccess.error.notActive'))
    await advance(10_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(before)
    // 閲覧が終わった後の要求は運営者本人として送り、停止の検知も続く
    external.fetch.mockClear()
    respond('MAINTENANCE')
    answer(503, 'ADMIN_011')
    await send()
    await advance(5_000)
    expect(sentGrants()).toEqual([null])
    expect(q('maintenance-screen')).not.toBeNull()
  })

  it('応答を待つ間に本人が替わった 503 は、前の本人のものとして扱い、停止の検知も知らせもしない', async () => {
    await mount()
    const before = external.fetchStatus.mock.calls.length
    external.fetch.mockImplementation(async () => {
      await useAuthStore().logout()
      return json(503, { error: { code: 'ADMIN_010' } })
    })
    expect((await send('/api/v1/things', 'POST'))?.message).toMatch(/AUTH_SESSION_CHANGED/)
    await advance(10_000)
    expect(external.fetchStatus).toHaveBeenCalledTimes(before)
    expect(summaries()).not.toContain(tr('maintenance_mode.toast.read_only'))
  })

  it('案内を出している間も帯は操作でき、案内は帯の下から始まる', async () => {
    await mount()
    const dialog = document.createElement('div')
    document.body.appendChild(dialog)
    respond('MAINTENANCE')
    await advance(60_000)
    expect(q('maintenance-screen')).not.toBeNull()
    expect(dialog.hasAttribute('inert')).toBe(true)
    expect(q('support-access-banner-end')).not.toBeNull()
    expect(q('support-access-banner-end')!.closest('[inert]')).toBeNull()
    expect(q('maintenance-screen')!.className).toContain('top-[var(--app-top-inset)]')
  })
})
