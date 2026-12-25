import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import TimelinePostCard from '~/components/timeline/TimelinePostCard.vue'
import TimelinePostEdit from '~/components/timeline/TimelinePostEdit.vue'
import BulletinThreadDetail from '~/components/bulletin/BulletinThreadDetail.vue'
import ChatMessageBubble from '~/components/chat/ChatMessageBubble.vue'
import ScheduleCommentItem from '~/components/schedule/comments/ScheduleCommentItem.vue'
import { mapBeMessage } from '~/composables/chat/chatMessageMapper'
import { toScheduleCommentResponse } from '~/types/scheduleComment'
import { ownershipFlag } from '~/utils/ownershipFlag'
import { anonymousText, makePost, makeBeMessage, makeComment } from './fixtures'

/**
 * CMP-261222-2300: 印（isMine / canEdit / canDelete）を返さない面では従来の判定に戻し、
 * 返す面では印を正とする。
 */
const ME = 42
const OTHER = 43

const mocks = vi.hoisted(() => ({
  getThread: vi.fn(), getReplies: vi.fn(), listThreadAttachments: vi.fn(), markRead: vi.fn(),
  loadPermissions: vi.fn(async () => ({ ok: true as const })),
  roleName: { value: 'MEMBER' as string | null },
}))
mockNuxtImport('useBulletinApi', () => () => mocks)
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 42 }, currentUser: { id: 42 }, isAuthenticated: false, loadFromStorage: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: mocks.roleName, can: () => false, loadPermissions: mocks.loadPermissions,
}))

beforeEach(() => {
  mocks.loadPermissions.mockClear()
  mocks.roleName.value = 'MEMBER'
})

const noFlags = { isMine: undefined, canEdit: undefined, canDelete: undefined }
const authoredBy = (userId: number) => ({ userId, socialProfileId: null, postedAsType: 'USER' as const, postedAsId: null })

describe('ownershipFlag', () => {
  it('印があれば印、無ければ従来判定', () => {
    expect(ownershipFlag(true, () => false)).toBe(true)
    expect(ownershipFlag(false, () => true)).toBe(false)
    expect(ownershipFlag(undefined, () => true)).toBe(true)
    expect(ownershipFlag(undefined, () => false)).toBe(false)
  })
})

describe('タイムライン', () => {
  const hasMenu = async (post: ReturnType<typeof makePost>) =>
    (await mountSuspended(TimelinePostCard, { props: { post } })).find('[data-testid="team-timeline-post-menu"]').exists()

  it.each([[ME, true], [OTHER, false]])('印が無ければ投稿者 %i で削除メニュー=%s', async (userId, shown) => {
    expect(await hasMenu(makePost({ ...noFlags, author: authoredBy(userId) }))).toBe(shown)
  })

  it.each([[ME, true], [OTHER, false]])('印が無い投稿は権限APIを引き、投稿者 %i で編集入口=%s', async (userId, shown) => {
    const w = await mountSuspended(TimelinePostEdit, { props: { post: makePost({ ...noFlags, author: authoredBy(userId) }) } })
    await flushPromises()
    expect(w.find('[data-testid="timeline-post-edit"]').exists()).toBe(shown)
    expect(mocks.loadPermissions).toHaveBeenCalledTimes(shown ? 1 : 0)
  })

  it('印が無い本人投稿でも在籍していなければ編集入口を出さない', async () => {
    mocks.roleName.value = 'GUEST'
    const w = await mountSuspended(TimelinePostEdit, { props: { post: makePost({ ...noFlags, author: authoredBy(ME) }) } })
    await flushPromises()
    expect(w.find('[data-testid="timeline-post-edit"]').exists()).toBe(false)
  })

  it.each([true, false])('印 canEdit=%s があれば権限APIを呼ばずに従う', async (canEdit) => {
    const w = await mountSuspended(TimelinePostEdit, { props: { post: makePost({ author: authoredBy(canEdit ? OTHER : ME), canEdit }) } })
    await flushPromises()
    expect(w.find('[data-testid="timeline-post-edit"]').exists()).toBe(canEdit)
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
  })
})

describe('掲示板の詳細', () => {
  async function trashCount(options: {
    scopeType: string, authorId: number, canManage?: boolean, canDelete?: boolean, attachment?: { createdBy: number, canDelete?: boolean }
  }) {
    mocks.getThread.mockResolvedValue({ data: {
      id: 1, categoryId: null, scopeType: options.scopeType, scopeId: '1',
      author: { id: options.authorId, displayName: '投稿者', avatarUrl: null }, canDelete: options.canDelete,
      title: '題', body: '本文', priority: 'INFO', readTrackingMode: 'NONE', isPinned: false, isLocked: false,
      isArchived: false, replyCount: 0, readCount: 0, isRead: true, reactionSummary: {}, myReactions: [],
      createdAt: '2026-12-24T00:00:00', updatedAt: '2026-12-24T00:00:00',
    } })
    mocks.getReplies.mockResolvedValue({ data: [] })
    mocks.listThreadAttachments.mockResolvedValue(
      options.attachment ? [{ id: 3, originalFilename: 'a.txt', fileSize: 1, ...options.attachment }] : [])
    mocks.markRead.mockResolvedValue({})
    const w = await mountSuspended(BulletinThreadDetail, { props: { threadId: 1, canManage: options.canManage ?? false } })
    await flushPromises()
    return w.findAll('.pi-trash').length
  }

  it('印が無い TEAM は本人のスレッドと添付の削除を出し、他人には出さない', async () => {
    expect(await trashCount({ scopeType: 'TEAM', authorId: ME, attachment: { createdBy: ME } })).toBe(2)
    expect(await trashCount({ scopeType: 'TEAM', authorId: OTHER, attachment: { createdBy: OTHER } })).toBe(0)
  })

  it('印が無い村は従来どおり、スレッド削除は canManage だけ・添付は本人に出す', async () => {
    expect(await trashCount({ scopeType: 'VILLAGE', authorId: ME, attachment: { createdBy: ME } })).toBe(1)
  })

  it.each(['VILLAGE', 'TOURNAMENT', 'PERSONAL'])('%s は canDelete=false でもモデレーターに削除を出す', async (scopeType) => {
    expect(await trashCount({
      scopeType, authorId: OTHER, canManage: true, canDelete: false, attachment: { createdBy: OTHER, canDelete: false },
    })).toBe(2)
  })

  it('印があれば ID より印を正とする', async () => {
    expect(await trashCount({ scopeType: 'TEAM', authorId: ME, canDelete: false, attachment: { createdBy: ME, canDelete: false } })).toBe(0)
    expect(await trashCount({ scopeType: 'VILLAGE', authorId: OTHER, canDelete: true, attachment: { createdBy: OTHER, canDelete: true } })).toBe(2)
  })
})

describe('チャット', () => {
  async function menuKeys(senderId: number, flags: { canEdit?: boolean, canDelete?: boolean }, canDelete = false) {
    const message = mapBeMessage(makeBeMessage(1, {
      ...noFlags, ...flags, senderId, sender: { id: senderId, displayName: '送り手', avatarUrl: null },
    }), ME)
    const w = await mountSuspended(ChatMessageBubble, { props: { message, canDelete } })
    await w.find('[data-testid="chat-message"]').trigger('contextmenu')
    return (w.findComponent({ name: 'ChatContextMenu' }).props('items') as { key: string }[])
      .map(i => i.key).filter(k => k === 'edit' || k === 'delete')
  }

  it('マッパーは印の無い応答を false にしない', () => {
    const message = mapBeMessage(makeBeMessage(1, noFlags), ME)
    expect([message.isMine, message.canEdit, message.canDelete]).toEqual([undefined, undefined, undefined])
  })

  it('印が無ければ本人にだけ編集・削除を出す', async () => {
    expect(await menuKeys(ME, {})).toEqual(['edit', 'delete'])
    expect(await menuKeys(OTHER, {})).toEqual([])
  })

  it('印が無い面（DM・村ロビー等）では、管理者フラグで他人の発言を削除できる', async () => {
    expect(await menuKeys(OTHER, {}, true)).toEqual(['delete'])
  })

  it('サーバーが行の canDelete=false を明示したら、親の管理者フラグで上書きしない（印を正とする）', async () => {
    expect(await menuKeys(OTHER, { canEdit: false, canDelete: false }, true)).toEqual([])
  })

  it('印があれば ID より印を正とする', async () => {
    expect(await menuKeys(ME, { canEdit: false, canDelete: false })).toEqual([])
    expect(await menuKeys(OTHER, { canEdit: true, canDelete: true })).toEqual(['edit', 'delete'])
  })
})

describe('予定コメント', () => {
  it('author が null のコメントは名無しさんと表示する', async () => {
    const comment = toScheduleCommentResponse({ id: 'c1', scheduleId: 1, body: '本文', author: undefined })
    expect(comment.author).toBeNull()
    const w = await mountSuspended(ScheduleCommentItem, { props: { comment: makeComment({ author: null }), canReply: false, editing: false, editSubmitting: false } })
    expect(w.text()).toContain(anonymousText())
  })
})
