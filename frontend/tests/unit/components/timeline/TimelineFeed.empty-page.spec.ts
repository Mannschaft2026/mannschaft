/**
 * F06.4.1 PR-4: 走査上限に達した BE の「空ページ＋hasNext=true＋負数の継続位置トークン」で FE が止まらない（API §6）。
 * cursor は不透明値として次の要求へそのまま渡す。
 */
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import TimelineFeed from '~/components/timeline/TimelineFeed.vue'
import type { TimelinePostResponse } from '~/types/timeline'

vi.setConfig({ testTimeout: 120000, hookTimeout: 120000 })

const getFeed = vi.fn()
const getMyTimeline = vi.fn()

mockNuxtImport('useTimelineApi', () => () => ({
  getFeed,
  getMyTimeline,
  getMutes: vi.fn().mockResolvedValue({ data: [] }),
  addBookmark: vi.fn(),
  removeBookmark: vi.fn(),
  pinPost: vi.fn(),
  deletePost: vi.fn(),
  repost: vi.fn(),
}))

function makePost(id: number): TimelinePostResponse {
  return {
    id,
    scope: { scopeType: 'TEAM', scopeId: '7', name: '一軍', slug: 'tigers' },
    author: { userId: 1, socialProfileId: null, postedAsType: null, postedAsId: null },
    content: { content: `投稿${id}`, parentId: null, repostOfId: null, status: 'PUBLISHED', scheduledAt: null, isPinned: false },
    stats: { repostCount: 0, reactionCount: 0, replyCount: 0, attachmentCount: 0, editCount: 0 },
    audit: { createdAt: '2026-08-19T10:00:00', updatedAt: '2026-08-19T10:00:00' },
    user: { id: 1, displayName: '太郎', avatarUrl: null },
    postedAs: null,
    isBookmarked: false,
    isEdited: false,
    isTruncated: false,
    mitayo: false,
    mitayoCount: 0,
    attachments: [],
    repostOf: null,
    poll: null,
  } as unknown as TimelinePostResponse
}

const emptyPage = (nextCursor: number) => ({ data: { pinned: [], posts: [] }, meta: { nextCursor, limit: 20, hasNext: true } })

describe('TimelineFeed — 走査上限の空ページ', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('空ページ＋hasNext の間は続きを読み、負の cursor をそのまま渡して、見える投稿に行き着く', async () => {
    getFeed
      .mockResolvedValueOnce(emptyPage(-4503599627370495))
      .mockResolvedValueOnce(emptyPage(-12345))
      .mockResolvedValueOnce({ data: { pinned: [], posts: [makePost(5)] }, meta: { nextCursor: null, limit: 20, hasNext: false } })
    const w = await mountSuspended(TimelineFeed, { props: { scopeType: 'TEAM', scopeId: '7' } })
    await flushPromises()
    expect(getFeed).toHaveBeenCalledTimes(3)
    expect(getFeed.mock.calls[1]![0]).toMatchObject({ cursor: -4503599627370495 })
    expect(getFeed.mock.calls[2]![0]).toMatchObject({ cursor: -12345 })
    expect(w.findAll('[data-testid="team-timeline-post"]')).toHaveLength(1)
  })

  it('続きがあるあいだは「まだ投稿がありません」を出さない', async () => {
    getFeed.mockResolvedValue(emptyPage(-1))
    const w = await mountSuspended(TimelineFeed, { props: { scopeType: 'TEAM', scopeId: '7' } })
    await flushPromises()
    expect(w.text()).not.toContain(useNuxtApp().$i18n.t('timelineDashboard.empty'))
  })

  it('空ページが上限まで続いたら自動継続を止め、「もっと読む」で続きを読める（無限ループしない）', async () => {
    getFeed.mockResolvedValue(emptyPage(-1))
    const w = await mountSuspended(TimelineFeed, { props: { scopeType: 'TEAM', scopeId: '7' } })
    await flushPromises()
    const calls = getFeed.mock.calls.length
    expect(calls).toBe(5)
    await flushPromises()
    expect(getFeed.mock.calls.length).toBe(calls)
    const button = w.find('[data-testid="timeline-load-more-button"]')
    expect(button.exists()).toBe(true)
    expect(button.text()).toContain(useNuxtApp().$i18n.t('timelineDashboard.loadMore'))
    getFeed.mockResolvedValueOnce({ data: { pinned: [], posts: [makePost(9)] }, meta: { nextCursor: null, limit: 20, hasNext: false } })
    await button.trigger('click')
    await flushPromises()
    expect(getFeed.mock.calls.length).toBe(calls + 1)
    expect(w.findAll('[data-testid="team-timeline-post"]')).toHaveLength(1)
  })

  it('個人集約フィード（myFeed）も同じく続きを読む', async () => {
    getMyTimeline
      .mockResolvedValueOnce(emptyPage(-7))
      .mockResolvedValueOnce({ data: { pinned: [], posts: [makePost(2)] }, meta: { nextCursor: null, limit: 20, hasNext: false } })
    await mountSuspended(TimelineFeed, { props: { myFeed: true } })
    await flushPromises()
    expect(getMyTimeline).toHaveBeenCalledTimes(2)
    expect(getMyTimeline.mock.calls[1]![0]).toBe(-7)
  })

  it('表示上限つき（ダッシュボード）で空ページが上限まで続いたら、空白にせず中断を示して再試行と一覧への導線を出す', async () => {
    getMyTimeline.mockResolvedValue(emptyPage(-1))
    const w = await mountSuspended(TimelineFeed, { props: { myFeed: true, limit: 10 } })
    await flushPromises()
    expect(getMyTimeline).toHaveBeenCalledTimes(5)
    expect(w.find('[data-testid="timeline-limited-interrupted"]').exists()).toBe(true)
    expect(w.find('[data-testid="timeline-limited-open-all"]').attributes('href')).toBe('/timeline')
    getMyTimeline.mockResolvedValueOnce({ data: { pinned: [], posts: [makePost(3)] }, meta: { nextCursor: null, limit: 10, hasNext: false } })
    await w.find('[data-testid="timeline-limited-retry"]').trigger('click')
    await flushPromises()
    expect(getMyTimeline).toHaveBeenCalledTimes(6)
    expect(w.find('[data-testid="timeline-limited-interrupted"]').exists()).toBe(false)
    expect(w.findAll('[data-testid="team-timeline-post"]')).toHaveLength(1)
  })

  it('表示上限つきで続きの取得が失敗したときも、中断を示して再試行を出す', async () => {
    getFeed
      .mockResolvedValueOnce(emptyPage(-3))
      .mockRejectedValueOnce(new Error('network'))
    const w = await mountSuspended(TimelineFeed, { props: { scopeType: 'TEAM', scopeId: '7', limit: 5 } })
    await flushPromises()
    expect(getFeed).toHaveBeenCalledTimes(2)
    expect(w.find('[data-testid="timeline-limited-interrupted"]').exists()).toBe(true)
    expect(w.find('[data-testid="timeline-limited-retry"]').exists()).toBe(true)
  })
})
