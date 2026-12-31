import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'

/**
 * CMP-261224-2207 AC-29: useApi は 503 の ADMIN_010（閲覧のみ）・ADMIN_011（完全メンテナンス）を見分け、
 * 汎用の 5xx トーストとエラー報告を出さず、ログアウトもさせない。ADMIN_010 では専用の文言を1枚だけ出す。
 * 前置きは useApi.5xx-toast.spec.ts と同じ。
 */
const external = vi.hoisted(() => ({
  fetch: vi.fn<typeof fetch>(),
  submit: vi.fn(async () => ({})),
  navigate: vi.fn(),
  toastAdd: vi.fn<(opts: Record<string, unknown>) => void>(),
  toastRemove: vi.fn<(opts: Record<string, unknown>) => void>(),
  capture: vi.fn(),
  captureQuiet: vi.fn(),
}))
vi.mock('ofetch', async importOriginal => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: original.ofetch.create({}, { fetch: external.fetch }) }
})
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'http://synthetic.invalid' }))
// Nuxt 4 は $fetch を #build/fetch から自動 import する。報告専用 POST を差し替える。
mockNuxtImport('$fetch', () => external.submit)
mockNuxtImport('navigateTo', () => external.navigate)
mockNuxtImport('useProxyDeskStore', () => () => ({ isPinned: false }))
mockNuxtImport('useGuardianshipSwitchStore', () => () => ({ isActingAs: false }))
mockNuxtImport('useErrorReport', () => () => ({ capture: external.capture, captureQuiet: external.captureQuiet }))
mockNuxtImport('useNotification', () => () => {
  const push = (severity: string) => (summary: string, detail?: string) => external.toastAdd({ severity, summary, detail })
  return { success: push('success'), info: push('info'), warn: push('warn'), error: push('error') }
})
mockNuxtImport('useI18n', () => () => {
  const i18n = useNuxtApp().$i18n
  return { t: (key: string) => i18n.t(key), te: (key: string) => i18n.te(key) }
})
const { useApi } = await import('~/composables/useApi')
const { useErrorHandler } = await import('~/composables/useErrorHandler')

const stopped = (code: string, message?: string) =>
  new Response(JSON.stringify({ error: { code, ...(message ? { message } : {}) } }), {
    status: 503, headers: { 'Content-Type': 'application/json', 'Retry-After': '600' },
  })
const tr = (key: string) => useNuxtApp().$i18n.t(key)
/**
 * エラー報告の回数。useApi がプラグインで先に読み込まれていると mockNuxtImport が効かないため、
 * 実物の useErrorReport が残す console.error（'[ErrorReport' で始まる行。クールダウン中の抑止も含む）も数える。
 */
let consoleError: ReturnType<typeof vi.spyOn>
const reports = () =>
  external.capture.mock.calls.length
  + external.captureQuiet.mock.calls.length
  + consoleError.mock.calls.filter((c: unknown[]) => String(c[0]).startsWith('[ErrorReport')).length

beforeEach(() => {
  setActivePinia(createPinia())
  for (const mock of Object.values(external)) mock.mockReset()
  external.submit.mockResolvedValue({})
  vi.stubGlobal('$fetch', external.submit)
  consoleError = vi.spyOn(console, 'error').mockImplementation(() => undefined)
  const report = useState<{ visible: boolean } | undefined>('errorReport').value
  if (report) report.visible = false
  const toast = useNuxtApp().$toast as {
    add: (opts: Record<string, unknown>) => void
    remove: (opts: Record<string, unknown>) => void
  }
  vi.spyOn(toast, 'add').mockImplementation(opts => external.toastAdd(opts))
  vi.spyOn(toast, 'remove').mockImplementation(opts => external.toastRemove(opts))
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
})
afterEach(async () => {
  await vi.runOnlyPendingTimersAsync()
  // 5xx の表示中トースト（モジュール状態）を次へ持ち越さない
  await vi.advanceTimersByTimeAsync(6000)
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

async function send(method: 'GET' | 'POST' | 'DELETE', handle = true) {
  const api = useApi()
  const error = await api('/api/v1/things', { method }).then(() => null, (e: unknown) => e)
  if (handle) useErrorHandler().handleApiError(error, 'things', '保存に失敗しました')
  await vi.advanceTimersByTimeAsync(600)
  return error
}
const toasts = () => external.toastAdd.mock.calls.map(c => c[0])
function expectQuiet() {
  expect(reports()).toBe(0)
  expect(external.navigate).not.toHaveBeenCalled()
}

describe('AC-29 useApi の 503（メンテナンス）', () => {
  it.each(['GET', 'POST', 'DELETE'] as const)('ADMIN_011 は %s でもトースト・エラー報告・ログアウトなしで、失敗は呼び出し元へ返す', async (method) => {
    external.fetch.mockResolvedValue(stopped('ADMIN_011', 'メンテナンス中です'))
    const error = await send(method)
    expect((error as { statusCode?: number }).statusCode).toBe(503)
    expect(toasts()).toEqual([])
    expectQuiet()
  })

  it('ADMIN_010 は専用の文言を1枚だけ出し、汎用の「サーバーエラー」にしない', async () => {
    external.fetch.mockResolvedValue(stopped('ADMIN_010', 'BE の閲覧のみの文言'))
    const error = await send('POST')
    expect((error as { statusCode?: number }).statusCode).toBe(503)
    expect(toasts()).toHaveLength(1)
    expect(toasts()[0]!.detail).toBe('BE の閲覧のみの文言')
    expect(toasts()[0]!.summary).not.toBe(tr('error.server'))
    expectQuiet()
  })

  it('ADMIN_010 に message が無くても6言語の専用キーで出す', async () => {
    external.fetch.mockResolvedValue(stopped('ADMIN_010'))
    await send('POST', false)
    expect(useNuxtApp().$i18n.te('error.ADMIN_010')).toBe(true)
    expect(toasts()).toHaveLength(1)
    expect(toasts()[0]!.detail).toBe(tr('error.ADMIN_010'))
    expectQuiet()
  })

  it('同時に何本失敗しても ADMIN_010 の表示は積み上がらない', async () => {
    external.fetch.mockImplementation(async () => stopped('ADMIN_010', 'BE の閲覧のみの文言'))
    const api = useApi()
    await Promise.all(Array.from({ length: 5 }, () => api('/api/v1/things', { method: 'POST' }).catch(() => 'failed')))
    await vi.advanceTimersByTimeAsync(600)
    const removed = external.toastRemove.mock.calls.map(c => c[0])
    expect(toasts().filter(m => !removed.includes(m))).toHaveLength(1)
    expect(toasts().every(m => m.detail === 'BE の閲覧のみの文言')).toBe(true)
  })

  it('メンテナンスの 503 は、同時に起きた本物の 5xx の件数に混ぜない', async () => {
    // 本物の 5xx はエラー報告も送る（useApi とは別の $fetch）。送信には成功を返し、送信失敗の記録を件数に混ぜない
    external.fetch.mockResolvedValueOnce(stopped('ADMIN_011', 'メンテナンス中です'))
    external.fetch.mockResolvedValueOnce(new Response('{}', { status: 500, headers: { 'Content-Type': 'application/json' } }))
    const api = useApi()
    await Promise.all(['/a', '/b'].map(url => api(url, { method: 'POST' }).catch(() => 'failed')))
    await vi.advanceTimersByTimeAsync(600)
    expect(toasts()).toHaveLength(1)
    expect(toasts()[0]!.detail).toBe(tr('error.server_retry'))
    expect(reports()).toBe(1)
    expect(external.submit).toHaveBeenCalledTimes(external.capture.mock.calls.length === 0 ? 1 : 0)
  })
})

describe('AC-29 captureQuiet もメンテナンスの 503 は送らない', () => {
  it.each(['ADMIN_010', 'ADMIN_011'])('%s', async (code) => {
    const { useErrorReport: actual } = await vi.importActual<typeof import('~/composables/useErrorReport')>('~/composables/useErrorReport')
    const report = actual()
    report.captureQuiet(Object.assign(new Error('503'), { statusCode: 503, data: { error: { code } } }))
    expect(external.submit).not.toHaveBeenCalled()
    report.captureQuiet(new Error('別の失敗'))
    expect(external.submit).toHaveBeenCalledTimes(1)
  })
})
