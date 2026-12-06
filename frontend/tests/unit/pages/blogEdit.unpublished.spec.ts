// @vitest-environment nuxt
// CMP-261202-1047 AC-22: 編集画面は非公開（UNPUBLISHED）の記事に「再公開」を出し、状態ラベルを i18n キーで出す。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogEditPage from '~/pages/blog/posts/[id]/edit.vue'

const POST_ID = 10
const external = vi.hoisted(() => ({ api: vi.fn(), error: vi.fn(), success: vi.fn(), info: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const auth = vi.hoisted(() => ({ currentUser: { id: 100 } as { id: number } | null, isSystemAdmin: false }))
mockNuxtImport('useAuthStore', () => () => auth)
// mountSuspended の route 指定だけでは動的ページの params.id が解決されない（postId が NaN になる）ため、
// 送り先の記事 ID を検証できるよう useRoute を固定する。
mockNuxtImport('useRoute', () => () => ({ params: { id: String(POST_ID) }, query: {}, path: `/blog/posts/${POST_ID}/edit` }))
mockNuxtImport('useNotification', () => () => ({
  success: external.success, info: external.info, error: external.error, warn: vi.fn(),
}))

const calls: { path: string, method: string, body?: Record<string, unknown> }[] = []
let serverVersion = 3
let postStatus = 'UNPUBLISHED'

const stubs = {
  PageLoading: true,
  MarkdownEditor: true,
  BlogMediaUploader: true,
  AnnouncementToggle: true,
  PublicVisibleToggle: true,
  Tag: { props: ['value', 'severity'], template: '<span data-testid="blog-status-tag">{{ value }}</span>' },
}
const wrappers: VueWrapper[] = []

beforeEach(() => {
  calls.length = 0
  serverVersion = 3
  postStatus = 'UNPUBLISHED'
  external.api.mockReset()
  external.success.mockReset()
  external.api.mockImplementation(async (path: string, opts?: { method?: string, body?: Record<string, unknown> }) => {
    const method = opts?.method ?? 'GET'
    calls.push({ path, method, body: opts?.body })
    if (method === 'PUT' || method === 'PATCH') serverVersion += 1
    return {
      data: {
        id: POST_ID,
        content: { title: '非公開の記事', body: '本文', slug: 's' },
        meta: { status: postStatus },
        scope: { teamId: 5, organizationId: null, authorId: 100 },
        audit: { version: serverVersion },
      },
    }
  })
})
afterEach(async () => {
  for (const w of wrappers.splice(0)) w.unmount()
  await flushPromises()
})

async function mountEdit() {
  const wrapper = await mountSuspended(BlogEditPage, { route: `/blog/posts/${POST_ID}/edit`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

describe('ブログ編集画面の非公開記事（CMP-261202-1047）', () => {
  it('非公開の記事は状態ラベルが i18n キー（非公開）で、「今すぐ公開」ではなく「再公開」を出す', async () => {
    const wrapper = await mountEdit()
    expect(wrapper.get('[data-testid="blog-status-tag"]').text()).toBe('blog.post.status.unpublished')
    expect(wrapper.find('[data-testid="blog-republish-button"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="blog-publish-now-button"]').exists()).toBe(false)
  })

  it('「再公開」は保存してから PUBLISHED を送り（予約日時は送らない）、再公開のトーストを出す', async () => {
    const wrapper = await mountEdit()
    await wrapper.get('[data-testid="blog-republish-button"]').trigger('click')
    await flushPromises()

    const writes = calls.filter(c => c.method !== 'GET')
    expect(writes.map(c => c.method)).toEqual(['PUT', 'PATCH'])
    expect(writes[1]!.path).toBe(`/api/v1/users/me/blog/posts/${POST_ID}/publish`)
    expect(writes[1]!.body).toEqual({ status: 'PUBLISHED' })
    expect(external.success).toHaveBeenCalledWith('blog.post.republishSuccess')
  })

  it.each([
    ['DRAFT', 'blog.post.status.draft'],
    ['PUBLISHED', 'blog.post.status.published'],
    ['SCHEDULED', 'blog.post.status.scheduled'],
    ['PENDING_SELF_REVIEW', 'blog.post.status.pendingSelfReview'],
    ['PENDING_REVIEW', 'blog.post.status.pendingReview'],
    ['REJECTED', 'blog.post.status.rejected'],
    ['ARCHIVED', 'blog.post.status.archived'],
  ])('状態 %s のラベルは i18n キー %s で出す（日本語の直書きをしない）', async (status, label) => {
    postStatus = status
    const wrapper = await mountEdit()
    expect(wrapper.get('[data-testid="blog-status-tag"]').text()).toBe(label)
    expect(wrapper.find('[data-testid="blog-republish-button"]').exists()).toBe(false)
  })

  it('下書きには従来どおり「今すぐ公開」を出し、「再公開」は出さない', async () => {
    postStatus = 'DRAFT'
    const wrapper = await mountEdit()
    expect(wrapper.find('[data-testid="blog-publish-now-button"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="blog-republish-button"]').exists()).toBe(false)
  })
})
