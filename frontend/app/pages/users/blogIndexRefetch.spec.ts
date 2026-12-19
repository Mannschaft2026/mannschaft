import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import Page from './[userId]/blog/index.vue'

// CMP-261008-1704 差し戻し: フォロー解除後の一覧の再取得。失敗したら限定記事を残さず、古い応答で上書きしない。

const getUserPosts = vi.fn()
const handleError = vi.fn()
mockNuxtImport('useBlogApi', () => () => ({ getUserPosts }))
mockNuxtImport('useErrorHandler', () => () => ({ handleError }))
mockNuxtImport('useRoute', () => () => ({ params: { userId: '5' } }))

function post(id: number) {
  return { id, content: { slug: `s${id}`, title: `T${id}` }, tags: [], audit: {}, stats: {} }
}

const FollowStub = {
  emits: ['changed'],
  template: '<button data-testid="follow-stub" @click="$emit(\'changed\', false)" />',
}

async function mountPage() {
  const w = await mountSuspended(Page, {
    global: { stubs: { UserFollowButton: FollowStub, FavoriteToggleButton: true, PageHeader: true, PageLoading: true, DashboardEmptyState: true } },
  })
  await flushPromises()
  return w
}

describe('個人ブログ一覧の再取得（CMP-261008-1704）', () => {
  beforeEach(() => {
    getUserPosts.mockReset()
    handleError.mockReset()
  })

  it('操作後に記事一覧を取り直す', async () => {
    getUserPosts.mockResolvedValueOnce({ data: [post(1), post(2)] })
    const w = await mountPage()
    expect(w.text()).toContain('T2')
    getUserPosts.mockResolvedValueOnce({ data: [post(1)] })
    await w.find('[data-testid="follow-stub"]').trigger('click')
    await flushPromises()
    expect(getUserPosts).toHaveBeenCalledTimes(2)
    expect(w.text()).not.toContain('T2')
  })

  it('再取得に失敗したら、解除前の記事を残さずエラーを出す', async () => {
    getUserPosts.mockResolvedValueOnce({ data: [post(1), post(2)] })
    const w = await mountPage()
    getUserPosts.mockRejectedValueOnce(new Error('boom'))
    await w.find('[data-testid="follow-stub"]').trigger('click')
    await flushPromises()
    expect(w.text()).not.toContain('T1')
    expect(w.text()).not.toContain('T2')
    expect(handleError).toHaveBeenCalledTimes(1)
  })

  it('遅れて届いた古い応答で上書きしない', async () => {
    let slow: (v: unknown) => void = () => {}
    getUserPosts.mockImplementationOnce(() => new Promise((r) => { slow = r }))
    const w = await mountSuspended(Page, {
      global: { stubs: { UserFollowButton: FollowStub, FavoriteToggleButton: true, PageHeader: true, PageLoading: true, DashboardEmptyState: true } },
    })
    getUserPosts.mockResolvedValueOnce({ data: [post(1)] })
    await w.find('[data-testid="follow-stub"]').trigger('click')
    await flushPromises()
    slow({ data: [post(1), post(2)] })
    await flushPromises()
    expect(w.text()).not.toContain('T2')
  })
})
