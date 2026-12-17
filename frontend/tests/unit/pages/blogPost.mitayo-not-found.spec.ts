// @vitest-environment nuxt
// CMP-261125-2120 ALIC-4: 記事を表示中にスコープのアーカイブ等で みたよ！が 404 CMS_001（記事の不在と同一応答）に
// なったら、記事を出したままトーストを重ねるのではなく、記事詳細の「見つからない」表示へ切り替える。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogPostPage from '~/pages/blog/posts/[slug].vue'
import UserBlogPostPage from '~/pages/users/[userId]/blog/posts/[slug].vue'
import type { BlogPostResponse } from '~/types/cms'

const external = vi.hoisted(() => ({ api: vi.fn(), error: vi.fn(), report: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useErrorHandler', () => () => ({ handleError: external.error }))
mockNuxtImport('useErrorReport', () => () => ({ capture: external.report, captureQuiet: external.report }))

const slug = 'reacted-post'
const post = {
  id: 21,
  content: { title: 'みたよ済みの記事', slug, body: '本文', excerpt: null, coverImageUrl: null },
  author: { id: 43, displayName: 'author', avatarUrl: null },
  stats: { viewCount: 1, readingTimeMinutes: 1, mitayo: true, mitayoCount: 1 },
  tags: [], seriesId: null, seriesName: null, seriesOrder: null, scheduledAt: null,
} satisfies BlogPostResponse
const wrappers: VueWrapper[] = []
const stubs = {
  BackButton: true, PageLoading: true, BlogSeriesNav: true, BlogRelatedPosts: true,
  BlogPostDetail: { props: ['post'], template: '<article>{{ post.content.title }}</article>' },
  PaywallLock: { template: '<slot />' },
  TimelineMitayoButton: { emits: ['toggle'], template: '<button data-testid="mitayo" @click="$emit(\'toggle\')">mitayo</button>' },
  DashboardEmptyState: { props: ['message'], template: '<p data-testid="empty">{{ message }}</p>' },
}

function apiError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status,
    status,
    data: code ? { error: { code, message: 'ブログ記事が見つかりません' } } : undefined,
  })
}

let reactionError: Error | null = null

beforeEach(() => {
  external.api.mockReset()
  external.error.mockReset()
  reactionError = null
  external.api.mockImplementation(async (path: string) => {
    if (path === '/api/v1/content-gates/check') return { data: { accessible: true, titleHidden: false, requiredItems: [] } }
    if (path.endsWith('/reactions')) {
      if (reactionError) throw reactionError
      return { data: { mitayo: false, mitayoCount: 0 } }
    }
    return { data: post }
  })
})
afterEach(async () => {
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
  await flushPromises()
})

async function mount(page: 'team' | 'user') {
  const wrapper = page === 'team'
    ? await mountSuspended(BlogPostPage, { route: `/blog/posts/${slug}?teamId=5`, global: { stubs } })
    : await mountSuspended(UserBlogPostPage, { route: `/users/43/blog/posts/${slug}`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  await vi.waitFor(() => expect(wrapper.find('[data-testid="mitayo"]').exists()).toBe(true))
  return wrapper
}

describe('みたよ！が記事の不在（404 CMS_001）になったときの表示（ALIC-4）', () => {
  it.each(['team', 'user'] as const)('%s の記事ページ: CMS_001 を受けたら記事を消して「見つからない」表示にし、トーストを出さない', async page => {
    const wrapper = await mount(page)
    reactionError = apiError(404, 'CMS_001')

    await wrapper.find('[data-testid="mitayo"]').trigger('click')
    await flushPromises()

    await vi.waitFor(() => expect(wrapper.find('[data-testid="empty"]').exists()).toBe(true))
    expect(wrapper.find('[data-testid="empty"]').text()).not.toBe('')
    expect(wrapper.text()).not.toContain(post.content.title)
    // ボタンも消えるので、押すたびにトーストが重なることもない
    expect(wrapper.find('[data-testid="mitayo"]').exists()).toBe(false)
    expect(external.error).not.toHaveBeenCalled()
  })

  it('「見つからない」表示は、記事を最初から開けなかったとき（404）と同じ文言', async () => {
    external.api.mockImplementationOnce(async () => { throw apiError(404, 'CMS_001') })
    const absent = await mountSuspended(BlogPostPage, { route: `/blog/posts/${slug}?teamId=5`, global: { stubs } })
    wrappers.push(absent)
    await flushPromises()
    await vi.waitFor(() => expect(absent.find('[data-testid="empty"]').exists()).toBe(true))

    const wrapper = await mount('team')
    reactionError = apiError(404, 'CMS_001')
    await wrapper.find('[data-testid="mitayo"]').trigger('click')
    await flushPromises()

    await vi.waitFor(() => expect(wrapper.find('[data-testid="empty"]').exists()).toBe(true))
    expect(wrapper.find('[data-testid="empty"]').text()).toBe(absent.find('[data-testid="empty"]').text())
  })

  it.each([
    ['500', apiError(500)],
    ['CMS_001 以外の 404', apiError(404, 'COMMON_404')],
  ])('%s は従来どおりエラー処理に渡し、記事は表示したまま', async (_label, error) => {
    const wrapper = await mount('team')
    reactionError = error

    await wrapper.find('[data-testid="mitayo"]').trigger('click')
    await flushPromises()

    await vi.waitFor(() => expect(external.error).toHaveBeenCalledTimes(1))
    expect(wrapper.text()).toContain(post.content.title)
    expect(wrapper.find('[data-testid="empty"]').exists()).toBe(false)
  })
})
