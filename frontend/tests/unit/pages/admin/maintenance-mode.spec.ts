import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import MaintenancePage from '~/pages/admin/maintenance.vue'
import { MAINTENANCE_STATUS_STATE_KEY } from '~/composables/useMaintenanceStatus'
import type { MaintenanceStatus } from '~/utils/maintenance'

/**
 * CMP-261224-2207 第3陣: 管理画面の現在のモード・即時切替・「開始」の確認（AC-30・AC-32）と 409 の見分け。
 *
 * 前提とする形:
 * - useSystemAdminApi() に getMaintenanceMode() / updateMaintenanceMode({ mode, message? }) を足す
 * - data-testid: maintenance-current-mode / maintenance-mode-load-error / maintenance-mode-switch-{NORMAL|READ_ONLY|MAINTENANCE}
 * - 確認は useConfirm().require
 */
type Confirmation = { message: string; defaultFocus?: string; accept: () => void; reject?: () => void }
const { api, success, showError, confirmations } = vi.hoisted(() => ({
  api: {
    getMaintenanceSchedules: vi.fn(),
    createMaintenanceSchedule: vi.fn(),
    updateMaintenanceSchedule: vi.fn(),
    deleteMaintenanceSchedule: vi.fn(),
    activateMaintenanceSchedule: vi.fn(),
    completeMaintenanceSchedule: vi.fn(),
    getMaintenanceMode: vi.fn(),
    updateMaintenanceMode: vi.fn(),
  },
  success: vi.fn(),
  showError: vi.fn(),
  confirmations: [] as unknown[],
}))
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useNotification', () => () => ({ success, error: showError, info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: (options: unknown) => { confirmations.push(options) } }))

const SCHEDULE = {
  id: 1, title: '定期メンテナンス', message: '本文', mode: 'READ_ONLY', status: 'SCHEDULED',
  startsAt: '2026-12-24T10:00:00+09:00', endsAt: '2026-12-24T12:00:00+09:00',
}
let serverMode = 'NORMAL'

const q = <T extends HTMLElement = HTMLElement>(testid: string) => document.querySelector<T>(`[data-testid="${testid}"]`)
const switchButton = (mode: string) => q<HTMLButtonElement>(`maintenance-mode-switch-${mode}`)
const asked = () => confirmations as Confirmation[]
let unmount: (() => void) | undefined

async function mountPage(items: Record<string, unknown>[] = []) {
  api.getMaintenanceSchedules.mockResolvedValue({ data: items })
  const wrapper = await mountSuspended(MaintenancePage, { attachTo: document.body })
  unmount = () => wrapper.unmount()
  await flushPromises()
  return wrapper
}
async function click(element: HTMLElement | null) {
  expect(element).not.toBeNull()
  element!.click()
  await flushPromises()
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)
beforeEach(() => {
  vi.resetAllMocks()
  confirmations.length = 0
  serverMode = 'NORMAL'
  api.getMaintenanceMode.mockImplementation(async () => ({ data: { mode: serverMode } }))
  api.updateMaintenanceMode.mockImplementation(async ({ mode }: { mode: string }) => {
    serverMode = mode
    return { data: { mode } }
  })
  useAuthStore().user = { timezone: 'Asia/Tokyo' } as ReturnType<typeof useAuthStore>['user']
})
afterEach(() => {
  unmount?.()
  unmount = undefined
  useAuthStore().user = null
  document.body.innerHTML = ''
})

describe('AC-30 現在のモードと即時切替', () => {
  it.each([
    ['NORMAL', '通常'],
    ['READ_ONLY', '読み取り専用'],
    ['MAINTENANCE', '完全メンテナンス'],
  ])('現在のモード %s を表示し、3つの切替を出す', async (mode, label) => {
    serverMode = mode
    await mountPage()
    expect(q('maintenance-current-mode')).not.toBeNull()
    expect(q('maintenance-current-mode')!.textContent).toContain(label)
    for (const target of ['NORMAL', 'READ_ONLY', 'MAINTENANCE']) expect(switchButton(target)).not.toBeNull()
  })

  it('完全メンテナンス中から通常へ戻せて、表示が追いつく', async () => {
    serverMode = 'MAINTENANCE'
    await mountPage()
    await click(switchButton('NORMAL'))
    // 通常へ戻すときの確認の有無は問わない
    asked()[0]?.accept()
    await flushPromises()
    expect(api.updateMaintenanceMode).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ mode: 'NORMAL' }))
    expect(q('maintenance-current-mode')?.textContent).toContain('通常')
    expect(success).toHaveBeenCalledTimes(1)
  })

  it('モードを取得できないときは「通常」と見せず、切り替えさせず、再試行できる', async () => {
    api.getMaintenanceMode.mockRejectedValueOnce(new Error('network'))
    serverMode = 'MAINTENANCE'
    await mountPage()
    const error = q('maintenance-mode-load-error')
    expect(error).not.toBeNull()
    expect(q('maintenance-current-mode')?.textContent ?? '').not.toContain('通常')
    expect(switchButton('NORMAL')?.disabled ?? true).toBe(true)
    await click(error!.querySelector('button'))
    expect(q('maintenance-mode-load-error')).toBeNull()
    expect(q('maintenance-current-mode')?.textContent).toContain('完全メンテナンス')
  })

  it('予定の自動開始などで稼働モードが変わったら、開いたままでもカードと一覧を取り直す', async () => {
    const shared = useState<MaintenanceStatus | null>(MAINTENANCE_STATUS_STATE_KEY)
    shared.value = { mode: 'NORMAL', endsAt: null, upcoming: [] }
    await mountPage()
    expect(q('maintenance-current-mode')?.textContent).toContain('通常')
    api.getMaintenanceSchedules.mockClear()

    serverMode = 'READ_ONLY'
    shared.value = { mode: 'READ_ONLY', endsAt: null, upcoming: [] }
    await flushPromises()
    expect(q('maintenance-current-mode')?.textContent).toContain('読み取り専用')
    expect(api.getMaintenanceSchedules).toHaveBeenCalledTimes(1)
    shared.value = null
  })

  it('切替に失敗したら理由を出し、表示は元のモードのまま', async () => {
    serverMode = 'MAINTENANCE'
    api.updateMaintenanceMode.mockRejectedValue(new Error('network'))
    await mountPage()
    await click(switchButton('NORMAL'))
    asked()[0]?.accept()
    await flushPromises()
    expect(showError).toHaveBeenCalledTimes(1)
    expect(success).not.toHaveBeenCalled()
    expect(q('maintenance-current-mode')?.textContent).toContain('完全メンテナンス')
  })

  it.each([
    ['開始', 'SCHEDULED', 'activateMaintenanceSchedule', 'READ_ONLY', '読み取り専用'],
    ['完了', 'ACTIVE', 'completeMaintenanceSchedule', 'NORMAL', '通常'],
  ] as const)('予定の「%s」の後は現在のモードを取り直す', async (label, status, method, next, shown) => {
    api[method].mockImplementation(async () => { serverMode = next })
    const wrapper = await mountPage([{ ...SCHEDULE, status }])
    await wrapper.findAll('button').find((b) => b.text() === label)!.trigger('click')
    await flushPromises()
    asked()[0]?.accept()
    await flushPromises()
    expect(api[method]).toHaveBeenCalledTimes(1)
    expect(q('maintenance-current-mode')).not.toBeNull()
    expect(q('maintenance-current-mode')!.textContent).toContain(shown)
  })
})

describe('AC-32 確認ダイアログ', () => {
  it.each(['READ_ONLY', 'MAINTENANCE'])('%s への切替は確認を出し、取り消すと何も送らない', async (mode) => {
    await mountPage()
    await click(switchButton(mode))
    expect(asked()).toHaveLength(1)
    expect(asked()[0]!.message.trim()).not.toBe('')
    expect(asked()[0]!.defaultFocus).toBe('reject')
    expect(api.updateMaintenanceMode).not.toHaveBeenCalled()
    asked()[0]!.reject?.()
    await flushPromises()
    expect(api.updateMaintenanceMode).not.toHaveBeenCalled()
    expect(q('maintenance-current-mode')?.textContent).toContain('通常')
    // 取り消した後も、もう一度確認から始められる
    await click(switchButton(mode))
    expect(asked()).toHaveLength(2)
    asked()[1]!.accept()
    await flushPromises()
    expect(api.updateMaintenanceMode).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ mode }))
  })

  it('読み取り専用と完全メンテナンスでは、影響の説明が違う', async () => {
    await mountPage()
    await click(switchButton('READ_ONLY'))
    await click(switchButton('MAINTENANCE'))
    expect(asked()).toHaveLength(2)
    expect(asked()[0]!.message).not.toBe(asked()[1]!.message)
  })

  it('確認を二度承諾しても1回しか送らない', async () => {
    api.updateMaintenanceMode.mockReturnValue(new Promise(() => {}))
    await mountPage()
    await click(switchButton('MAINTENANCE'))
    expect(asked()).toHaveLength(1)
    asked()[0]!.accept()
    asked()[0]!.accept()
    await flushPromises()
    expect(api.updateMaintenanceMode).toHaveBeenCalledTimes(1)
  })

  it('「開始」は確認を出し、取り消すと何も送らず、承諾で1回だけ送る', async () => {
    const wrapper = await mountPage([SCHEDULE])
    const start = () => wrapper.findAll('button').find((b) => b.text() === '開始')!
    await start().trigger('click')
    await flushPromises()
    expect(api.activateMaintenanceSchedule).not.toHaveBeenCalled()
    expect(asked()).toHaveLength(1)
    expect(asked()[0]!.message).toContain('定期メンテナンス')
    expect(asked()[0]!.defaultFocus).toBe('reject')
    asked()[0]!.reject?.()
    await flushPromises()
    expect(api.activateMaintenanceSchedule).not.toHaveBeenCalled()
    await start().trigger('click')
    await flushPromises()
    asked()[1]!.accept()
    asked()[1]!.accept()
    await flushPromises()
    expect(api.activateMaintenanceSchedule).toHaveBeenCalledExactlyOnceWith(1)
  })
})

describe('裁定5 通常へ戻すときの確認', () => {
  it('影響を書いた確認を出し、取り消すと何も送らない', async () => {
    serverMode = 'MAINTENANCE'
    await mountPage()
    await click(switchButton('NORMAL'))
    expect(asked()).toHaveLength(1)
    expect(asked()[0]!.message).toContain('完了')
    asked()[0]!.reject?.()
    await flushPromises()
    expect(api.updateMaintenanceMode).not.toHaveBeenCalled()
    expect(q('maintenance-current-mode')?.textContent).toContain('完全メンテナンス')
  })
})

describe('409 の ADMIN_012 / ADMIN_013 を見分ける', () => {
  const conflict = (code: string) => ({ statusCode: 409, data: { error: { code, message: 'BE の理由' } } })
  const expectShown = (key: string) => {
    expect(useNuxtApp().$i18n.te(key)).toBe(true)
    expect(showError).toHaveBeenCalledTimes(1)
    expect(showError.mock.calls[0]![1]).toBe(useNuxtApp().$i18n.t(key))
  }

  it('登録の期間の重なり（ADMIN_012）', async () => {
    api.createMaintenanceSchedule.mockRejectedValue(conflict('ADMIN_012'))
    const wrapper = await mountPage()
    await wrapper.findAll('button').find((b) => b.text() === '新規作成')!.trigger('click')
    await flushPromises()
    for (const [id, value] of [['maintenance-title', 'T'], ['maintenance-starts-at', '2099-01-01T10:00'], ['maintenance-ends-at', '2099-01-01T12:00']]) {
      const input = document.querySelector<HTMLInputElement>(`#${id}`)!
      input.value = value!
      input.dispatchEvent(new Event('input', { bubbles: true }))
    }
    await flushPromises()
    await click([...document.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')].find((b) => b.textContent?.trim() === '作成')!)
    expectShown('admin_platform.maintenance.error_overlap')
  })

  it('別の予定の実施中の「開始」（ADMIN_013）', async () => {
    api.activateMaintenanceSchedule.mockRejectedValue(conflict('ADMIN_013'))
    const wrapper = await mountPage([SCHEDULE])
    await wrapper.findAll('button').find((b) => b.text() === '開始')!.trigger('click')
    await flushPromises()
    asked()[0]?.accept()
    await flushPromises()
    expectShown('admin_platform.maintenance.error_start_conflict')
  })
})

describe('即時切替 API の呼び先', () => {
  it('useSystemAdminOperations が GET / PUT /api/v1/system-admin/maintenance-mode を呼ぶ', async () => {
    const calls: [string, { method?: string; body?: unknown } | undefined][] = []
    vi.resetModules()
    vi.doMock('~/composables/useApi', () => ({
      useApi: () => async (url: string, options?: { method?: string; body?: unknown }) => {
        calls.push([url, options])
        return { data: {} }
      },
    }))
    const { useSystemAdminOperations } = await import('~/composables/system-admin/useSystemAdminOperations')
    const operations = useSystemAdminOperations() as unknown as {
      getMaintenanceMode?: () => Promise<unknown>
      updateMaintenanceMode?: (body: { mode: string }) => Promise<unknown>
    }
    expect(typeof operations.getMaintenanceMode).toBe('function')
    expect(typeof operations.updateMaintenanceMode).toBe('function')
    await operations.getMaintenanceMode!()
    await operations.updateMaintenanceMode!({ mode: 'READ_ONLY' })
    expect(calls.map(([url, o]) => [url, o?.method ?? 'GET', o?.body])).toEqual([
      ['/api/v1/system-admin/maintenance-mode', 'GET', undefined],
      ['/api/v1/system-admin/maintenance-mode', 'PUT', { mode: 'READ_ONLY' }],
    ])
    vi.doUnmock('~/composables/useApi')
  })
})
