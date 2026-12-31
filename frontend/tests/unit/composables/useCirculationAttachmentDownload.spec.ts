// @vitest-environment happy-dom
/**
 * 試練: 回覧添付の保存処理の切り出し（CMP-261228-2324）。
 * 詳細モーダルと確認モーダルで共用する `useCirculationAttachmentDownload`。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { CirculationAttachment } from '~/types/circulation'

const mocks = vi.hoisted(() => ({
  getUrl: vi.fn(),
  showError: vi.fn(),
}))
mockNuxtImport('useCirculationApi', () => () => ({ getCirculationAttachmentDownloadUrl: mocks.getUrl }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.showError, showSuccess: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

interface Download {
  isDownloading: (attachmentId: number) => boolean
  download: (documentId: number, attachment: CirculationAttachment) => Promise<void> | void
  invalidate: () => void
}

// 未実装のうちも各テストが個別に失敗するよう、glob で読む。
const modules = import.meta.glob<{ useCirculationAttachmentDownload: () => Download }>(
  '../../../app/composables/useCirculationAttachmentDownload.ts',
)

async function use(): Promise<Download> {
  const load = Object.values(modules)[0]
  if (!load) throw new Error('useCirculationAttachmentDownload が未実装')
  return (await load()).useCirculationAttachmentDownload()
}

const attachment = (id: number): CirculationAttachment => ({
  id,
  documentId: 55,
  fileKey: `circulation/55/key-${id}`,
  originalFilename: '議事録.pdf',
  fileSize: 10,
  mimeType: 'application/pdf',
  createdAt: '2026-12-01T00:00:00',
})
const URL_OK = 'https://storage.invalid/a?X-Amz-Signature=secret'
const response = { data: { downloadUrl: URL_OK, expiresInSeconds: 300 } }

function deferred() {
  let resolve!: (value: unknown) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

const flush = () => new Promise(resolve => setTimeout(resolve, 0))
let clicks: string[] = []

beforeEach(() => {
  vi.clearAllMocks()
  clicks = []
  mocks.getUrl.mockResolvedValue(response)
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
    clicks.push(this.href)
  })
})
afterEach(() => vi.restoreAllMocks())

describe('useCirculationAttachmentDownload', () => {
  it('AC-2: 文書と添付の ID で URL を取り、保存を1回始める', async () => {
    const d = await use()

    await d.download(55, attachment(1))
    await flush()

    expect(mocks.getUrl).toHaveBeenCalledWith(55, 1)
    expect(clicks).toEqual([URL_OK])
    expect(d.isDownloading(1)).toBe(false)
  })

  it('AC-9: 取得中の二重押しは呼ばず、別の添付は止めない', async () => {
    const first = deferred()
    mocks.getUrl.mockReturnValueOnce(first.promise)
    const d = await use()

    const running = d.download(55, attachment(1))
    d.download(55, attachment(1))
    expect(mocks.getUrl).toHaveBeenCalledTimes(1)
    expect(d.isDownloading(1)).toBe(true)
    expect(d.isDownloading(2)).toBe(false)

    await d.download(55, attachment(2))
    expect(mocks.getUrl).toHaveBeenCalledTimes(2)

    first.resolve(response)
    await running
    await flush()
    expect(d.isDownloading(1)).toBe(false)
  })

  it('AC-8: invalidate の後に届いた応答では保存を始めず、処理中も残さない', async () => {
    const pending = deferred()
    mocks.getUrl.mockReturnValueOnce(pending.promise)
    const d = await use()

    const running = d.download(55, attachment(1))
    d.invalidate()
    expect(d.isDownloading(1)).toBe(false)
    pending.resolve(response)
    await running
    await flush()

    expect(clicks).toEqual([])
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('AC-8: invalidate の後に届いた失敗は知らせない', async () => {
    const pending = deferred()
    mocks.getUrl.mockReturnValueOnce(pending.promise)
    const d = await use()

    const running = d.download(55, attachment(1))
    d.invalidate()
    pending.reject({ statusCode: 403 })
    await running
    await flush()

    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it.each([
    ['5xx', { statusCode: 500 }],
    ['基盤の 429', { statusCode: 429, data: { error: 'Too many requests' } }],
  ])('AC-9: %s は useApi が知らせるので重ねない', async (_name, error) => {
    mocks.getUrl.mockRejectedValueOnce(error)
    const d = await use()

    await d.download(55, attachment(1))
    await flush()

    expect(mocks.showError).not.toHaveBeenCalled()
    expect(d.isDownloading(1)).toBe(false)
  })

  it.each([
    ['403', { statusCode: 403 }],
    ['404', { response: { status: 404 } }],
    ['業務固有の 429', { statusCode: 429, data: { error: { code: 'VILLAGE_012' } } }],
    ['応答なし', new Error('network')],
  ])('AC-9: %s の失敗は1回だけ知らせ、もう一度押せる', async (_name, error) => {
    mocks.getUrl.mockRejectedValueOnce(error)
    const d = await use()

    await d.download(55, attachment(1))
    await flush()

    expect(mocks.showError).toHaveBeenCalledTimes(1)
    expect(d.isDownloading(1)).toBe(false)
    await d.download(55, attachment(1))
    await flush()
    expect(clicks).toEqual([URL_OK])
  })
})
