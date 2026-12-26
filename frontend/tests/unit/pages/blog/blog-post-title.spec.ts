import { beforeAll, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import BlogPostPage from '~/pages/blog/posts/[slug].vue'
import UserBlogPostPage from '~/pages/users/[userId]/blog/posts/[slug].vue'

/** 題名を伏せる記事のページタイトルが、表示言語の「ブログ記事」になる（CMP-260905-2214）。 */
const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  api.mockImplementation(async (path: string) =>
    path.startsWith('/api/v1/content-gates/check')
      ? { data: { accessible: false, titleHidden: true, requiredItems: [] } }
      : { data: { id: 11, content: { title: '伏せる題名', slug: 's', body: null }, tags: [], seriesId: null } })
})

it.each([
  ['チーム・組織の記事', BlogPostPage, '/blog/posts/s?teamId=1'],
  ['個人の記事', UserBlogPostPage, '/users/43/blog/posts/s'],
])('%s', async (_name, page, route) => {
  const stubs = { PaywallLock: true, BackButton: true, UserFollowButton: true, BlogSeriesNav: true, BlogRelatedPosts: true }
  const wrapper = await mountSuspended(page, { route, global: { stubs } })
  await flushPromises()
  await vi.waitFor(() => expect(document.title).toContain('ブログ記事'))
  expect(document.title).not.toContain('伏せる題名')
  wrapper.unmount()
})
