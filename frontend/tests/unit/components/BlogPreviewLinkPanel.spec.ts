// @vitest-environment nuxt
// CMP-261202-1736: 編集画面のプレビュー用リンク操作（下書き・審査待ちのときだけ表示・発行→表示→コピー・無効化）。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogPreviewLinkPanel from '~/components/blog/BlogPreviewLinkPanel.vue'

const external = vi.hoisted(() => ({ api: vi.fn(), success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useNotification', () => () => ({ success: external.success, error: external.error }))

const URL_ISSUED = 'https://example.com/blog/preview/abcDEF123_-abcDEF123_-abcDEF123_-abcDEF123_-'
const wrappers: VueWrapper[] = []

async function mountPanel(status: string) {
  // 編集画面と同じく、送信処理は親が渡す（ここでは直列化せず実際の API 関数をそのまま呼ぶ）
  const { createPreviewToken, deletePreviewToken } = useBlogApi()
  const wrapper = await mountSuspended(BlogPreviewLinkPanel, {
    props: {
      status,
      submitIssue: () => createPreviewToken(7),
      submitRevoke: () => deletePreviewToken(7),
    },
  })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  external.api.mockReset()
  external.success.mockReset()
  external.error.mockReset()
  external.api.mockImplementation(async (_path: string, opts?: { method?: string }) => {
    if (opts?.method === 'POST') {
      return { data: { postId: 7, previewToken: 'tok', previewUrl: URL_ISSUED, expiresAt: '2026-12-04T10:00:00+09:00' } }
    }
    return undefined
  })
  vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText: vi.fn().mockResolvedValue(undefined) } })
})
afterEach(async () => {
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
  await flushPromises()
  vi.unstubAllGlobals()
})

describe('BlogPreviewLinkPanel（CMP-261202-1736）', () => {
  it('下書き（DRAFT）と審査待ち（PENDING_REVIEW）のときだけ表示する', async () => {
    for (const status of ['DRAFT', 'PENDING_REVIEW']) {
      expect((await mountPanel(status)).find('[data-testid="blog-preview-panel"]').exists(), status).toBe(true)
    }
    for (const status of ['PUBLISHED', 'REJECTED', 'ARCHIVED', 'PENDING_SELF_REVIEW']) {
      expect((await mountPanel(status)).find('[data-testid="blog-preview-panel"]').exists(), status).toBe(false)
    }
  })

  it('審査待ち（PENDING_REVIEW）でも発行と無効化ができる', async () => {
    const wrapper = await mountPanel('PENDING_REVIEW')
    await wrapper.find('[data-testid="blog-preview-issue"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(true)
    await wrapper.find('[data-testid="blog-preview-revoke"]').trigger('click')
    await flushPromises()
    expect(external.api.mock.calls.filter(([, o]) => o?.method === 'DELETE')).toHaveLength(1)
    expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(false)
  })

  it('無効化に失敗したらエラーを通知し、表示中のリンクはそのまま残す', async () => {
    const wrapper = await mountPanel('DRAFT')
    await wrapper.find('[data-testid="blog-preview-issue"]').trigger('click')
    await flushPromises()
    external.api.mockRejectedValueOnce(new Error('HTTP 500'))

    await wrapper.find('[data-testid="blog-preview-revoke"]').trigger('click')
    await flushPromises()

    expect(external.error).toHaveBeenCalledTimes(1)
    expect(external.success).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(true)
  })

  it('発行すると POST を1回呼び、リンクを表示してコピーできる', async () => {
    const wrapper = await mountPanel('DRAFT')
    expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(false)

    await wrapper.find('[data-testid="blog-preview-issue"]').trigger('click')
    await flushPromises()

    const posts = external.api.mock.calls.filter(([, o]) => o?.method === 'POST')
    expect(posts).toHaveLength(1)
    expect(posts[0]?.[0]).toBe('/api/v1/blog/posts/7/preview-token')
    const input = wrapper.find('[data-testid="blog-preview-url"]')
    expect((input.element as HTMLInputElement).value).toBe(URL_ISSUED)

    await wrapper.find('[data-testid="blog-preview-copy"]').trigger('click')
    await flushPromises()
    expect(navigator.clipboard.writeText).toHaveBeenCalledWith(URL_ISSUED)
    expect(external.success).toHaveBeenCalledTimes(1)
  })

  it('発行に失敗したらリンクを出さずエラーを通知する', async () => {
    external.api.mockRejectedValueOnce(new Error('HTTP 500'))
    const wrapper = await mountPanel('DRAFT')
    await wrapper.find('[data-testid="blog-preview-issue"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(false)
    expect(external.error).toHaveBeenCalledTimes(1)
  })

  it('無効化すると DELETE を呼び、表示中のリンクを消す', async () => {
    const wrapper = await mountPanel('DRAFT')
    await wrapper.find('[data-testid="blog-preview-issue"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(true)

    await wrapper.find('[data-testid="blog-preview-revoke"]').trigger('click')
    await flushPromises()

    const deletes = external.api.mock.calls.filter(([, o]) => o?.method === 'DELETE')
    expect(deletes).toHaveLength(1)
    expect(deletes[0]?.[0]).toBe('/api/v1/blog/posts/7/preview-token')
    expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(false)
  })
})
