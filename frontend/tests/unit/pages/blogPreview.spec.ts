// @vitest-environment nuxt
// CMP-261202-1736: プレビュー閲覧ページ（未認証）。404 は「リンクが無効か期限切れです」、成功は本文を表示する。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import BlogPreviewPage from '~/pages/blog/preview/[token].vue'

const external = vi.hoisted(() => ({ getPreview: vi.fn() }))
mockNuxtImport('usePublicBlogPreviewApi', () => () => ({ getPreview: external.getPreview }))

const TOKEN = 'abcDEF123_-abcDEF123_-abcDEF123_-abcDEF123_-'
const wrappers: VueWrapper[] = []
const stubs = {
  SectionCard: { template: '<section><slot /></section>' },
  LoadingBounce: true,
}

async function mountPreview() {
  const wrapper = await mountSuspended(BlogPreviewPage, { route: `/blog/preview/${TOKEN}`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
const errorFor = (status: number) => new Error(`HTTP ${status}`)

beforeEach(() => { external.getPreview.mockReset() })
afterEach(async () => {
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
  await flushPromises()
})

// JSON を import すると i18n プラグインが翻訳メッセージの AST に変換するため、素の文字列として読む。
const LOCALES = ['ja', 'en', 'de', 'es', 'ko', 'zh'] as const
type PreviewMessages = Record<string, string>
function readPreview(lang: string): PreviewMessages {
  const json = JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${lang}/common.json`), 'utf-8'))
  return json.blog.preview as PreviewMessages
}

describe('プレビューの文言（6言語）', () => {
  it.each(LOCALES)('%s に blog.preview の全キーがある', lang => {
    const keys = Object.keys(readPreview('ja'))
    const preview = readPreview(lang)
    for (const key of keys) expect(preview[key], key).toBeTruthy()
  })
  it('ja の案内文は仕様どおり', () => {
    expect(readPreview('ja').invalid).toBe('リンクが無効か期限切れです')
  })
})

describe('トークン入り URL のページの応答ヘッダ（nuxt.config routeRules）', () => {
  const config = readFileSync(resolve(process.cwd(), 'nuxt.config.ts'), 'utf-8')
  it('/blog/preview/** は SSR 無効で、no-referrer・noindex・no-store を付ける', () => {
    expect(config).toMatch(/'\/blog\/preview\/\*\*': \{ ssr: false, headers: PRIVATE_TOKEN_PAGE_HEADERS \}/)
    expect(config).toMatch(/'\/shared\/\*\*': \{ headers: PRIVATE_TOKEN_PAGE_HEADERS \}/)
    expect(config).toContain("'Referrer-Policy': 'no-referrer'")
    expect(config).toContain("'X-Robots-Tag': 'noindex, nofollow'")
    expect(config).toContain("'Cache-Control': 'no-store'")
  })
})

describe('ブログ プレビュー閲覧ページ（CMP-261202-1736）', () => {
  it('有効なトークンなら、URL のトークンで API を1回呼び、タイトルと本文を表示する', async () => {
    external.getPreview.mockResolvedValue({
      data: { title: 'レビュー対象の下書き', body: '本文の段落', expiresAt: '2026-12-04T10:00:00+09:00' },
    })
    const wrapper = await mountPreview()
    await vi.waitFor(() => expect(wrapper.find('[data-testid="blog-preview-content"]').exists()).toBe(true))
    expect(external.getPreview).toHaveBeenCalledTimes(1)
    expect(external.getPreview).toHaveBeenCalledWith(TOKEN)
    expect(wrapper.text()).toContain('レビュー対象の下書き')
    expect(wrapper.text()).toContain('本文の段落')
    expect(wrapper.find('[data-testid="blog-preview-invalid"]').exists()).toBe(false)
  })

  it.each([404, 401, 500])('HTTP %i は「リンクが無効か期限切れです」を表示し、本文を出さない', async status => {
    external.getPreview.mockRejectedValue(errorFor(status))
    const wrapper = await mountPreview()
    await vi.waitFor(() => expect(wrapper.find('[data-testid="blog-preview-invalid"]').exists()).toBe(true))
    // テスト環境の言語に依らず、案内文（blog.preview.invalid）が出ていること。
    expect(wrapper.find('[data-testid="blog-preview-invalid"]').text().length).toBeGreaterThan(0)
    expect(wrapper.find('[data-testid="blog-preview-invalid"]').text()).not.toBe('blog.preview.invalid')
    expect(wrapper.find('[data-testid="blog-preview-content"]').exists()).toBe(false)
  })

  it('getPreview が（HTTP 以外の失敗でも）reject したら、無効表示だけを出して本文を出さない', async () => {
    external.getPreview.mockRejectedValue(new Error('network down'))
    const wrapper = await mountPreview()
    await vi.waitFor(() => expect(wrapper.find('[data-testid="blog-preview-invalid"]').exists()).toBe(true))
    expect(wrapper.find('[data-testid="blog-preview-content"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('本文の段落')
  })

  it('下書きを noindex・no-referrer にする', async () => {
    external.getPreview.mockRejectedValue(errorFor(404))
    await mountPreview()
    const robots = document.head.querySelector('meta[name="robots"]')
    expect(robots?.getAttribute('content')).toContain('noindex')
    expect(document.head.querySelector('meta[name="referrer"]')?.getAttribute('content')).toBe('no-referrer')
  })
})
