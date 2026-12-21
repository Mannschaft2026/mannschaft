// @vitest-environment nuxt
// CMP-261008-1701: 詳細の403/404・不正入力は同じ不在表示、5xx/通信失敗は診断経路へ残す。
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

const slug = 'private-post'
const post = {
  id: 11,
  content: { title: '本文を含む記事', slug, body: 'secret', excerpt: null, coverImageUrl: null },
  author: { id: 43, displayName: 'author', avatarUrl: null },
  tags: [], seriesId: null, seriesName: null, seriesOrder: null, scheduledAt: null,
} satisfies BlogPostResponse
const wrappers: VueWrapper[] = []
const stubs = {
  BackButton: true, PageLoading: true, TimelineMitayoButton: true, UserFollowButton: true, BlogSeriesNav: true, BlogRelatedPosts: true,
  BlogPostDetail: { props: ['post'], template: '<article>{{ post.content.title }}</article>' },
  PaywallLock: { template: '<slot />' },
  DashboardEmptyState: { props: ['message'], template: '<p data-testid="empty">{{ message }}</p>' },
}
const errorFor = (status: number) => Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status })

beforeEach(() => {
  external.api.mockReset()
  external.error.mockReset()
  external.api.mockImplementation(async (path: string) => {
    if (path === '/api/v1/content-gates/check') return { data: { accessible: true, titleHidden: false, requiredItems: [] } }
    return { data: post }
  })
})
afterEach(async () => {
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
  await flushPromises()
})
async function mountBlog(query = '') {
  const wrapper = await mountSuspended(BlogPostPage, { route: `/blog/posts/${slug}${query}`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
async function mountUser(userId: string) {
  const wrapper = await mountSuspended(UserBlogPostPage, { route: `/users/${userId}/blog/posts/${slug}`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
async function emptyMessage(wrapper: VueWrapper) {
  await vi.waitFor(() => expect(wrapper.find('[data-testid="empty"]').exists()).toBe(true))
  return wrapper.find('[data-testid="empty"]').text()
}

describe('ブログ詳細の不在正規化（CMP-261008-1701）', () => {
  it.each([403, 404])('通常詳細のHTTP %iは翻訳済み不在表示に畳み、トーストを出さない', async status => {
    external.api.mockRejectedValueOnce(errorFor(status))
    const wrapper = await mountBlog()
    expect(await emptyMessage(wrapper)).not.toBe('')
    expect(wrapper.text()).not.toContain(post.content.title)
    expect(external.error).not.toHaveBeenCalled()
  })

  it.each([403, 404])('個人詳細のHTTP %iも通常詳細と同じ不在表示に畳み、トーストを出さない', async status => {
    external.api.mockRejectedValueOnce(errorFor(status))
    const personal = await emptyMessage(await mountUser('43'))
    external.api.mockReset()
    external.api.mockRejectedValueOnce(errorFor(status))
    expect(await emptyMessage(await mountBlog())).toBe(personal)
    expect(external.error).not.toHaveBeenCalled()
  })

  it('通常詳細の不正scope queryはHTTP送信せず、404と同じ不在表示にする', async () => {
    external.api.mockRejectedValueOnce(errorFor(404))
    const absent = await emptyMessage(await mountBlog())
    external.api.mockClear()
    const invalid = await mountBlog('?teamId=0&organizationId=42')
    expect(await emptyMessage(invalid)).toBe(absent)
    expect(external.api).not.toHaveBeenCalled()
    expect(external.error).not.toHaveBeenCalled()
  })

  it.each(['invalid', '1.5', '0', '9223372036854775808'])('個人詳細の不正userId %sはAPIを呼ばず404と同じ不在表示にする', async userId => {
    external.api.mockRejectedValueOnce(errorFor(404))
    const absent = await emptyMessage(await mountUser('43'))
    external.api.mockClear()
    const invalid = await mountUser(userId)
    expect(await emptyMessage(invalid)).toBe(absent)
    expect(external.api).not.toHaveBeenCalled()
    expect(external.error).not.toHaveBeenCalled()
  })

  it('個人詳細のLong最大userIdはNumberへ丸めずそのままAPIへ送る', async () => {
    await mountUser('9223372036854775807')
    await vi.waitFor(() => expect(external.api).toHaveBeenCalledWith(
      `/api/v1/users/9223372036854775807/blog/posts/${slug}`,
    ))
  })

  it.each([500, undefined])('通常詳細の%sは不在へ畳まず既存の診断経路に渡す', async status => {
    external.api.mockRejectedValueOnce(status === undefined ? new TypeError('fetch failed') : errorFor(status))
    const wrapper = await mountBlog()
    await vi.waitFor(() => expect(external.error).toHaveBeenCalledTimes(1))
    expect(wrapper.find('[data-testid="empty"]').exists()).toBe(true)
  })
})
