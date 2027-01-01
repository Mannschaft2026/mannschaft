import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick, onUnmounted, reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ChatChannelList from './ChatChannelList.vue'
import NotificationBell from '~/components/notification/NotificationBell.vue'
import { useChatWebSocket } from '~/composables/chat/useChatWebSocket'
import type { ChatChannelResponse } from '~/types/chat'

type FrameCallback = (frame: { body: string }) => void
interface ClientConfig {
  beforeConnect?: () => Promise<void>
  onConnect?: () => void
  onWebSocketClose?: () => void
}
const fixture = vi.hoisted(() => ({
  api: vi.fn(),
  notifications: vi.fn(),
  auth: {
    user: null as { id: number } | null,
    accessToken: 'token',
    isAuthenticated: true,
    loadFromStorage: () => {},
  },
  clients: [] as Array<{
    config: ClientConfig
    connected: boolean
    active: boolean
    subscribe: ReturnType<typeof vi.fn>
  }>,
}))
fixture.auth = reactive(fixture.auth)
mockNuxtImport('useAuthStore', () => () => fixture.auth)
mockNuxtImport('useApi', () => () => fixture.api)
mockNuxtImport('useNotificationApi', () => () => ({
  getUnreadCount: fixture.notifications,
}))
vi.mock('~/composables/useApi', () => ({ useApi: () => fixture.api }))
vi.mock('@stomp/stompjs', () => ({
  Client: class {
    connected = false
    active = false
    connectHeaders = {}
    reconnectDelay = 1000
    subscribe = vi.fn((_destination: string, _callback: FrameCallback) => ({
      id: 's',
      unsubscribe: vi.fn(),
    }))
    activate = vi.fn(() => {
      this.active = true
    })
    deactivate = vi.fn(async () => {
      this.active = false
      this.connected = false
    })
    constructor(public config: ClientConfig) {
      fixture.clients.push(this)
    }
  },
}))

// 一覧・ベル・共有接続は実物。会話パネルとチャンネルトピックは開かない。
// 通常通知の購読だけで共有接続を張る、ログイン済みアプリシェルを再現する。
const Host = defineComponent({
  setup() {
    const release = useChatWebSocket().subscribeRaw('/user/queue/notifications', () => {})
    onUnmounted(release)
    return () => h('div', [h(ChatChannelList), h(NotificationBell)])
  },
})
function channel(unreadCount: number): ChatChannelResponse {
  return {
    id: 10,
    identity: { channelType: 'TEAM_PUBLIC', teamId: 1, organizationId: null },
    meta: { name: 'room', iconKey: null, description: null },
    settings: { isPrivate: false, isInquiryChannel: false, isArchived: false, version: 1 },
    lastMessage: { lastMessageAt: null, lastMessagePreview: null },
    source: { sourceType: null, sourceId: null },
    audit: { createdBy: null, createdAt: null, updatedAt: null },
    memberCount: 2,
    dmPartner: null,
    derivedName: null,
    viewer: { unreadCount, isMuted: false, isPinned: false, category: null, role: null },
  } as ChatChannelResponse
}
let unreadCount = 4
let accountId = 100
function client() {
  const value = fixture.clients.at(-1)
  if (!value) throw new Error('共有接続が作られていない')
  return value
}
async function connect() {
  const value = client()
  await value.config.beforeConnect?.()
  value.connected = true
  value.config.onConnect?.()
  await flushPromises()
}
function invalidateUnread() {
  const subscription = client().subscribe.mock.calls.findLast(
    (call) => call[0] === '/user/queue/chat-unread',
  )
  expect(subscription, 'パネル未開封でもユーザー宛の未読更新通知を購読する').toBeDefined()
  // 件数・チャンネルID・本文なしで、認可済みRESTを取り直す。
  const callback = subscription![1] as FrameCallback
  callback({ body: '{}' })
}
async function settleRefresh() {
  await vi.advanceTimersByTimeAsync(350)
  await flushPromises()
}
function channelRequests() {
  return fixture.api.mock.calls.filter((call) =>
    String(call[0]).startsWith('/api/v1/chat/channels'),
  )
}
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'] })
  fixture.auth.user = { id: ++accountId }
  fixture.clients.length = 0
  unreadCount = 4
  fixture.notifications.mockReset().mockResolvedValue({ data: { unreadCount: 0 } })
  fixture.api.mockReset().mockImplementation(async (url: string) => {
    if (url.startsWith('/api/v1/chat/channels')) return { data: [channel(unreadCount)] }
    if (url === '/api/v1/mentions') return { data: [] }
    throw new Error(`想定外のAPI: ${url}`)
  })
})
afterEach(() => {
  fixture.auth.user = null
  vi.restoreAllMocks()
  vi.useRealTimers()
})

describe('CMP-261113-0111 AC-4/8: パネル未開封時の未読同期', () => {
  it('初回GETの後、最初の購読開始前に失った通知も接続時に再照会する', async () => {
    const wrapper = await mountSuspended(Host)
    await flushPromises()
    expect(wrapper.get('[data-testid="chat-channel-unread"]').text()).toBe('4')

    unreadCount = 0
    await connect()
    await settleRefresh()

    expect(wrapper.find('[data-testid="chat-channel-unread"]').exists()).toBe(false)
  })

  it('SUBSCRIBE送信後にも通知を失った一覧が60秒で自己回復し、ベルのポーリングを増やさない', async () => {
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(false)
    const wrapper = await mountSuspended(Host)
    await connect()
    const before = channelRequests().length
    const notificationsBefore = fixture.notifications.mock.calls.length
    unreadCount = 0

    await vi.advanceTimersByTimeAsync(60_000)
    await flushPromises()

    expect(wrapper.find('[data-testid="chat-channel-unread"]').exists()).toBe(false)
    expect(channelRequests()).toHaveLength(before + 2)
    expect(fixture.notifications).toHaveBeenCalledTimes(notificationsBefore + 1)
  })

  it('一覧の補完ポーリングは不可視・ログアウト中・破棄後に要求しない', async () => {
    const wrapper = await mountSuspended(Host)
    await connect()
    const before = channelRequests().length
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(channelRequests()).toHaveLength(before + 1) // ベルの既存ポーリングだけ

    fixture.auth.user = null
    const loggedOut = channelRequests().length
    await vi.advanceTimersByTimeAsync(60_000)
    expect(channelRequests()).toHaveLength(loggedOut + 1) // ベルの既存動作は維持
    wrapper.unmount()
    const unmounted = channelRequests().length
    await vi.advanceTimersByTimeAsync(60_000)
    expect(channelRequests()).toHaveLength(unmounted)
  })

  it('データ無しのユーザー宛通知で一覧を再取得し、全削除後のバッジが0へ収束する', async () => {
    const wrapper = await mountSuspended(Host)
    await connect()
    expect(wrapper.get('[data-testid="chat-channel-unread"]').text()).toBe('4')
    const before = channelRequests().length
    const notificationsBefore = fixture.notifications.mock.calls.length
    const mentionsBefore = fixture.api.mock.calls.filter(
      (call) => call[0] === '/api/v1/mentions',
    ).length

    unreadCount = 0
    invalidateUnread()
    await settleRefresh()

    expect(channelRequests().length).toBeGreaterThan(before)
    expect(fixture.notifications).toHaveBeenCalledTimes(notificationsBefore)
    expect(fixture.api.mock.calls.filter((call) => call[0] === '/api/v1/mentions')).toHaveLength(
      mentionsBefore,
    )
    expect(wrapper.find('[data-testid="chat-channel-unread"]').exists()).toBe(false)
    expect(wrapper.findComponent(NotificationBell).findComponent({ name: 'Badge' }).exists()).toBe(
      false,
    )
    expect(
      client().subscribe.mock.calls.some((call) => String(call[0]).startsWith('/topic/channels/')),
    ).toBe(false)
  })
  it('再接続時は切断中に変わった未読を通知なしでも取り直す', async () => {
    const wrapper = await mountSuspended(Host)
    await connect()
    const before = channelRequests().length
    unreadCount = 0

    client().connected = false
    client().config.onWebSocketClose?.()
    await connect()
    await settleRefresh()

    expect(channelRequests().length).toBeGreaterThan(before)
    expect(wrapper.find('[data-testid="chat-channel-unread"]').exists()).toBe(false)
  })
  it('接続が維持されていても画面復帰で最新の未読を取り直す', async () => {
    const wrapper = await mountSuspended(Host)
    await connect()
    const before = channelRequests().length
    unreadCount = 0

    vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
    document.dispatchEvent(new Event('visibilitychange'))
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(false)
    document.dispatchEvent(new Event('visibilitychange'))
    await settleRefresh()

    expect(channelRequests().length).toBeGreaterThan(before)
    expect(wrapper.find('[data-testid="chat-channel-unread"]').exists()).toBe(false)
  })
  it('再取得の応答待ちに追加通知を受けても古い件数を最終表示に戻さない', async () => {
    const wrapper = await mountSuspended(Host)
    await connect()
    let resolveStale!: (value: { data: ChatChannelResponse[] }) => void
    const stale = new Promise<{ data: ChatChannelResponse[] }>((resolve) => {
      resolveStale = resolve
    })
    fixture.api.mockImplementationOnce(() => stale)

    invalidateUnread()
    await settleRefresh()
    unreadCount = 0
    invalidateUnread()
    await settleRefresh()
    resolveStale({ data: [channel(4)] })
    await settleRefresh()

    expect(wrapper.find('[data-testid="chat-channel-unread"]').exists()).toBe(false)
  })
  it('利用者を切り替えた瞬間に前利用者の一覧とベルを消し、次の応答を待つ', async () => {
    const wrapper = await mountSuspended(Host)
    await connect()
    expect(wrapper.get('[data-testid="chat-channel-unread"]').text()).toBe('4')
    expect(wrapper.findComponent(NotificationBell).findComponent({ name: 'Badge' }).exists()).toBe(
      true,
    )
    let resolveNext!: (value: { data: ChatChannelResponse[] }) => void
    const pending = new Promise<{ data: ChatChannelResponse[] }>((resolve) => {
      resolveNext = resolve
    })
    fixture.api.mockImplementation((url: string) =>
      url.startsWith('/api/v1/chat/channels') ? pending : Promise.resolve({ data: [] }),
    )

    fixture.auth.user = { id: ++accountId }
    await nextTick()

    expect(wrapper.find('[data-testid="chat-channel-10"]').exists()).toBe(false)
    expect(wrapper.findComponent(NotificationBell).findComponent({ name: 'Badge' }).exists()).toBe(
      false,
    )
    resolveNext({ data: [channel(0)] })
    await connect()
    await settleRefresh()
  })
  it('利用者の切替後は旧利用者の応答と遅着通知を画面へ反映しない', async () => {
    const wrapper = await mountSuspended(Host)
    await connect()
    let resolveStale!: (value: { data: ChatChannelResponse[] }) => void
    fixture.api.mockImplementationOnce(
      () =>
        new Promise<{ data: ChatChannelResponse[] }>((resolve) => {
          resolveStale = resolve
        }),
    )
    const oldCallback = client().subscribe.mock.calls.find(
      (call) => call[0] === '/user/queue/chat-unread',
    )![1] as FrameCallback
    invalidateUnread()
    await settleRefresh()

    unreadCount = 0
    fixture.auth.user = { id: ++accountId }
    await connect()
    await settleRefresh()
    resolveStale({ data: [channel(4)] })
    await settleRefresh()
    const before = channelRequests().length
    oldCallback({ body: '{}' })
    await settleRefresh()

    expect(channelRequests()).toHaveLength(before)
    expect(wrapper.find('[data-testid="chat-channel-unread"]').exists()).toBe(false)
    expect(wrapper.findComponent(NotificationBell).findComponent({ name: 'Badge' }).exists()).toBe(
      false,
    )
  })
  it('ベルのチャット件数も一覧と同じviewer.unreadCountを表示する', async () => {
    const wrapper = await mountSuspended(Host)
    await connect()

    expect(wrapper.findComponent(NotificationBell).findComponent({ name: 'Badge' }).exists()).toBe(
      true,
    )
  })
})
