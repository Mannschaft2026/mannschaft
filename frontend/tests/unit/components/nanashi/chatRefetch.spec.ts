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
const api = vi.hoisted(() => ({ getMessage: vi.fn(), getMessages: vi.fn() }))
mockNuxtImport('useChatApi', () => () => ({
  getMessages: api.getMessages,
  getMessage: api.getMessage,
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
vi.mock('~/composables/chat/useChatReadSync', () => ({
  useChatReadSync: () => ({ markChannelRead: vi.fn().mockResolvedValue(undefined), onChannelRead: () => () => undefined }),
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

  it('別チャンネルの通知は取り直さない', async () => {
    await mountPanel()
    await emit('MESSAGE_CREATED', { id: 11, channelId: 999 })
    expect(api.getMessage).not.toHaveBeenCalled()
  })
})
