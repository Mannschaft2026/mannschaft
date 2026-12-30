import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import VideoUploadInput from '~/components/timeline/VideoUploadInput.vue'

/**
 * 動画の投稿に失敗したときの通知（CMP-260905-2214）。
 * 例外の message（内部の説明・通信先の URL・状態コード）を画面に出さず、表示言語の文言で知らせる。
 */
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = (typeof locales)[number]
type Tree = { [key: string]: string | Tree }
const common = Object.fromEntries(locales.map((l) => [
  l,
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${l}/common.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree,
])) as Record<Locale, Tree>

const m = vi.hoisted(() => ({ locale: 'ja', api: vi.fn(), error: vi.fn(), captureQuiet: vi.fn(), put: vi.fn() }))
const look = (key: string) =>
  key.split('.').reduce<string | Tree | undefined>((node, k) => (typeof node === 'object' ? node[k] : undefined), common[m.locale as Locale])
const text = (key: string) => {
  const value = look(key)
  return typeof value === 'string' ? value : key
}
mockNuxtImport('useI18n', () => () => ({ t: text, te: (key: string) => typeof look(key) === 'string' }))
vi.mock('~/composables/useApi', () => ({ useApi: () => m.api }))
mockNuxtImport('useNotification', () => () => ({ error: m.error, success: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: m.captureQuiet }))

/** 署名付き URL への PUT の代役。status が 0 なら通信の失敗。 */
function stubUpload(status: number) {
  vi.stubGlobal('XMLHttpRequest', class {
    status = status
    upload = {}
    onload?: () => void
    onerror?: () => void
    sent: unknown[] = []
    open(...args: unknown[]) { this.sent.push(...args) }
    setRequestHeader(...args: unknown[]) { this.sent.push(...args) }
    send() {
      m.put(...this.sent)
      if (status === 0) this.onerror?.()
      else this.onload?.()
    }
  })
}

async function upload() {
  const wrapper = await mountSuspended(VideoUploadInput, {
    props: { scopeType: 'TEAM', scopeId: 1 },
    global: { mocks: { $t: text }, stubs: { Button: true } },
  })
  const input = wrapper.get('input[type="file"]')
  Object.defineProperty(input.element, 'files', { value: [new File(['x'], 'a.mp4', { type: 'video/mp4' })] })
  await input.trigger('change')
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  m.locale = 'ja'
  m.api.mockReset().mockResolvedValue({ data: { uploadUrl: 'https://storage.example/x', fileKey: 'k', expiresInSeconds: 60 } })
  m.error.mockReset()
  m.captureQuiet.mockReset()
  m.put.mockReset()
})
afterEach(() => vi.unstubAllGlobals())

describe('VideoUploadInput の失敗の通知', () => {
  it.each(locales.flatMap((l) => [[l, 403], [l, 0]] as const))('%s: 保存先への送信の失敗（status=%i）を表示言語の文言で1回だけ知らせる', async (locale, status) => {
    m.locale = locale
    stubUpload(status)
    const wrapper = await upload()
    expect(m.error.mock.calls).toEqual([[text('dialog.error'), text('timeline.videoUploadError')]])
    expect(m.captureQuiet).toHaveBeenCalledTimes(1)
    // captureQuiet は「自前の API も落ちている」通信断の message を報告しない。保存先だけの失敗は報告に載せる
    expect((m.captureQuiet.mock.calls[0]![0] as Error).message).not.toMatch(/network error|failed to fetch|<no response>/i)
    expect(wrapper.emitted('uploaded')).toBeUndefined()
  })

  it('日本語の文言は変えない', () => {
    expect(text('timeline.videoUploadError')).toBe('動画のアップロードに失敗しました')
  })

  it('業務コードの無い 4xx でも、通信先の URL を含む例外の message を出さない', async () => {
    m.locale = 'de'
    m.api.mockRejectedValue(Object.assign(new Error('[POST] "https://api.example/x": 400 Bad Request'), { statusCode: 400 }))
    await upload()
    expect(m.error.mock.calls).toEqual([[text('dialog.error'), text('timeline.videoUploadError')]])
  })

  it('業務コードのある 4xx は、サーバーが返した理由を出す', async () => {
    m.api.mockRejectedValue(Object.assign(new Error('[POST] 403'), { statusCode: 403, data: { error: { code: 'TEST_UNKNOWN_001', message: '権限がありません' } } }))
    await upload()
    expect(m.error.mock.calls).toEqual([[text('dialog.error'), '権限がありません']])
  })

  it('5xx は共通の通知（useApi）に任せ、二重に出さない', async () => {
    m.api.mockRejectedValue(Object.assign(new Error('[POST] 500'), { statusCode: 500 }))
    await upload()
    expect(m.error).not.toHaveBeenCalled()
    expect(m.captureQuiet).toHaveBeenCalledTimes(1)
  })

  it('成功すると uploaded を渡し、通知は出さない', async () => {
    stubUpload(200)
    const wrapper = await upload()
    // API（VideoUploadUrlRequest）の項目名は camelCase。snake_case で送ると必ず 400 になる
    expect(m.api).toHaveBeenCalledWith('/api/v1/timeline/attachments/upload-url', {
      method: 'POST',
      body: { contentType: 'video/mp4', scopeType: 'TEAM', scopeId: 1 },
    })
    expect(wrapper.emitted('uploaded')?.[0]).toEqual([{ fileKey: 'k', fileName: 'a.mp4', fileSize: 1, contentType: 'video/mp4' }])
    expect(m.put).toHaveBeenCalledWith('PUT', 'https://storage.example/x', true, 'Content-Type', 'video/mp4')
    expect(m.error).not.toHaveBeenCalled()
  })
})
