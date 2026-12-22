import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useFriendFeed } from './useFriendFeed'
import type { FriendFeedResponse } from '~/types/friendFeed'
import { useFriendForwardApi } from './useFriendForwardApi'

const { api, handleApiError } = vi.hoisted(() => ({ api: vi.fn(), handleApiError: vi.fn() }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))

/** 管理者フィードの取得・転送取消 API の契約を固定する。 */
describe('CMP-261014-2035 K1 フィード・転送取消の契約', () => {
  beforeEach(() => { api.mockReset(); handleApiError.mockReset() })
  it('cursor=10&limit=20で取得しnextCursorとhasNextを保存する', async () => {
    const meta = { nextCursor: 30, limit: 20, hasNext: true }
    api.mockResolvedValue({ data: [], meta })
    const feed = useFriendFeed('t')
    await feed.fetchFeed({ cursor: 10, limit: 20 })
    expect(api).toHaveBeenCalledExactlyOnceWith('/api/v1/teams/t/friend-feed?cursor=10&limit=20')
    expect(feed.meta.value).toEqual(meta)
    expect(feed.posts.value).toEqual([])
    expect(feed.failed.value).toBe(false)
    expect(feed.loading.value).toBe(false)
  })
  it('取得失敗は空成功へ置き換えずfailedと元のエラーを保持する', async () => {
    const failure = new Error('ネットワーク断')
    api.mockRejectedValue(failure)
    const feed = useFriendFeed('t')
    await feed.fetchFeed({ cursor: 10, limit: 20 })
    expect(feed.failed.value).toBe(true)
    expect(feed.error.value).toBe(failure)
    expect(feed.loading.value).toBe(false)
    expect(handleApiError).toHaveBeenCalledExactlyOnceWith(failure, 'friend-feed')
  })
  it('revokeForwardはforwardIdを指定した正確なURLへDELETEする', async () => {
    api.mockResolvedValue(undefined)
    await useFriendForwardApi().revokeForward('t', 7)
    expect(api).toHaveBeenCalledExactlyOnceWith('/api/v1/teams/t/friend-feed/forwards/7', { method: 'DELETE' })
  })
})

describe('CMP-261021-1329 転送状態の再取得との競合', () => {
  function page(forwardId: number): FriendFeedResponse {
    return {
      data: [{
        postId: 1,
        sourceTeam: { id: 9, name: 'Friend FC' },
        content: '投稿',
        receivedAt: '2026-10-01T00:00:00Z',
        forwardStatus: { isForwarded: true, forwardId, forwardedAt: null },
      }],
      meta: { nextCursor: null, limit: 20, hasNext: false },
    }
  }

  beforeEach(() => { api.mockReset(); handleApiError.mockReset() })

  it('転送成功で受け取った新しいIDを画面に残る古いIDより優先する', async () => {
    api.mockResolvedValueOnce(page(7))
    const feed = useFriendFeed('t')
    await feed.fetchFeed()

    feed.markAsForwarded(1, 8)

    expect(feed.posts.value[0]?.forwardStatus.forwardId).toBe(8)
  })

  it.each([[7, 8], [9, 9]])('同時再取得が返した転送ID %i を現在のID %i に整合する', async (serverId, expectedId) => {
    let complete!: (value: FriendFeedResponse) => void
    const delayed = new Promise<FriendFeedResponse>(resolve => { complete = resolve })
    api.mockResolvedValueOnce(page(7)).mockReturnValueOnce(delayed)
    const feed = useFriendFeed('t')
    await feed.fetchFeed()

    const refreshing = feed.fetchFeed()
    feed.markAsForwarded(1, 8)
    complete(page(serverId))
    await refreshing

    expect(feed.posts.value[0]?.forwardStatus.forwardId).toBe(expectedId)
  })
})
