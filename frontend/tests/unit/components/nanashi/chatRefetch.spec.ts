import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { ref } from 'vue'
import { useEventBus } from '@vueuse/core'
import ChatMessagePanel from '~/components/chat/ChatMessagePanel.vue'
import ChatMessageList from '~/components/chat/message-panel/ChatMessageList.vue'
import { mapBeMessage } from '~/composables/chat/chatMessageMapper'
import type { ChatChannelResponse, ChatMessageResponse } from '~/types/chat'
import { makeBeMessage, anonymousBeMessage } from './fixtures'

/**
 * CMP-261222-2300 AC15 / N10 / AC16 / AC20: 新規・更新の通知は単件取得で取り直す。削除・リアクションは取り直さない。
 */
const api = vi.hoisted(() => ({
  getMessage: vi.fn(), getMessages: vi.fn(), addReaction: vi.fn(), removeReaction: vi.fn(),
}))
mockNuxtImport('useChatApi', () => () => ({
  getMessages: api.getMessages,
  getMessage: api.getMessage,
  addReaction: api.addReaction,
  removeReaction: api.removeReaction,
  sendTyping: vi.fn(),
  getActiveThreads: vi.fn().mockResolvedValue({ data: [], meta: { nextCursor: null, hasMore: false } }),
  subscribeChannel: vi.fn(),
  unsubscribeChannel: vi.fn(),
  wsConnectionFailed: ref(false),
  wsUnauthenticated: ref(false),
  isChannelDenied: () => false,
  isChannelClosed: () => false,
}))
mockNuxtImport('useChatChannelEventListener', () => () => undefined)
const readSync = vi.hoisted(() => ({ markChannelRead: vi.fn() }))
vi.mock('~/composables/chat/useChatReadSync', () => ({
  useChatReadSync: () => ({ markChannelRead: readSync.markChannelRead, onChannelRead: () => () => undefined }),
}))
vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({ user: { id: 42 }, isAuthenticated: false, loadFromStorage: vi.fn() }),
}))

const CHANNEL = {
  id: 77,
  identity: { channelType: 'TEAM_PUBLIC', teamId: 1, organizationId: null },
  meta: { name: 'room', iconKey: null, description: null },
  settings: { isPrivate: false, isInquiryChannel: false, isArchived: false, version: 1 },
  lastMessage: { lastMessageAt: null, lastMessagePreview: null },
  source: { sourceType: null, sourceId: null },
  audit: { createdBy: 42, createdAt: null, updatedAt: null },
  memberCount: 2, dmPartner: null, derivedName: null,
  viewer: { unreadCount: 0, isMuted: false, isPinned: false, category: null, role: 'MEMBER' },
} as ChatChannelResponse

const bus = () => useEventBus<{ type: string, data: unknown, fromRest?: boolean }>('chat:ws:event')
let wrapper: VueWrapper | undefined

async function mountPanel(initial: ChatMessageResponse[] = []) {
  api.getMessages.mockResolvedValue({ data: initial, meta: { nextCursor: null, hasMore: false } })
  wrapper = await mountSuspended(ChatMessagePanel, { props: { channel: CHANNEL }, shallow: true })
  await flushPromises()
  return wrapper
}
const rows = () => wrapper!.findComponent(ChatMessageList).props('messages') as ChatMessageResponse[]
async function emit(type: string, data: unknown) {
  bus().emit({ type, data })
  await flushPromises()
}

beforeEach(() => {
  api.getMessage.mockReset()
  api.getMessages.mockReset()
  api.addReaction.mockReset()
  api.addReaction.mockResolvedValue(undefined)
  api.removeReaction.mockReset()
  api.removeReaction.mockResolvedValue(undefined)
  readSync.markChannelRead.mockReset()
  readSync.markChannelRead.mockResolvedValue(undefined)
})
afterEach(() => wrapper?.unmount())

describe('チャットの受信', () => {
  it('MESSAGE_CREATED は単件取得1回で、取り直した内容（閲覧者のフラグ）を出す', async () => {
    await mountPanel()
    api.getMessage.mockResolvedValue({ data: mapBeMessage(makeBeMessage(5, { canDelete: true }), 42) })
    await emit('MESSAGE_CREATED', { id: 5, channelId: 77 })
    expect(api.getMessage).toHaveBeenCalledTimes(1)
    expect(api.getMessage).toHaveBeenCalledWith(77, 5)
    expect(rows().map(m => [m.id, m.canDelete])).toEqual([[5, true]])
  })

  it('MESSAGE_UPDATED は単件取得1回で置き換える', async () => {
    await mountPanel([mapBeMessage(makeBeMessage(5), 42)])
    api.getMessage.mockResolvedValue({ data: mapBeMessage(anonymousBeMessage(5), 42) })
    await emit('MESSAGE_UPDATED', { id: 5, channelId: 77 })
    expect(api.getMessage).toHaveBeenCalledTimes(1)
    expect(rows()[0]!.sender?.anonymous).toBe(true)
  })

  it('MESSAGE_DELETED と REACTION_UPDATED は取り直さず、削除行はフラグも消える', async () => {
    await mountPanel([mapBeMessage(makeBeMessage(5, { isMine: true, canEdit: true, canDelete: true }), 42)])
    await emit('REACTION_UPDATED', { messageId: 5, reactions: [] })
    await emit('MESSAGE_DELETED', { id: 5 })
    expect(api.getMessage).not.toHaveBeenCalled()
    expect(rows()[0]).toMatchObject({ isDeleted: true, body: null, sender: null, isMine: false, canEdit: false, canDelete: false })
  })

  it('切断中の取りこぼし（REST で取った行）は取り直さない', async () => {
    await mountPanel()
    bus().emit({ type: 'MESSAGE_CREATED', data: makeBeMessage(6), fromRest: true })
    await flushPromises()
    expect(api.getMessage).not.toHaveBeenCalled()
    expect(rows().map(m => m.id)).toEqual([6])
  })

  it('AC16: 取得が 5xx・ネットワークで失敗したら、通知の内容は使わず再読込の行を出す', async () => {
    await mountPanel()
    api.getMessage.mockRejectedValue({ statusCode: 500 })
    await emit('MESSAGE_CREATED', makeBeMessage(8))
    expect(rows()).toHaveLength(1)
    expect(rows()[0]).toMatchObject({ id: 8, loadFailed: true, sender: null, body: null })
  })

  it('404（送信前・削除済み）は行を作らない', async () => {
    await mountPanel()
    api.getMessage.mockRejectedValue({ statusCode: 404 })
    await emit('MESSAGE_CREATED', { id: 9, channelId: 77 })
    expect(rows()).toHaveLength(0)
  })

  it('取得中に削除の通知が来たら、後から届いた取得結果で復活させない', async () => {
    await mountPanel()
    let resolve: (v: { data: ChatMessageResponse }) => void = () => {}
    api.getMessage.mockReturnValue(new Promise((r) => { resolve = r }))
    await emit('MESSAGE_CREATED', { id: 10, channelId: 77 })
    await emit('MESSAGE_DELETED', { id: 10 })
    resolve({ data: mapBeMessage(makeBeMessage(10), 42) })
    await flushPromises()
    expect(rows()).toHaveLength(0)
  })

  it('P2-5: 更新の取得中に届いたリアクションを、後から返った取得結果の古い値で上書きしない', async () => {
    await mountPanel([mapBeMessage(makeBeMessage(12), 42)])
    let resolve: (v: { data: ChatMessageResponse }) => void = () => {}
    api.getMessage.mockReturnValue(new Promise((r) => { resolve = r }))
    await emit('MESSAGE_UPDATED', { id: 12, channelId: 77 })
    await emit('REACTION_UPDATED', { messageId: 12, reactions: [{ emoji: '👍', userId: 42 }, { emoji: '👍', userId: 7 }] })
    // 取得結果はリアクション前の状態（0 件）
    resolve({ data: mapBeMessage(makeBeMessage(12), 42) })
    await flushPromises()
    expect(rows()[0]).toMatchObject({ id: 12, reactionCount: 2, reactionSummary: { '👍': 2 }, myReactions: ['👍'] })
  })

  it('P2-5: 新規の取得中に届いたリアクションを捨てず、取得結果を出すときに当てる', async () => {
    await mountPanel()
    let resolve: (v: { data: ChatMessageResponse }) => void = () => {}
    api.getMessage.mockReturnValue(new Promise((r) => { resolve = r }))
    await emit('MESSAGE_CREATED', { id: 13, channelId: 77 })
    await emit('REACTION_UPDATED', { messageId: 13, reactions: [{ emoji: '🎉', userId: 7 }] })
    resolve({ data: mapBeMessage(makeBeMessage(13), 42) })
    await flushPromises()
    expect(rows()).toHaveLength(1)
    expect(rows()[0]).toMatchObject({ id: 13, reactionCount: 1, reactionSummary: { '🎉': 1 }, myReactions: [] })
  })

  it('P2-5: リアクションの後に始めた取得の結果は、保留分で上書きしない（新しい取得が正）', async () => {
    await mountPanel([mapBeMessage(makeBeMessage(14), 42)])
    let first: (v: { data: ChatMessageResponse }) => void = () => {}
    let second: (v: { data: ChatMessageResponse }) => void = () => {}
    api.getMessage
      .mockReturnValueOnce(new Promise((r) => { first = r }))
      .mockReturnValueOnce(new Promise((r) => { second = r }))
    await emit('MESSAGE_UPDATED', { id: 14, channelId: 77 })
    await emit('REACTION_UPDATED', { messageId: 14, reactions: [{ emoji: '👍', userId: 7 }] })
    await emit('MESSAGE_UPDATED', { id: 14, channelId: 77 })
    // 2 回目の取得はリアクションの取り消し後の状態（0 件）を返す
    second({ data: mapBeMessage(makeBeMessage(14), 42) })
    await flushPromises()
    first({ data: mapBeMessage(makeBeMessage(14), 42) })
    await flushPromises()
    expect(rows()[0]).toMatchObject({ id: 14, reactionCount: 0 })
  })

  it('P2-3: A→B→A と戻った後、A で最初に始めた古い取得の結果は使わず、戻った後の取得中に届いたリアクションを失わない', async () => {
    await mountPanel([mapBeMessage(makeBeMessage(15), 42)])
    let stale: (v: { data: ChatMessageResponse }) => void = () => {}
    let fresh: (v: { data: ChatMessageResponse }) => void = () => {}
    api.getMessage
      .mockReturnValueOnce(new Promise((r) => { stale = r }))
      .mockReturnValueOnce(new Promise((r) => { fresh = r }))
    // A（77）で X（15）の取得を始める
    await emit('MESSAGE_UPDATED', { id: 15, channelId: 77 })
    // B（88）へ移って A へ戻る（同じコンポーネントのまま channel だけ変わる）
    api.getMessages.mockResolvedValue({ data: [mapBeMessage(makeBeMessage(15), 42)], meta: { nextCursor: null, hasMore: false } })
    await wrapper!.setProps({ channel: { ...CHANNEL, id: 88 } })
    await flushPromises()
    await wrapper!.setProps({ channel: CHANNEL })
    await flushPromises()
    // 戻った A で X の新しい取得を始め、その最中にリアクションが届く
    await emit('MESSAGE_UPDATED', { id: 15, channelId: 77 })
    await emit('REACTION_UPDATED', { messageId: 15, reactions: [{ emoji: '👍', userId: 42 }, { emoji: '👍', userId: 7 }] })
    // 最初の（古い）取得が先に返る。保留中のリアクションを消費してはならない
    stale({ data: mapBeMessage(makeBeMessage(15), 42) })
    await flushPromises()
    // 戻った後の取得（リアクション前の状態）が返る。保留分を当てて最新のリアクションを保つ
    fresh({ data: mapBeMessage(makeBeMessage(15), 42) })
    await flushPromises()
    expect(api.getMessage).toHaveBeenCalledTimes(2)
    expect(rows()[0]).toMatchObject({ id: 15, reactionCount: 2, reactionSummary: { '👍': 2 }, myReactions: ['👍'] })
  })

  it('P2-2: A の一覧取得が B へ移った後に返っても、B の一覧・カーソル・既読を書き換えない', async () => {
    type Page = { data: ChatMessageResponse[], meta: { nextCursor: string | null, hasMore: boolean } }
    let lateA: (v: Page) => void = () => {}
    api.getMessages.mockReturnValueOnce(new Promise((r) => { lateA = r }))
    wrapper = await mountSuspended(ChatMessagePanel, { props: { channel: CHANNEL }, shallow: true })
    await flushPromises()
    // B（88）へ移る。B の一覧はすぐ返る
    api.getMessages.mockResolvedValueOnce({
      data: [mapBeMessage(makeBeMessage(30, { channelId: 88 }), 42)], meta: { nextCursor: null, hasMore: false },
    })
    await wrapper.setProps({ channel: { ...CHANNEL, id: 88 } })
    await flushPromises()
    expect(readSync.markChannelRead).toHaveBeenCalledTimes(1)
    // A の古い一覧が遅れて返る
    lateA({ data: [mapBeMessage(makeBeMessage(19), 42)], meta: { nextCursor: 'cursorA', hasMore: true } })
    await flushPromises()
    expect(rows().map(m => m.id)).toEqual([30])
    const list = wrapper.findComponent(ChatMessageList)
    expect(list.props('hasMore')).toBe(false)
    expect(list.props('nextCursor')).toBeNull()
    expect(readSync.markChannelRead).toHaveBeenCalledTimes(1)
    expect(readSync.markChannelRead).toHaveBeenCalledWith(88)
  })

  it('P2-2: A→B→A と戻った後、最初の A の一覧が遅れて返っても、戻った後の一覧と受信の反映を上書きしない', async () => {
    type Page = { data: ChatMessageResponse[], meta: { nextCursor: string | null, hasMore: boolean } }
    let lateA: (v: Page) => void = () => {}
    api.getMessages.mockReturnValueOnce(new Promise((r) => { lateA = r }))
    wrapper = await mountSuspended(ChatMessagePanel, { props: { channel: CHANNEL }, shallow: true })
    await flushPromises()
    api.getMessages
      .mockResolvedValueOnce({ data: [], meta: { nextCursor: null, hasMore: false } })
      .mockResolvedValueOnce({ data: [mapBeMessage(makeBeMessage(20), 42)], meta: { nextCursor: null, hasMore: false } })
    await wrapper.setProps({ channel: { ...CHANNEL, id: 88 } })
    await flushPromises()
    await wrapper.setProps({ channel: CHANNEL })
    await flushPromises()
    // 戻った A で新着を受けて一覧に足す
    api.getMessage.mockResolvedValue({ data: mapBeMessage(makeBeMessage(21), 42) })
    await emit('MESSAGE_CREATED', { id: 21, channelId: 77 })
    expect(rows().map(m => m.id)).toEqual([20, 21])
    const readsBefore = readSync.markChannelRead.mock.calls.length
    // 最初の A の一覧（古い）が遅れて返る
    lateA({ data: [mapBeMessage(makeBeMessage(19), 42)], meta: { nextCursor: 'old', hasMore: true } })
    await flushPromises()
    expect(rows().map(m => m.id)).toEqual([20, 21])
    expect(wrapper.findComponent(ChatMessageList).props('hasMore')).toBe(false)
    expect(readSync.markChannelRead.mock.calls.length).toBe(readsBefore)
  })

  it('P2-2（4回目）: 名無しの対象の本人は、リアクションの追加→配信→再取得→取り消しができる', async () => {
    await mountPanel([mapBeMessage(makeBeMessage(40), 42)])
    const list = () => wrapper!.findComponent(ChatMessageList)
    list().vm.$emit('reaction', 40, '👍')
    await flushPromises()
    expect(api.addReaction).toHaveBeenCalledWith(40, '👍')
    // 自分のリアクションの配信（名無しなので userId は null）
    await emit('REACTION_UPDATED', { messageId: 40, reactions: [{ id: 1, messageId: 40, userId: null, emoji: '👍', createdAt: '' }] })
    expect(rows()[0]!.myReactions).toEqual(['👍'])
    // 再取得（REST は閲覧者本人の分を myReactions で返す）
    api.getMessage.mockResolvedValue({ data: mapBeMessage(makeBeMessage(40, {
      engagement: { replyCount: 0, reactionCount: 1, isPinned: false, attachments: [],
        reactions: [{ id: 1, messageId: 40, userId: null, emoji: '👍', createdAt: '' }] },
      myReactions: ['👍'],
    }), 42) })
    await emit('MESSAGE_UPDATED', { id: 40, channelId: 77 })
    expect(rows()[0]!.myReactions).toEqual(['👍'])
    // 取り消し（追加 API は呼ばない）
    list().vm.$emit('reaction', 40, '👍')
    await flushPromises()
    expect(api.removeReaction).toHaveBeenCalledWith(40, '👍')
    expect(api.addReaction).toHaveBeenCalledTimes(1)
    expect(rows()[0]!.myReactions).toEqual([])
  })

  it('P2-2（4回目）: 第三者のリアクションの再配信の後も、名無しの対象の本人は自分のリアクションを取り消せる', async () => {
    await mountPanel([mapBeMessage(makeBeMessage(41, {
      engagement: { replyCount: 0, reactionCount: 1, isPinned: false, attachments: [],
        reactions: [{ id: 1, messageId: 41, userId: null, emoji: '👍', createdAt: '' }] },
      myReactions: ['👍'],
    }), 42)])
    await emit('REACTION_UPDATED', { messageId: 41, reactions: [
      { id: 1, messageId: 41, userId: null, emoji: '👍', createdAt: '' },
      { id: 2, messageId: 41, userId: 7, emoji: '🎉', createdAt: '' },
    ] })
    expect(rows()[0]).toMatchObject({ reactionSummary: { '👍': 1, '🎉': 1 }, reactionCount: 2, myReactions: ['👍'] })
    wrapper!.findComponent(ChatMessageList).vm.$emit('reaction', 41, '👍')
    await flushPromises()
    expect(api.removeReaction).toHaveBeenCalledWith(41, '👍')
    expect(api.addReaction).not.toHaveBeenCalled()
  })

  describe('P2-2（5回目）: 本人のリアクション操作中に配信が先着しても、表示中の行の本人状態と件数が正しい', () => {
    const own = { id: 1, messageId: 60, userId: null, emoji: '👍', createdAt: '' }
    const withOwnReaction = () => mapBeMessage(makeBeMessage(60, {
      engagement: { replyCount: 0, reactionCount: 1, isPinned: false, attachments: [], reactions: [own] },
      myReactions: ['👍'],
    }), 42)
    function deferred() {
      let resolve!: (v: undefined) => void
      const promise = new Promise<undefined>((r) => { resolve = r })
      return { promise, resolve }
    }
    async function click() {
      wrapper!.findComponent(ChatMessageList).vm.$emit('reaction', 60, '👍')
      await flushPromises()
    }

    it('追加: 配信が先着 → REST 応答', async () => {
      await mountPanel([mapBeMessage(makeBeMessage(60), 42)])
      const rest = deferred()
      api.addReaction.mockReturnValue(rest.promise)
      await click()
      await emit('REACTION_UPDATED', { messageId: 60, reactions: [own] })
      rest.resolve(undefined)
      await flushPromises()
      expect(rows()[0]).toMatchObject({ myReactions: ['👍'], reactionSummary: { '👍': 1 }, reactionCount: 1 })
    })

    it('追加: REST 応答 → 配信', async () => {
      await mountPanel([mapBeMessage(makeBeMessage(60), 42)])
      await click()
      expect(rows()[0]).toMatchObject({ myReactions: ['👍'], reactionSummary: { '👍': 1 }, reactionCount: 1 })
      await emit('REACTION_UPDATED', { messageId: 60, reactions: [own] })
      expect(rows()[0]).toMatchObject({ myReactions: ['👍'], reactionSummary: { '👍': 1 }, reactionCount: 1 })
    })

    it('取り消し: 配信が先着 → REST 応答', async () => {
      await mountPanel([withOwnReaction()])
      const rest = deferred()
      api.removeReaction.mockReturnValue(rest.promise)
      await click()
      expect(api.removeReaction).toHaveBeenCalledWith(60, '👍')
      await emit('REACTION_UPDATED', { messageId: 60, reactions: [] })
      rest.resolve(undefined)
      await flushPromises()
      expect(rows()[0]).toMatchObject({ myReactions: [], reactionSummary: {}, reactionCount: 0 })
      // 次のクリックは追加になる（取り消し済みの本人状態が残っていない）
      await click()
      expect(api.addReaction).toHaveBeenCalledWith(60, '👍')
    })

    it('取り消し: REST 応答 → 配信', async () => {
      await mountPanel([withOwnReaction()])
      await click()
      expect(rows()[0]).toMatchObject({ myReactions: [], reactionSummary: {}, reactionCount: 0 })
      await emit('REACTION_UPDATED', { messageId: 60, reactions: [] })
      expect(rows()[0]).toMatchObject({ myReactions: [], reactionSummary: {}, reactionCount: 0 })
    })

    it('追加: 第三者の配信（この操作を含まない）が先着しても、二重に数えず後の配信の件数になる', async () => {
      await mountPanel([mapBeMessage(makeBeMessage(60), 42)])
      const rest = deferred()
      api.addReaction.mockReturnValue(rest.promise)
      await click()
      const other = { id: 2, messageId: 60, userId: 7, emoji: '👍', createdAt: '' }
      await emit('REACTION_UPDATED', { messageId: 60, reactions: [other] })
      rest.resolve(undefined)
      await flushPromises()
      expect(rows()[0]!.myReactions).toEqual(['👍'])
      await emit('REACTION_UPDATED', { messageId: 60, reactions: [other, own] })
      expect(rows()[0]).toMatchObject({ myReactions: ['👍'], reactionSummary: { '👍': 2 }, reactionCount: 2 })
    })
  })

  it('別チャンネルの通知は取り直さない', async () => {
    await mountPanel()
    await emit('MESSAGE_CREATED', { id: 11, channelId: 999 })
    expect(api.getMessage).not.toHaveBeenCalled()
  })
})
