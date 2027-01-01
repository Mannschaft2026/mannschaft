import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { clearNuxtState } from '#imports'
import App from '~/app.vue'
import DefaultLayout from '~/layouts/default.vue'
import ErrorPage from '~/error.vue'

/**
 * CMP-261224-2207 第3陣: アプリ全体への組み込み。
 * - AC-29: app.vue が案内画面と予告を出す。API が 503 で SSR・ページ取得が落ちたエラーページ（app.vue を置き換える）でも出す。
 * - 自動の送信しか無いため、/user/queue/errors は購読しない。
 */
const external = vi.hoisted(() => ({
  fetchStatus: vi.fn(),
  subscribeRaw: vi.fn(),
  unsubscribe: vi.fn(),
  toastAdd: vi.fn(),
}))
// 周辺の部品の API 呼び出しが接続先なしで失敗すると無関係なトーストが混ざるため、空の成功を返す
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  const ok = async () => new Response(JSON.stringify({ data: [], incidents: [] }), {
    status: 200, headers: { 'Content-Type': 'application/json' },
  })
  return { ...original, ofetch: original.ofetch.create({}, { fetch: ok }) }
})
mockNuxtImport('useMaintenanceStatusApi', () => () => ({ fetchStatus: external.fetchStatus }))
vi.mock('~/composables/chat/useChatWebSocket', () => ({
  useChatWebSocket: () => ({ subscribeRaw: external.subscribeRaw, publishRaw: vi.fn() }),
}))
mockNuxtImport('useInboxStore', () => () => ({ fetchSummary: vi.fn().mockResolvedValue(undefined) }))
mockNuxtImport('useUserNotificationSocket', () => () => ({ start: vi.fn(), stop: vi.fn() }))
mockNuxtImport('useNotification', () => () => {
  const push = (severity: string) => (summary: string, detail?: string) => external.toastAdd({ severity, summary, detail })
  return { success: push('success'), info: push('info'), warn: push('warn'), error: push('error') }
})

const Page = defineComponent({ setup: () => () => h('div', { 'data-testid': 'page-body' }, '元の画面') })
const stubs = {
  NuxtLayout: DefaultLayout,
  NuxtPage: Page,
  ClientOnly: { template: '<slot />' },
  AppShell: { template: '<main><slot /></main>' },
  ActiveIncidentBanner: true,
  NavigationLoading: true,
  Toast: true,
  ConfirmDialog: true,
  DynamicDialog: true,
  PaywallModal: true,
  ErrorReportDialog: true,
  IosInstallGuideModal: true,
  QuickMemoCaptureModal: true,
  FeedbackSubmitModal: true,
  SupportAccessBanner: true,
  OfflineStatusBanner: true,
}

let cleanup: (() => void)[] = []
async function mountApp() {
  const wrapper = await mountSuspended(App, { attachTo: document.body, global: { stubs } })
  cleanup.push(() => wrapper.unmount())
  await flushPromises()
  return wrapper
}
const q = (testid: string) => document.querySelector<HTMLElement>(`[data-testid="${testid}"]`)
const errorQueue = () => external.subscribeRaw.mock.calls.filter((c) => c[0] === '/user/queue/errors')
const login = () => {
  useAuthStore().user = { id: 1, timezone: 'Asia/Tokyo' } as ReturnType<typeof useAuthStore>['user']
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)
beforeEach(() => {
  external.fetchStatus.mockReset().mockResolvedValue({ data: { mode: 'NORMAL', upcoming: [] } })
  external.subscribeRaw.mockReset().mockReturnValue(external.unsubscribe)
  external.unsubscribe.mockReset()
  external.toastAdd.mockReset()
  const toast = useNuxtApp().$toast as { add: (opts: unknown) => void }
  vi.spyOn(toast, 'add').mockImplementation((opts) => external.toastAdd(opts))
})
afterEach(() => {
  cleanup.forEach((f) => f())
  cleanup = []
  useAuthStore().user = null
  clearNuxtState()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('AC-29 アプリ全体への組み込み', () => {
  it('app.vue は完全メンテナンスの案内を出す', async () => {
    external.fetchStatus.mockResolvedValue({ data: { mode: 'MAINTENANCE', upcoming: [] } })
    await mountApp()
    expect(q('maintenance-screen')).not.toBeNull()
  })

  it('app.vue は予告を出す', async () => {
    external.fetchStatus.mockResolvedValue({ data: { mode: 'NORMAL', upcoming: [{
      title: '予告の題名', mode: 'READ_ONLY', startsAt: '2099-01-01T00:00:00Z', endsAt: '2099-01-01T01:00:00Z',
    }] } })
    await mountApp()
    expect(q('maintenance-notice')).not.toBeNull()
    expect(q('maintenance-notice')!.textContent).toContain('予告の題名')
  })

  it('完全メンテナンス中に API が 503 で落ちたエラーページも案内画面にする', async () => {
    external.fetchStatus.mockResolvedValue({ data: { mode: 'MAINTENANCE', upcoming: [] } })
    const wrapper = await mountSuspended(ErrorPage, { props: { error: { statusCode: 503 } }, attachTo: document.body })
    cleanup.push(() => wrapper.unmount())
    await flushPromises()
    expect(q('maintenance-screen')).not.toBeNull()
  })

  it('案内で覆わない管理画面のエラーページでは、停止中であることを文言で示す', async () => {
    external.fetchStatus.mockResolvedValue({ data: { mode: 'MAINTENANCE', upcoming: [] } })
    const wrapper = await mountSuspended(ErrorPage, {
      props: { error: { statusCode: 503 } }, route: '/admin/maintenance', attachTo: document.body,
    })
    cleanup.push(() => wrapper.unmount())
    await flushPromises()
    expect(q('maintenance-screen')).toBeNull()
    expect(q('error-page-title')?.textContent).toContain('メンテナンス中です')
    expect(q('error-page-description')?.textContent).toContain('現在サービスを利用できません')
  })
})

describe('WebSocket のエラー通知', () => {
  it('送信エラーの購読で接続を増やさない（停止は REST の 503 と定期取得で分かる）', async () => {
    login()
    await mountApp()
    expect(errorQueue()).toHaveLength(0)
  })
})
