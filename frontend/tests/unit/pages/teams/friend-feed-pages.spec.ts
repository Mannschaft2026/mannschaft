/**
 * CMP-261014-2034: フレンド管理者フィード／逆転送履歴ページの本文描画。
 *
 * pathPrefix:false 下でディレクトリ接頭辞付きの名前（FriendsFriendFeedPostList 等）を参照すると
 * Vue が解決できず本文が空白になる。実在コンポーネントを「スタブせずに」描画して検証する。
 * AC-1: friend-feed が FriendFeedPostList / FriendForwardModal を描画する
 * AC-2: friend-forward-exports が FriendForwardExportList を描画する
 * AC-3: 0件で空状態の文言、取得失敗でエラー表示（無言の空白にしない）
 */
import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import FriendFeedPage from '~/pages/teams/[slug]/friend-feed.vue'
import ForwardExportsPage from '~/pages/teams/[slug]/friend-forward-exports.vue'
import FriendFeedPostList from '~/components/friends/FriendFeedPostList.vue'
import FriendFeedPostCard from '~/components/friends/FriendFeedPostCard.vue'
import FriendForwardModal from '~/components/friends/FriendForwardModal.vue'
import FriendForwardExportList from '~/components/friends/FriendForwardExportList.vue'
import type { FriendFeedPost, FriendFeedResponse } from '~/types/friendFeed'

mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))

const apiMock = vi.fn()
const handleApiError = vi.fn()
const confirmAction = vi.fn<(options: { onAccept: () => void | Promise<void> }) => void>()

mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(true),
  can: () => true,
  loadPermissions: async () => {},
}))

const feedPost: FriendFeedPost = {
  postId: 1,
  sourceTeam: { id: 9, name: 'Friend FC' },
  content: 'フレンドからのお知らせ本文',
  receivedAt: '2026-10-01T00:00:00Z',
  forwardStatus: { isForwarded: false, forwardId: null, forwardedAt: null },
}

beforeEach(() => {
  apiMock.mockReset()
  handleApiError.mockReset()
  confirmAction.mockReset()
})

describe('friend-feed ページ', () => {
  it('AC-1: FriendFeedPostList と FriendForwardModal を解決して描画する', async () => {
    apiMock.mockResolvedValue({ data: [], meta: { nextCursor: null, limit: 20, hasNext: false } })
    const wrapper = await mountSuspended(FriendFeedPage, { route: '/teams/t1/friend-feed' })
    await flushPromises()
    expect(wrapper.findComponent(FriendFeedPostList).exists()).toBe(true)
    expect(wrapper.findComponent(FriendForwardModal).exists()).toBe(true)
  })

  it('AC-1: 投稿があれば投稿カードまで描画される', async () => {
    apiMock.mockResolvedValue({ data: [feedPost], meta: { nextCursor: null, limit: 20, hasNext: false } })
    const wrapper = await mountSuspended(FriendFeedPage, { route: '/teams/t1/friend-feed' })
    await flushPromises()
    expect(wrapper.findComponent(FriendFeedPostCard).exists()).toBe(true)
    expect(wrapper.text()).toContain('フレンドからのお知らせ本文')
  })

  it('AC-3: 0件のとき空状態の文言を出す', async () => {
    apiMock.mockResolvedValue({ data: [], meta: { nextCursor: null, limit: 20, hasNext: false } })
    const wrapper = await mountSuspended(FriendFeedPage, { route: '/teams/t1/friend-feed' })
    await flushPromises()
    const text = wrapper.text()
    expect(text).not.toContain('friend_feed.list.empty')
    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(true)
  })

  it('AC-3: 取得失敗時は DashboardErrorState を出し、再試行で再取得して投稿が出る', async () => {
    apiMock
      .mockRejectedValueOnce(new Error('boom'))
      .mockResolvedValueOnce({ data: [feedPost], meta: { nextCursor: null, limit: 20, hasNext: false } })
    const wrapper = await mountSuspended(FriendFeedPage, { route: '/teams/t1/friend-feed' })
    await flushPromises()
    const list = wrapper.findComponent(FriendFeedPostList)
    expect(handleApiError).toHaveBeenCalled()
    expect(list.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    expect(list.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(false)
    await list.find('[data-testid="friend-feed-error-retry"]').trigger('click')
    await flushPromises()
    expect(apiMock).toHaveBeenCalledTimes(2)
    expect(list.find('[data-testid="friend-feed-error"]').exists()).toBe(false)
    expect(list.findComponent(FriendFeedPostCard).exists()).toBe(true)
  })
})

describe('CMP-261021-1329 管理者フィードの続き読み込み・転送取消', () => {
  const nextPost = { ...feedPost, postId: 2, content: '次ページの投稿' }
  const forwardedPost = {
    ...feedPost,
    forwardStatus: { isForwarded: true, forwardId: 7, forwardedAt: '2026-10-01T01:00:00Z' },
  }

  function page(data: FriendFeedPost[], nextCursor: number | null = null): FriendFeedResponse {
    return { data, meta: { nextCursor, limit: 20, hasNext: nextCursor !== null } }
  }

  function deferred<T>() {
    let resolve!: (value: T) => void
    const response = new Promise<T>(done => { resolve = done })
    return { response, resolve }
  }

  async function mountFeed() {
    const wrapper = await mountSuspended(FriendFeedPage, { route: '/teams/t1/friend-feed' })
    await flushPromises()
    return wrapper
  }

  it('続きの取得を一度だけ行い、重複を除いた順番で追記して最終ページで入口を消す', async () => {
    const pending = deferred<FriendFeedResponse>()
    apiMock.mockResolvedValueOnce(page([feedPost], 10)).mockReturnValueOnce(pending.response)
    const wrapper = await mountFeed()
    const more = wrapper.get('[data-testid="friend-feed-load-more"]')

    const clicks = [more.trigger('click'), more.trigger('click')]
    await Promise.all(clicks)
    expect(apiMock).toHaveBeenCalledTimes(2)
    expect(apiMock.mock.calls[1]?.[0]).toMatch(/friend-feed\?cursor=10(?:&limit=20)?$/)
    pending.resolve(page([feedPost, nextPost]))
    await flushPromises()

    const cards = wrapper.findAllComponents(FriendFeedPostCard)
    expect(cards.map(card => card.props('post').id)).toEqual([1, 2])
    expect(wrapper.find('[data-testid="friend-feed-load-more"]').exists()).toBe(false)
  })

  it('続きの取得失敗で投稿を保持し、同じカーソルで再試行できる', async () => {
    apiMock
      .mockResolvedValueOnce(page([feedPost], 10))
      .mockRejectedValueOnce({ statusCode: 503 })
      .mockResolvedValueOnce(page([nextPost]))
    const wrapper = await mountFeed()

    await wrapper.get('[data-testid="friend-feed-load-more"]').trigger('click')
    await flushPromises()
    expect(wrapper.findAllComponents(FriendFeedPostCard)).toHaveLength(1)
    await wrapper.get('[data-testid="friend-feed-load-more-error-retry"]').trigger('click')
    await flushPromises()

    expect(apiMock.mock.calls[2]).toEqual(apiMock.mock.calls[1])
    expect(wrapper.findAllComponents(FriendFeedPostCard)).toHaveLength(2)
  })

  it.each([403, 404])('続きの取得が %i で拒否されたら投稿と続きの操作を隠す', async (statusCode) => {
    apiMock.mockResolvedValueOnce(page([feedPost], 10)).mockRejectedValueOnce({ statusCode })
    const wrapper = await mountFeed()

    await wrapper.get('[data-testid="friend-feed-load-more"]').trigger('click')
    await flushPromises()

    expect(wrapper.findAllComponents(FriendFeedPostCard)).toHaveLength(0)
    expect(wrapper.find('[data-testid="friend-feed-load-more"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(handleApiError).not.toHaveBeenCalled()
  })

  it('空または同じカーソルを返す続きのページから、同じ取得を繰り返さない', async () => {
    apiMock.mockResolvedValueOnce(page([feedPost], 10)).mockResolvedValueOnce(page([], 10))
    const wrapper = await mountFeed()

    await wrapper.get('[data-testid="friend-feed-load-more"]').trigger('click')
    await flushPromises()

    expect(wrapper.findAllComponents(FriendFeedPostCard)).toHaveLength(1)
    expect(wrapper.find('[data-testid="friend-feed-load-more"]').exists()).toBe(false)
  })

  it('確認前は取消を送らず、確定を連続で実行しても対象の転送だけを一度取り消す', async () => {
    const pending = deferred<undefined>()
    const other = {
      ...nextPost,
      forwardStatus: { ...forwardedPost.forwardStatus, forwardId: 9 },
    }
    apiMock.mockResolvedValueOnce(page([forwardedPost, other])).mockReturnValueOnce(pending.response)
    const wrapper = await mountFeed()
    const cancel = wrapper.findAll('[data-testid="friend-feed-revoke"]')[0]!

    await cancel.trigger('click')
    expect(apiMock).toHaveBeenCalledTimes(1)
    const accept = confirmAction.mock.lastCall![0].onAccept
    const attempts = [accept(), accept()]
    expect(apiMock).toHaveBeenCalledTimes(2)
    expect(apiMock.mock.calls[1]?.[0]).toMatch(/friend-feed\/forwards\/7$/)
    expect(apiMock.mock.calls[1]?.[1]).toEqual({ method: 'DELETE' })
    pending.resolve(undefined)
    await Promise.all(attempts)
    await flushPromises()

    expect(wrapper.findAllComponents(FriendFeedPostCard).map(card => card.props('post').isForwarded))
      .toEqual([false, true])
  })

  it('有効な転送IDがない投稿に取消を表示しない', async () => {
    const missingId = { ...feedPost, forwardStatus: { ...forwardedPost.forwardStatus, forwardId: null } }
    apiMock.mockResolvedValueOnce(page([missingId]))
    const wrapper = await mountFeed()

    expect(wrapper.find('[data-testid="friend-feed-revoke"]').exists()).toBe(false)
    expect(wrapper.getComponent(FriendFeedPostCard).props('post').isForwarded).toBe(true)
  })

  it('取消失敗を通知し、転送済みを維持して再試行できる', async () => {
    const failure = { statusCode: 503 }
    apiMock.mockResolvedValueOnce(page([forwardedPost])).mockRejectedValueOnce(failure).mockResolvedValueOnce(undefined)
    const wrapper = await mountFeed()

    await wrapper.get('[data-testid="friend-feed-revoke"]').trigger('click')
    await confirmAction.mock.lastCall![0].onAccept()
    await flushPromises()
    expect(handleApiError).toHaveBeenCalledWith(failure, 'friend-forward')
    expect(wrapper.getComponent(FriendFeedPostCard).props('post').isForwarded).toBe(true)
    await wrapper.get('[data-testid="friend-feed-revoke"]').trigger('click')
    await confirmAction.mock.lastCall![0].onAccept()

    expect(wrapper.getComponent(FriendFeedPostCard).props('post').isForwarded).toBe(false)
  })

  it('一覧を再取得した後、古い確認の確定では転送取消を送らない', async () => {
    const replacement = {
      ...forwardedPost,
      forwardStatus: { ...forwardedPost.forwardStatus, forwardId: 8 },
    }
    apiMock.mockResolvedValueOnce(page([forwardedPost])).mockResolvedValueOnce(page([replacement]))
    const wrapper = await mountFeed()
    await wrapper.get('[data-testid="friend-feed-revoke"]').trigger('click')
    const accept = confirmAction.mock.lastCall![0].onAccept

    wrapper.getComponent(FriendForwardModal).vm.$emit('alreadyForwarded')
    await flushPromises()
    await accept()

    expect(apiMock).toHaveBeenCalledTimes(2)
    expect(wrapper.getComponent(FriendFeedPostCard).props('post').isForwarded).toBe(true)
  })

  it('チーム画面を離れた後、古い確認の確定では転送取消を送らない', async () => {
    apiMock.mockResolvedValueOnce(page([forwardedPost]))
    const wrapper = await mountFeed()
    await wrapper.get('[data-testid="friend-feed-revoke"]').trigger('click')
    const accept = confirmAction.mock.lastCall![0].onAccept

    wrapper.unmount()
    await accept()

    expect(apiMock).toHaveBeenCalledTimes(1)
  })

  it('再取得が完了した後、旧い続き取得の応答で新しい一覧とカーソルを上書きしない', async () => {
    const previous = deferred<FriendFeedResponse>()
    const replacement = { ...feedPost, postId: 5, content: '再取得後の投稿' }
    apiMock.mockResolvedValueOnce(page([feedPost], 10))
      .mockReturnValueOnce(previous.response)
      .mockResolvedValueOnce(page([replacement], 5))
      .mockResolvedValueOnce(page([nextPost]))
    const wrapper = await mountFeed()
    await wrapper.get('[data-testid="friend-feed-load-more"]').trigger('click')

    wrapper.getComponent(FriendForwardModal).vm.$emit('alreadyForwarded')
    await flushPromises()
    previous.resolve(page([nextPost]))
    await flushPromises()

    expect(wrapper.findAllComponents(FriendFeedPostCard).map(card => card.props('post').id)).toEqual([5])
    await wrapper.get('[data-testid="friend-feed-load-more"]').trigger('click')
    expect(apiMock.mock.calls[3]?.[0]).toMatch(/friend-feed\?cursor=5(?:&limit=20)?$/)
  })

  it('取消中の再取得が旧転送を返しても、取消結果で対象カードを未転送にする', async () => {
    const cancellation = deferred<undefined>()
    const refresh = deferred<FriendFeedResponse>()
    apiMock.mockResolvedValueOnce(page([forwardedPost]))
      .mockReturnValueOnce(cancellation.response)
      .mockReturnValueOnce(refresh.response)
    const wrapper = await mountFeed()
    await wrapper.get('[data-testid="friend-feed-revoke"]').trigger('click')

    const accepted = confirmAction.mock.lastCall![0].onAccept()
    wrapper.getComponent(FriendForwardModal).vm.$emit('alreadyForwarded')
    cancellation.resolve(undefined)
    await accepted
    refresh.resolve(page([forwardedPost]))
    await flushPromises()

    expect(wrapper.getComponent(FriendFeedPostCard).props('post').isForwarded).toBe(false)
  })
})

describe('friend-forward-exports ページ', () => {
  const exportRows = [
    { forwardId: 1, sourcePostId: 101, forwardingTeamName: 'Friend FC', target: 'MEMBER', forwardedAt: '2026-10-01T00:00:00Z', isRevoked: false },
    { forwardId: 2, sourcePostId: 102, forwardingTeamName: 'Other FC', target: 'MEMBER_AND_SUPPORTER', forwardedAt: '2026-10-02T00:00:00Z', isRevoked: true },
  ]

  it('AC-2: FriendForwardExportList を解決し、履歴の各行（投稿ID・転送先・取消状態）を描画する', async () => {
    apiMock.mockResolvedValue({ data: exportRows, pagination: { totalElements: 2, totalPages: 1, hasNext: false } })
    const wrapper = await mountSuspended(ForwardExportsPage, { route: '/teams/t1/friend-forward-exports' })
    await flushPromises()
    const list = wrapper.findComponent(FriendForwardExportList)
    expect(list.exists()).toBe(true)
    const rows = list.findAll('tbody tr')
    expect(rows).toHaveLength(2)
    expect(rows[0]!.text()).toContain('#101')
    expect(rows[0]!.text()).toContain('Friend FC')
    expect(rows[1]!.text()).toContain('#102')
    expect(rows[1]!.text()).toContain('Other FC')
    // 取消済みの行だけに状態タグが出る
    expect(rows[0]!.find('.p-tag').exists()).toBe(false)
    expect(rows[1]!.find('.p-tag').exists()).toBe(true)
  })

  it('AC-3: 取得失敗時は DashboardErrorState の再試行で再取得し、成功すれば履歴が出る', async () => {
    apiMock
      .mockRejectedValueOnce(new Error('boom'))
      .mockResolvedValueOnce({ data: exportRows, pagination: { totalElements: 2, totalPages: 1, hasNext: false } })
    const wrapper = await mountSuspended(ForwardExportsPage, { route: '/teams/t1/friend-forward-exports' })
    await flushPromises()
    const list = wrapper.findComponent(FriendForwardExportList)
    expect(list.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    expect(apiMock).toHaveBeenCalledTimes(1)
    await list.find('[data-testid="forward-exports-error-retry"]').trigger('click')
    await flushPromises()
    expect(apiMock).toHaveBeenCalledTimes(2)
    expect(list.find('[data-testid="forward-exports-error"]').exists()).toBe(false)
    expect(list.findAll('tbody tr')).toHaveLength(2)
  })

  it('AC-3: 2ページ目の取得に失敗してもページ送り（前へ）は残り、前ページへ戻れる', async () => {
    const page = { totalElements: 40, totalPages: 2 }
    apiMock
      .mockResolvedValueOnce({ data: exportRows, pagination: { ...page, hasNext: true } })
      .mockRejectedValueOnce(new Error('boom'))
      .mockResolvedValueOnce({ data: exportRows, pagination: { ...page, hasNext: true } })
    const wrapper = await mountSuspended(ForwardExportsPage, { route: '/teams/t1/friend-forward-exports' })
    await flushPromises()
    const list = wrapper.findComponent(FriendForwardExportList)
    const buttons = () => list.findAll('.flex.gap-2 button')
    // 成功時は「40件中…」の範囲表示が出る
    expect(list.find('.mt-4 > span').text()).toContain('40')
    await buttons()[1]!.trigger('click')
    await flushPromises()
    expect(list.find('[data-testid="forward-exports-error"]').exists()).toBe(true)
    // 失敗時は古い件数・範囲の表示を隠す
    expect(list.find('.mt-4 > span').text()).toBe('')
    expect(buttons()).toHaveLength(2)
    expect(buttons()[0]!.attributes('disabled')).toBeUndefined()
    expect(buttons()[1]!.attributes('disabled')).toBeDefined()
    await buttons()[0]!.trigger('click')
    await flushPromises()
    expect(list.find('[data-testid="forward-exports-error"]').exists()).toBe(false)
    expect(list.findAll('tbody tr')).toHaveLength(2)
  })

  it('AC-3: 0件のとき空状態の文言を出す', async () => {
    apiMock.mockResolvedValue({ data: [], pagination: { totalElements: 0, totalPages: 0, hasNext: false } })
    const wrapper = await mountSuspended(ForwardExportsPage, { route: '/teams/t1/friend-forward-exports' })
    await flushPromises()
    expect(wrapper.findComponent(FriendForwardExportList).findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(true)
  })

  it('AC-3: 取得失敗時は一覧内に DashboardErrorState を表示する（空状態に偽装しない）', async () => {
    apiMock.mockRejectedValue(new Error('boom'))
    const wrapper = await mountSuspended(ForwardExportsPage, { route: '/teams/t1/friend-forward-exports' })
    await flushPromises()
    const list = wrapper.findComponent(FriendForwardExportList)
    expect(handleApiError).toHaveBeenCalled()
    expect(list.find('[data-testid="forward-exports-error"]').exists()).toBe(true)
    expect(list.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(false)
  })
})
