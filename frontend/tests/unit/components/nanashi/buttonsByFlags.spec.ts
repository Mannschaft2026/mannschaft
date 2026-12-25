import { describe, it, expect, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import TimelinePostCard from '~/components/timeline/TimelinePostCard.vue'
import TimelinePostEdit from '~/components/timeline/TimelinePostEdit.vue'
import BulletinThreadDetail from '~/components/bulletin/BulletinThreadDetail.vue'
import ChatMessageList from '~/components/chat/message-panel/ChatMessageList.vue'
import ChatMessageBubble from '~/components/chat/ChatMessageBubble.vue'
import { mapBeMessage } from '~/composables/chat/chatMessageMapper'
import { anonymousText, makePost, makeBeMessage, anonymousBeMessage } from './fixtures'

/** CMP-261222-2300 AC6: ボタンは isMine / canEdit / canDelete（サーバー判定）で出し、ID を比べない。 */
const mocks = vi.hoisted(() => ({
  getThread: vi.fn(), getReplies: vi.fn(), listThreadAttachments: vi.fn(), markRead: vi.fn(),
}))
mockNuxtImport('useBulletinApi', () => () => mocks)
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 42 }, currentUser: { id: 42 }, isAuthenticated: false, loadFromStorage: vi.fn() }))

describe('タイムライン', () => {
  const menuLabels = async (post: ReturnType<typeof makePost>) => {
    const w = await mountSuspended(TimelinePostCard, { props: { post } })
    return w.find('[data-testid="team-timeline-post-menu"]').exists()
  }

  it('ID が自分でも canDelete=false なら削除メニューを出さない', async () => {
    expect(await menuLabels(makePost({
      author: { userId: 42, socialProfileId: null, postedAsType: 'USER', postedAsId: null }, canDelete: false,
    }))).toBe(false)
  })

  it('名無しで userId が無くても canDelete=true なら削除メニューを出す', async () => {
    expect(await menuLabels(makePost({ canDelete: true }))).toBe(true)
  })

  it('編集の入口は canEdit で出す', async () => {
    const shown = await mountSuspended(TimelinePostEdit, { props: { post: makePost({ isMine: true, canEdit: true }) } })
    expect(shown.find('[data-testid="timeline-post-edit"]').exists()).toBe(true)
    const hidden = await mountSuspended(TimelinePostEdit, {
      props: { post: makePost({ author: { userId: 42, socialProfileId: null, postedAsType: 'USER', postedAsId: null }, canEdit: false }) },
    })
    expect(hidden.find('[data-testid="timeline-post-edit"]').exists()).toBe(false)
  })
})

describe('掲示板の詳細', () => {
  const thread = (canDelete: boolean) => ({
    id: 1, categoryId: null, categoryName: null, categoryColor: null, scopeType: 'TEAM', scopeId: '1',
    author: { id: 42, displayName: '自分', avatarUrl: null, anonymous: false }, canDelete,
    title: '題', body: '本文', priority: 'INFO', readTrackingMode: 'NONE', isPinned: false, isLocked: false,
    isArchived: false, replyCount: 1, readCount: 0, isRead: true, reactionSummary: {}, myReactions: [],
    lastRepliedAt: null, createdAt: '2026-12-24T00:00:00', updatedAt: '2026-12-24T00:00:00',
  })
  const reply = {
    id: 9, threadId: 1, parentId: null, authorId: null,
    author: { id: null, displayName: null, avatarUrl: null, anonymous: true },
    body: '返信', depth: 0, isEdited: false, replyCount: 0, children: [],
    createdAt: '2026-12-24T00:00:00', updatedAt: '2026-12-24T00:00:00',
  }
  const attachment = (canDelete: boolean) => ({
    id: 3, originalFilename: 'a.txt', fileSize: 1, createdBy: canDelete ? null : 42, canDelete,
  })

  async function render(threadCanDelete: boolean, attachmentCanDelete: boolean) {
    mocks.getThread.mockResolvedValue({ data: thread(threadCanDelete) })
    mocks.getReplies.mockResolvedValue({ data: [reply] })
    mocks.listThreadAttachments.mockResolvedValue([attachment(attachmentCanDelete)])
    mocks.markRead.mockResolvedValue({})
    const w = await mountSuspended(BulletinThreadDetail, { props: { threadId: 1, canManage: false } })
    await flushPromises()
    return w
  }

  it('ID が自分でも canDelete=false ならスレッドと添付の削除を出さない', async () => {
    const w = await render(false, false)
    expect(w.find('.pi-trash').exists()).toBe(false)
  })

  it('canDelete=true ならスレッドと添付の削除を出し、名無しの返信者は文言になる', async () => {
    const w = await render(true, true)
    expect(w.findAll('.pi-trash')).toHaveLength(2)
    expect(w.find('[data-testid="bulletin-reply"]').text()).toContain(anonymousText())
  })
})

describe('チャット', () => {
  const list = (messages: ReturnType<typeof mapBeMessage>[]) => mountSuspended(ChatMessageList, {
    props: { messages, loading: false, hasMore: false, nextCursor: null },
  })

  it('本人かどうかは応答のフラグで決まる（送信者 ID とログイン中の ID は比べない）', async () => {
    const own = { id: 42, displayName: '自分', avatarUrl: null }
    const messages = [
      mapBeMessage({ ...anonymousBeMessage(1), isMine: true, canDelete: true }, 42),
      mapBeMessage(makeBeMessage(2, { senderId: 42, sender: own }), 42),
    ]
    expect(messages.map(m => m.isMine)).toEqual([true, false])
    const w = await list(messages)
    const keys: string[][] = []
    for (const bubble of w.findAllComponents(ChatMessageBubble)) {
      await bubble.find('[data-testid="chat-message"]').trigger('contextmenu')
      keys.push((bubble.findComponent({ name: 'ChatContextMenu' }).props('items') as { key: string }[]).map(i => i.key))
    }
    expect(keys.map(k => k.includes('delete'))).toEqual([true, false])
  })

  it('AC10: 名無しの発言どうしは1つにまとまらず、それぞれ名無しで出る', async () => {
    const w = await list([mapBeMessage(anonymousBeMessage(1), 42), mapBeMessage(anonymousBeMessage(2), 42)])
    const bubbles = w.findAll('[data-testid="chat-message"]')
    expect(bubbles).toHaveLength(2)
    for (const b of bubbles) expect(b.text()).toContain(anonymousText())
  })

  it('マッパーは名無しの送信者を ID なしで残す', () => {
    expect(mapBeMessage(anonymousBeMessage(1), 42).sender).toEqual({ id: null, displayName: '', avatarUrl: null, anonymous: true })
  })

  it('削除・編集の入口は canDelete / canEdit で出る', async () => {
    const keys = async (flags: { canEdit: boolean, canDelete: boolean }) => {
      const w = await mountSuspended(ChatMessageBubble, {
        props: { message: mapBeMessage(makeBeMessage(1, { isMine: true, ...flags }), 42) },
      })
      await w.find('[data-testid="chat-message"]').trigger('contextmenu')
      return (w.findComponent({ name: 'ChatContextMenu' }).props('items') as { key: string }[]).map(i => i.key)
    }
    expect(await keys({ canEdit: false, canDelete: false })).not.toEqual(expect.arrayContaining(['edit']))
    expect(await keys({ canEdit: false, canDelete: false })).not.toEqual(expect.arrayContaining(['delete']))
    expect(await keys({ canEdit: true, canDelete: true })).toEqual(expect.arrayContaining(['edit', 'delete']))
  })
})
