import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import type { Ref } from 'vue'
import ChatMessagePanel from '~/components/chat/ChatMessagePanel.vue'
import type { ChatChannelResponse } from '~/types/chat'

/**
 * 狭い幅（768px 未満）ではスレッド欄が会話を覆う。覆われた本体の入力欄・送信ボタンへ
 * キーボード等で届くと誤送信になるため inert にする。会話は残し、書きかけを失わない。
 */

const mocks = vi.hoisted(() => ({ isDesktop: null as null | Ref<boolean> }))
mockNuxtImport('useIsDesktop', () => () => ({ isDesktop: mocks.isDesktop }))
mockNuxtImport('useChatApi', () => () => ({
  getMessages: vi.fn().mockResolvedValue({ data: [], meta: { nextCursor: null, hasMore: false } }),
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
  useChatReadSync: () => ({ markChannelRead: vi.fn().mockResolvedValue(undefined) }),
}))
vi.mock('~/composables/chat/useChatMembershipInvite', () => ({
  useChatMembershipInvite: () => ({ joinInvite: vi.fn(), declineInvite: vi.fn() }),
}))
vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({ user: { id: 42 }, isAuthenticated: false, loadFromStorage: vi.fn(), logout: vi.fn() }),
}))

const CHANNEL = {
  id: 201,
  identity: { channelType: 'ORG_PUBLIC', teamId: null, organizationId: 2 },
  meta: { name: 'room', iconKey: null, description: null },
  settings: { isPrivate: false, isInquiryChannel: false, isArchived: false, version: 1 },
} as ChatChannelResponse

async function mountPanel() {
  const wrapper = await mountSuspended(ChatMessagePanel, {
    props: { channel: CHANNEL },
    shallow: true,
    global: { stubs: { ChatMessageInput: { name: 'ChatMessageInput', template: '<textarea />' } } },
  })
  await flushPromises()
  return wrapper
}
type Panel = Awaited<ReturnType<typeof mountPanel>>

const input = (w: Panel) => w.find('textarea')
const inputIsInert = (w: Panel) => input(w).element.closest('[inert]') !== null
const thread = (w: Panel) => w.findComponent({ name: 'ChatThreadPanel' })
async function openThread(w: Panel) {
  w.findComponent({ name: 'ChatMessageList' }).vm.$emit('reply', 900)
  await flushPromises()
}

beforeEach(() => {
  mocks.isDesktop = ref(false)
})

describe('ChatMessagePanel のスレッド欄と本体の入力欄', () => {
  it('768px 未満: 開いている間だけ本体を操作できなくし、閉じると書きかけのまま戻る', async () => {
    const wrapper = await mountPanel()
    expect(inputIsInert(wrapper)).toBe(false)
    const before = input(wrapper).element as HTMLTextAreaElement
    before.value = '書きかけ'

    await openThread(wrapper)
    expect(inputIsInert(wrapper)).toBe(true)
    expect(thread(wrapper).element.closest('[inert]')).toBeNull()

    thread(wrapper).vm.$emit('close')
    await flushPromises()
    expect(inputIsInert(wrapper)).toBe(false)
    expect(input(wrapper).element).toBe(before)
    expect(before.value).toBe('書きかけ')
  })

  it('768px 以上: 並べて出すので、開いている間も本体を操作できる', async () => {
    mocks.isDesktop = ref(true)
    const wrapper = await mountPanel()
    await openThread(wrapper)

    expect(thread(wrapper).exists()).toBe(true)
    expect(inputIsInert(wrapper)).toBe(false)
  })
})
