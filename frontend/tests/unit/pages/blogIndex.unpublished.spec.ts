// @vitest-environment nuxt
// CMP-261202-1047 AC-21: マイブログ（/blog）の自分の投稿も、公開中は「非公開」で UNPUBLISHED を送り、
// 非公開は「再公開」で PUBLISHED を送る。状態ラベルとトーストは i18n キーで出す（日本語の直書きをしない）。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogIndexPage from '~/pages/blog/index.vue'

const external = vi.hoisted(() => ({ api: vi.fn(), success: vi.fn(), handleError: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ success: external.success, error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleError: external.handleError }))

let posts: Array<{ id: number, status: string }> = []

const stubs = {
  PageHeader: { template: '<div><slot name="actions" /></div>' },
  PageLoading: true,
  BlogPostList: true,
  BlogCreateDialog: true,
  BlogGuideModal: true,
  DashboardEmptyState: true,
  NuxtLink: { props: ['to'], template: '<a><slot /></a>' },
  Button: {
    props: ['label', 'loading', 'icon', 'title', 'ariaLabel'],
    emits: ['click'],
    template: '<button v-bind="$attrs" :title="title" @click="$emit(\'click\', $event)">{{ label }}</button>',
  },
}
const wrappers: VueWrapper[] = []

beforeEach(() => {
  posts = []
  external.api.mockReset()
  external.success.mockReset()
  external.api.mockImplementation(async (path: string, opts?: { method?: string, body?: Record<string, unknown> }) => {
    if ((opts?.method ?? 'GET') === 'GET') {
      return {
        data: posts.map(p => ({
          id: p.id,
          content: { title: `記事${p.id}`, slug: `s-${p.id}`, body: '', excerpt: null, coverImageUrl: null },
          meta: { status: p.status, visibility: null, postType: 'BLOG', publicVisible: true },
          scope: { teamId: null, organizationId: null, userId: 100, authorId: 100 },
          tags: [],
        })),
      }
    }
    return { data: { id: 1, meta: { status: opts?.body?.status } } }
  })
})
afterEach(async () => {
  for (const w of wrappers.splice(0)) w.unmount()
  await flushPromises()
})

async function mountPage() {
  const wrapper = await mountSuspended(BlogIndexPage, { route: '/blog', global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

function publishCalls() {
  return external.api.mock.calls.filter(([path]) => /\/publish$/.test(String(path)))
}

describe('マイブログの非公開・再公開（CMP-261202-1047）', () => {
  it('公開中の自分の投稿は「非公開」で UNPUBLISHED を送り、非公開になったトーストを出す', async () => {
    posts = [{ id: 1, status: 'PUBLISHED' }]
    const wrapper = await mountPage()
    const toggle = wrapper.get('[data-testid="blog-my-post-toggle-1"]')
    expect(toggle.attributes('title')).toBe('blog.post.unpublishButton')

    await toggle.trigger('click')
    await flushPromises()

    expect(publishCalls()).toEqual([['/api/v1/users/me/blog/posts/1/publish', { method: 'PATCH', body: { status: 'UNPUBLISHED' } }]])
    expect(external.success).toHaveBeenCalledWith('blog.post.unpublishSuccess')
    expect(wrapper.text()).toContain('blog.post.unpublished')
  })

  it('非公開の自分の投稿は「再公開」で PUBLISHED を送り、再公開のトーストを出す', async () => {
    posts = [{ id: 2, status: 'UNPUBLISHED' }]
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain('blog.post.unpublished')
    const toggle = wrapper.get('[data-testid="blog-my-post-toggle-2"]')
    expect(toggle.attributes('title')).toBe('blog.post.republishButton')

    await toggle.trigger('click')
    await flushPromises()

    expect(publishCalls()).toEqual([['/api/v1/users/me/blog/posts/2/publish', { method: 'PATCH', body: { status: 'PUBLISHED' } }]])
    expect(external.success).toHaveBeenCalledWith('blog.post.republishSuccess')
    expect(wrapper.text()).toContain('blog.post.published')
  })

  it('下書きは「公開」で PUBLISHED を送り、公開のトーストを出す', async () => {
    posts = [{ id: 3, status: 'DRAFT' }]
    const wrapper = await mountPage()
    const toggle = wrapper.get('[data-testid="blog-my-post-toggle-3"]')
    expect(toggle.attributes('title')).toBe('blog.post.publishButton')

    await toggle.trigger('click')
    await flushPromises()

    expect(publishCalls()).toEqual([['/api/v1/users/me/blog/posts/3/publish', { method: 'PATCH', body: { status: 'PUBLISHED' } }]])
    expect(external.success).toHaveBeenCalledWith('blog.post.publishSuccess')
  })

  it('状態ラベルとトーストに日本語を直書きしない（下書き・公開済み・予約済み・アーカイブ）', async () => {
    posts = [
      { id: 11, status: 'DRAFT' },
      { id: 12, status: 'PUBLISHED' },
      { id: 13, status: 'SCHEDULED' },
      { id: 14, status: 'ARCHIVED' },
    ]
    const wrapper = await mountPage()
    const text = wrapper.text()
    for (const literal of ['下書き', '公開済み', '予約済み', 'アーカイブ']) {
      expect(text).not.toContain(literal)
    }
    for (const key of ['blog.post.draft', 'blog.post.published', 'blog.post.scheduled', 'blog.post.archived']) {
      expect(text).toContain(key)
    }
  })
})
