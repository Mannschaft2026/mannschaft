import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ScheduleCommentItem from '~/components/schedule/comments/ScheduleCommentItem.vue'
import ScheduleCommentSection from '~/components/schedule/comments/ScheduleCommentSection.vue'

/**
 * F03.16 予定コメントスレッド — ScheduleCommentSection.vue ユニットテスト。
 *
 * 検証観点（設計書 §9 の一部を FE 層で観測可能な粒度に落としたもの）:
 *   SCS-001: comments_enabled=false のとき、締切理由（closed）を表示し投稿フォームは出さない
 *   SCS-002: canPost=true のとき、投稿フォームが表示される
 *   SCS-003: トゥームストーン（isDeleted=true）は「削除されました」の枠のみ表示し、本文・投稿者を表示しない
 */

const mockGetMeta = vi.fn()
const mockListComments = vi.fn()
const mockDeleteComment = vi.fn()
const mockNotifyError = vi.fn()

mockNuxtImport('useI18n', () => () => ({
  t: (key: string, params?: Record<string, unknown>) =>
    params ? `${key}:${JSON.stringify(params)}` : key,
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: mockNotifyError, warn: vi.fn() }))
mockNuxtImport('useScheduleComments', () => () => ({
  listComments: mockListComments,
  getMeta: mockGetMeta,
  listReplies: vi.fn().mockResolvedValue({ data: [], meta: { total: 0, page: 0, size: 20, totalPages: 0 } }),
  mentionCandidates: vi.fn().mockResolvedValue({ data: [] }),
  createComment: vi.fn(),
  updateComment: vi.fn(),
  deleteComment: mockDeleteComment,
  updateSettings: vi.fn(),
}))

function commentsPage(data: unknown[]) {
  return { data, meta: { total: data.length, page: 0, size: 20, totalPages: 1 } }
}

beforeEach(() => {
  mockGetMeta.mockReset()
  mockListComments.mockReset()
  mockDeleteComment.mockReset()
  mockNotifyError.mockReset()
})

describe('ScheduleCommentSection.vue', () => {
  it('SCS-001: comments_enabled=false のとき締切理由を表示し投稿フォームは出さない', async () => {
    mockListComments.mockResolvedValue(commentsPage([]))
    mockGetMeta.mockResolvedValue({
      data: { scheduleId: 1, commentsEnabled: false, canPost: false, canPostReason: 'CLOSED' },
    })

    const wrapper = await mountSuspended(ScheduleCommentSection, {
      props: { scheduleId: 1 },
    })
    await new Promise((r) => setTimeout(r, 0))
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-testid="schedule-comment-cannot-post"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="schedule-comment-form"]').exists()).toBe(false)
  })

  it('SCS-002: canPost=true のとき投稿フォームが表示される', async () => {
    mockListComments.mockResolvedValue(commentsPage([]))
    mockGetMeta.mockResolvedValue({
      data: { scheduleId: 1, commentsEnabled: true, canPost: true },
    })

    const wrapper = await mountSuspended(ScheduleCommentSection, {
      props: { scheduleId: 1 },
    })
    await new Promise((r) => setTimeout(r, 0))
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-testid="schedule-comment-form"]').exists()).toBe(true)
  })

  it('SCS-003: トゥームストーンは本文・投稿者を出さず「削除されました」の枠のみ表示する', async () => {
    mockListComments.mockResolvedValue(
      commentsPage([
        {
          id: 'c1',
          scheduleId: 1,
          parentId: null,
          rootId: null,
          depth: 0,
          body: null,
          isEdited: false,
          isDeleted: true,
          replyCount: 1,
          author: null,
          canEdit: false,
          canDelete: false,
          createdAt: '2026-08-05T10:00:00',
          updatedAt: '2026-08-05T10:00:00',
          replies: [
            {
              id: 'c2',
              scheduleId: 1,
              parentId: 'c1',
              rootId: 'c1',
              depth: 1,
              body: '駅前で大丈夫です！',
              isEdited: false,
              isDeleted: false,
              replyCount: 0,
              author: { userId: 102, displayName: '鈴木 花子', avatarUrl: null },
              canEdit: false,
              canDelete: false,
              createdAt: '2026-08-05T10:05:00',
              updatedAt: '2026-08-05T10:05:00',
              replies: null,
            },
          ],
        },
      ]),
    )
    mockGetMeta.mockResolvedValue({
      data: { scheduleId: 1, commentsEnabled: true, canPost: true },
    })

    const wrapper = await mountSuspended(ScheduleCommentSection, {
      props: { scheduleId: 1 },
    })
    await new Promise((r) => setTimeout(r, 0))
    await wrapper.vm.$nextTick()

    const tombstone = wrapper.find('[data-testid="schedule-comment-item-c1"]')
    expect(tombstone.exists()).toBe(true)
    expect(tombstone.text()).toContain('schedule.comment.deleted')
    expect(tombstone.text()).not.toContain('退会')

    // 生存返信はそのまま表示される（親を消しても子の文脈は保つ・§5.3）
    expect(wrapper.text()).toContain('駅前で大丈夫です！')
  })
})

/**
 * 削除の連打（CMP-261230-0440 AC-11）。応答が遅い間に同じコメントの削除をもう一度受け付けると、
 * 2回目以降が 404 になり、削除できたのに失敗の通知が出る。
 */
describe('ScheduleCommentSection.vue の削除の連打', () => {
  function comment(id: string) {
    return {
      id, scheduleId: 1, parentId: null, rootId: null, depth: 0, body: `本文${id}`,
      isEdited: false, isDeleted: false, replyCount: 0,
      author: { userId: 101, displayName: '山田 太郎', avatarUrl: null },
      canEdit: false, canDelete: true,
      createdAt: '2026-08-05T10:00:00', updatedAt: '2026-08-05T10:00:00', replies: null,
    }
  }

  function deferred() {
    let resolve!: () => void
    const promise = new Promise<void>((done) => { resolve = done })
    return { promise, resolve }
  }

  const alreadyDeleted = () => Promise.reject(Object.assign(new Error('not found'), { statusCode: 404 }))

  async function mountSection() {
    mockListComments.mockResolvedValue(commentsPage([comment('c1'), comment('c2')]))
    mockGetMeta.mockResolvedValue({ data: { scheduleId: 1, commentsEnabled: true, canPost: true } })
    const wrapper = await mountSuspended(ScheduleCommentSection, { props: { scheduleId: 1 } })
    await flushPromises()
    // 無効化の描画より先にクリックが届く場合を見るため、子の delete を直接発火する。
    const press = (id: string) => {
      wrapper.findAllComponents(ScheduleCommentItem)
        .find(item => item.props('comment').id === id)!.vm.$emit('delete', id)
    }
    return { wrapper, press }
  }

  it('AC-11: 応答待ちの間に何度押しても DELETE は1回で、失敗の通知を出さない', async () => {
    const pending = deferred()
    mockDeleteComment.mockImplementationOnce(() => pending.promise).mockImplementation(alreadyDeleted)
    const { press } = await mountSection()
    for (let i = 0; i < 5; i++) press('c1')
    await flushPromises()
    pending.resolve()
    await flushPromises()

    expect(mockDeleteComment).toHaveBeenCalledTimes(1)
    expect(mockNotifyError).not.toHaveBeenCalled()
  })

  it('AC-11: 別のコメントの削除で一覧が読み直されても、応答待ちのコメントは受け付けない', async () => {
    const pending = deferred()
    mockDeleteComment.mockImplementationOnce(() => pending.promise).mockResolvedValueOnce(undefined)
      .mockImplementation(alreadyDeleted)
    const { press } = await mountSection()
    press('c1')
    await flushPromises()
    press('c2')
    await flushPromises()
    press('c1')
    await flushPromises()
    pending.resolve()
    await flushPromises()

    expect(mockDeleteComment).toHaveBeenCalledTimes(2)
    expect(mockNotifyError).not.toHaveBeenCalled()
  })

  it('AC-11: 処理中でも別のコメントは削除でき、処理中のコメントの削除ボタンは押せない', async () => {
    const pending = deferred()
    mockDeleteComment.mockImplementationOnce(() => pending.promise).mockResolvedValue(undefined)
    const { wrapper, press } = await mountSection()
    press('c1')
    await flushPromises()
    const trash = (id: string) => wrapper
      .find(`[data-testid="schedule-comment-item-${id}"] [aria-label="schedule.comment.delete"]`)
    expect(trash('c1').attributes('disabled')).toBeDefined()
    expect(trash('c2').attributes('disabled')).toBeUndefined()
    press('c2')
    await flushPromises()
    pending.resolve()
    await flushPromises()

    expect(mockDeleteComment).toHaveBeenCalledTimes(2)
  })

  it('AC-11: 削除に失敗したら、もう一度削除できる', async () => {
    mockDeleteComment.mockRejectedValueOnce(new Error('500')).mockResolvedValue(undefined)
    const { press } = await mountSection()
    press('c1')
    await flushPromises()
    press('c1')
    await flushPromises()

    expect(mockDeleteComment).toHaveBeenCalledTimes(2)
    expect(mockNotifyError).toHaveBeenCalledOnce()
  })
})
