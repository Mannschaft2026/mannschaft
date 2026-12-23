// @vitest-environment nuxt
// CMP-261218-1621 PR2 試練 AC-12（個人ブログ分）: 退会者・不存在ユーザーの個人ブログ一覧は API が 404 を返す（AC-3）。
// そのとき、お気に入り（BLOG_AUTHOR。entityId に旧ユーザー ID を載せる）などの導線を画面に残さず、不在表示にする。
// 有効ユーザーの 0 件（200 空一覧）は従来どおりお気に入りを出し、記事なしの表示にする（陽性対照）。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import UserBlogIndexPage from '~/pages/users/[userId]/blog/index.vue'

const external = vi.hoisted(() => ({ api: vi.fn(), error: vi.fn(), report: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useErrorHandler', () => () => ({ handleError: external.error }))
mockNuxtImport('useErrorReport', () => () => ({ capture: external.report, captureQuiet: external.report }))

const wrappers: VueWrapper[] = []
const stubs = {
  PageHeader: true,
  PageLoading: true,
  UserFollowButton: true,
  FavoriteToggleButton: {
    props: ['entityType', 'entityId', 'entityName'],
    template: '<button data-testid="favorite">{{ entityType }}:{{ entityId }}</button>',
  },
  DashboardEmptyState: { props: ['message'], template: '<p data-testid="empty">{{ message }}</p>' },
}
const errorFor = (status: number) => Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status })

beforeEach(() => {
  external.api.mockReset()
  external.error.mockReset()
})
afterEach(async () => {
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
  await flushPromises()
})

async function mountIndex(userId: string) {
  const wrapper = await mountSuspended(UserBlogIndexPage, { route: `/users/${userId}/blog`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

describe('個人ブログ一覧の 404（退会者・不存在。CMP-261218-1621 AC-12）', () => {
  it('API が 404 なら、お気に入り（BLOG_AUTHOR）の導線を出さず不在表示にする', async () => {
    external.api.mockRejectedValue(errorFor(404))
    const wrapper = await mountIndex('43')

    await vi.waitFor(() => expect(wrapper.find('[data-testid="empty"]').exists()).toBe(true))
    expect(wrapper.find('[data-testid="favorite"]').exists()).toBe(false)
    expect(wrapper.html()).not.toContain('BLOG_AUTHOR')
    expect(wrapper.find('a[href^="/users/43/blog/posts/"]').exists()).toBe(false)
  })

  it('404 の不在表示は「記事がありません」（有効ユーザーの 0 件）と区別する', async () => {
    external.api.mockResolvedValueOnce({ data: [], meta: { total: 0, page: 0, size: 50, totalPages: 0 } })
    const empty = await mountIndex('44')
    await vi.waitFor(() => expect(empty.find('[data-testid="empty"]').exists()).toBe(true))
    const emptyMessage = empty.find('[data-testid="empty"]').text()

    external.api.mockRejectedValue(errorFor(404))
    const missing = await mountIndex('43')
    await vi.waitFor(() => expect(missing.find('[data-testid="empty"]').exists()).toBe(true))

    expect(missing.find('[data-testid="empty"]').text()).not.toBe('')
    expect(missing.find('[data-testid="empty"]').text()).not.toBe(emptyMessage)
  })

  it('有効ユーザーの 0 件（200 空一覧）は従来どおりお気に入りを出す（陽性対照）', async () => {
    external.api.mockResolvedValueOnce({ data: [], meta: { total: 0, page: 0, size: 50, totalPages: 0 } })
    const wrapper = await mountIndex('44')

    await vi.waitFor(() => expect(wrapper.find('[data-testid="favorite"]').exists()).toBe(true))
    expect(wrapper.find('[data-testid="favorite"]').text()).toBe('BLOG_AUTHOR:44')
  })
})
