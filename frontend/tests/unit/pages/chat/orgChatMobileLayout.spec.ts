import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import type { Ref } from 'vue'
import OrgChatPage from '~/pages/organizations/[slug]/chat.vue'
import ChatMessagePanel from '~/components/chat/ChatMessagePanel.vue'
import ChatCreateDialog from '~/components/chat/ChatCreateDialog.vue'
import type { ChatChannelResponse } from '~/types/chat'

/**
 * 組織チャットは一覧が w-64 固定の2列のため、360/390px で送信ボタンや本文が切れていた。
 * チームのチャットと同じく、768px 未満では一覧と会話を1列で切り替える。768px 以上は2列のまま。
 */

const mocks = vi.hoisted(() => ({
  isDesktop: null as null | Ref<boolean>,
  getChannel: vi.fn(),
}))
mockNuxtImport('useIsDesktop', () => () => ({ isDesktop: mocks.isDesktop }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'lions-org' }, query: {} }))
mockNuxtImport('useChatApi', () => () => ({ getChannel: mocks.getChannel }))
// can-pin と can-delete の取り違えを見つけられるよう、別々の値にする
mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(false),
  isAdminOrDeputy: ref(true),
  loadPermissions: vi.fn(),
}))
// 実画面では親シェル（pages/organizations/[slug].vue）が必ず provide する
mockNuxtImport('useOrgShellContext', () => () => ({ org: ref({ numericId: 2 }) }))

function channel(id: number): ChatChannelResponse {
  return {
    id,
    identity: { channelType: 'ORG_PUBLIC', teamId: null, organizationId: 2 },
    meta: { name: `room-${id}`, iconKey: null, description: null },
    settings: { isPrivate: false, isInquiryChannel: false, isArchived: false, version: 1 },
    lastMessage: { lastMessageAt: null, lastMessagePreview: null },
    source: { sourceType: null, sourceId: null },
    audit: { createdBy: 42, createdAt: null, updatedAt: null },
    memberCount: 2,
    dmPartner: null,
    derivedName: null,
    viewer: { unreadCount: 0, isMuted: false, isPinned: false, category: null, role: 'OWNER' },
  } as ChatChannelResponse
}

const refresh = vi.fn()

/** 一覧のスタブ。listed に載っているチャンネルだけ、実物と同じく select 経由で選ぶ */
let listed: ChatChannelResponse[] = []
const ChatChannelListStub = defineComponent({
  name: 'ChatChannelList',
  props: {
    organizationId: { type: String, default: undefined },
    organizationNumericId: { type: Number, default: undefined },
  },
  emits: ['select', 'create', 'loaded'],
  setup(_props, { emit, expose }) {
    const selectIfPresent = (id: number) => {
      const found = listed.find((c) => c.id === id)
      if (found) emit('select', found)
      return found !== undefined
    }
    expose({ refresh, selectIfPresent, refreshAndSelect: vi.fn() })
    return () => h('div')
  },
})

beforeEach(() => {
  mocks.isDesktop = ref(false)
  mocks.getChannel.mockReset()
  refresh.mockReset().mockResolvedValue(undefined)
  listed = []
})

async function mountPage() {
  const wrapper = await mountSuspended(OrgChatPage, {
    shallow: true,
    attachTo: document.body, // v-show の可視判定（isVisible）は document に付いていないと働かない
    global: {
      stubs: {
        ChatChannelList: ChatChannelListStub,
        // 実際のボタンを押せるよう、小部品と Button だけ本物を描画する
        ChatMobileConversationHeader: false,
        ChatMobileEmptyChannels: false,
        Button: false,
      },
    },
  })
  await flushPromises()
  mounted = wrapper
  return wrapper
}
type Page = Awaited<ReturnType<typeof mountPage>>
let mounted: { unmount: () => void } | null = null
afterEach(() => {
  mounted?.unmount()
  mounted = null
})

const t = (key: string) => useNuxtApp().$i18n.t(key)
const list = (w: Page) => w.findComponent({ name: 'ChatChannelList' })
const panel = (w: Page) => w.findComponent(ChatMessagePanel)
const guide = (w: Page) => w.findComponent({ name: 'DashboardEmptyState' })
const backButton = (w: Page) => w.find(`button[aria-label="${t('chat.mobile.backToList')}"]`)
const emptyText = (w: Page) => w.findAll('p').find((p) => p.text() === t('chat.mobile.noChannels'))
const createButton = (w: Page) => w.findAll('button').find((b) => b.text() === t('chat.mobile.createChannel'))

async function emitFromList(w: Page, event: 'select' | 'loaded' | 'create', ...payload: unknown[]) {
  list(w).vm.$emit(event, ...payload)
  await flushPromises()
}

describe('組織のチャット（768px 未満）: 一覧と会話を1列で切り替える', () => {
  it('未選択なら一覧だけを出し、会話欄も「選んでください」の案内も出さない', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'loaded', 2)

    expect(list(wrapper).isVisible()).toBe(true)
    expect(list(wrapper).props()).toEqual({ organizationId: 'lions-org', organizationNumericId: 2 })
    expect(panel(wrapper).exists()).toBe(false)
    expect(guide(wrapper).exists()).toBe(false)
  })

  it('一覧を固定幅（w-64）にせず、外枠を画面幅いっぱいにする', async () => {
    const wrapper = await mountPage()

    expect(wrapper.find('.w-64').exists()).toBe(false)
    const frame = wrapper.find('.border-surface-400')
    expect(frame.classes()).toContain('w-screen')
    expect(frame.classes()).not.toContain('rounded-xl')
  })

  it('チャンネルを選ぶと一覧が消えて会話だけになり、会話欄へ権限と組織が渡る', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'select', channel(1))

    expect(list(wrapper).exists()).toBe(false)
    expect(panel(wrapper).props()).toMatchObject({
      channel: channel(1),
      canPin: true,
      canDelete: false,
      organizationId: 'lions-org',
    })
    expect(wrapper.text()).toContain('room-1')
  })

  it('戻るボタンを押すと一覧へ戻る', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'select', channel(1))

    await backButton(wrapper).trigger('click')
    await flushPromises()

    expect(panel(wrapper).exists()).toBe(false)
    expect(list(wrapper).isVisible()).toBe(true)
  })

  it('一覧の読み込みが済むまでは空状態を出さない', async () => {
    const wrapper = await mountPage()

    expect(list(wrapper).isVisible()).toBe(true)
    expect(emptyText(wrapper)?.isVisible() ?? false).toBe(false)
  })

  it('0件なら空状態を出し、作成ボタンで作成ダイアログが開く', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'loaded', 0)

    expect(emptyText(wrapper)?.isVisible()).toBe(true)
    expect(list(wrapper).isVisible()).toBe(false)
    expect(wrapper.findComponent(ChatCreateDialog).props('visible')).toBe(false)

    await createButton(wrapper)!.trigger('click')

    expect(wrapper.findComponent(ChatCreateDialog).props('visible')).toBe(true)
  })

  it('1件以上なら空状態を出さない', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'loaded', 1)

    expect(list(wrapper).isVisible()).toBe(true)
    expect(emptyText(wrapper)?.isVisible() ?? false).toBe(false)
  })

  it('最初の取得に失敗しても空状態にせず、一覧（作成ボタンを含む）を出す', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'loaded', 0, true)

    expect(list(wrapper).isVisible()).toBe(true)
    expect(emptyText(wrapper)?.isVisible() ?? false).toBe(false)
  })

  it('1件以上を表示した後の取り直しに失敗しても、一覧を出したままにする', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'loaded', 2)
    await emitFromList(wrapper, 'loaded', 0, true)

    expect(list(wrapper).isVisible()).toBe(true)
    expect(emptyText(wrapper)?.isVisible() ?? false).toBe(false)
  })

  it('一覧の作成ボタン（create）で作成ダイアログが開く', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'create')

    expect(wrapper.findComponent(ChatCreateDialog).props('visible')).toBe(true)
  })

  it('会話の表示中に幅が 狭→広→狭 と変わっても、選んだ会話を保つ', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'select', channel(1))

    mocks.isDesktop!.value = true
    await flushPromises()
    expect(panel(wrapper).props('channel')).toEqual(channel(1))
    expect(list(wrapper).isVisible()).toBe(true)

    mocks.isDesktop!.value = false
    await flushPromises()
    expect(panel(wrapper).props('channel')).toEqual(channel(1))
    expect(list(wrapper).exists()).toBe(false)
  })

  it('0件から会話を開いて戻ったとき、一覧を読み直す間は前回の0件で空状態を出さない', async () => {
    mocks.getChannel.mockResolvedValue({ data: channel(7) })
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'loaded', 0)
    wrapper.findComponent(ChatCreateDialog).vm.$emit('openDm', 7)
    await flushPromises()

    await backButton(wrapper).trigger('click')
    await flushPromises()

    expect(list(wrapper).isVisible()).toBe(true)
    expect(emptyText(wrapper)?.isVisible() ?? false).toBe(false)
  })
})

describe('組織のチャット（768px 未満）: 作成した会話を開く', () => {
  it.each(['openDm', 'openChannel'])('%s: 未選択のとき、一覧を取り直してからその会話だけを出す', async (eventName) => {
    // 取り直して初めて一覧に載る
    refresh.mockImplementation(async () => {
      listed = [channel(7)]
    })
    const wrapper = await mountPage()

    wrapper.findComponent(ChatCreateDialog).vm.$emit(eventName, 7)
    await flushPromises()

    expect(panel(wrapper).props('channel')).toEqual(channel(7))
    expect(list(wrapper).exists()).toBe(false)
    expect(mocks.getChannel).not.toHaveBeenCalled()
  })

  it.each(['openDm', 'openChannel'])('%s: 会話を表示中（一覧が無い）でも、詳細 API で取り直して開く', async (eventName) => {
    mocks.getChannel.mockResolvedValue({ data: channel(7) })
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'select', channel(1))
    expect(list(wrapper).exists()).toBe(false)

    wrapper.findComponent(ChatCreateDialog).vm.$emit(eventName, 7)
    await flushPromises()

    expect(refresh).not.toHaveBeenCalled()
    expect(mocks.getChannel).toHaveBeenCalledWith(7)
    expect(panel(wrapper).props('channel')).toEqual(channel(7))
  })

  it('会話欄から作成した会話（channelCreated）も、詳細 API で取り直して開く', async () => {
    mocks.getChannel.mockResolvedValue({ data: channel(9) })
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'select', channel(1))
    expect(list(wrapper).exists()).toBe(false)

    panel(wrapper).vm.$emit('channelCreated', { ...channel(9), viewer: null })
    await flushPromises()

    expect(mocks.getChannel).toHaveBeenCalledWith(9)
    expect(panel(wrapper).props('channel')).toEqual(channel(9))
  })
})

describe('組織のチャット（768px 以上）: 2列のまま', () => {
  beforeEach(() => {
    mocks.isDesktop = ref(true)
  })

  it('一覧は w-64 固定で、未選択なら案内を出す', async () => {
    const wrapper = await mountPage()

    expect(list(wrapper).element.parentElement?.classList.contains('w-64')).toBe(true)
    expect(list(wrapper).element.parentElement?.classList.contains('shrink-0')).toBe(true)
    expect(guide(wrapper).props('message')).toBe(t('teamChat.selectChannel'))
    const frame = wrapper.find('.border-surface-400')
    expect(frame.classes()).toContain('rounded-xl')
    expect(frame.classes()).not.toContain('w-screen')
  })

  it('選んでも一覧と会話が同時に出て、戻るボタンは出ない', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'select', channel(1))

    expect(list(wrapper).isVisible()).toBe(true)
    expect(panel(wrapper).props('channel')).toEqual(channel(1))
    expect(guide(wrapper).exists()).toBe(false)
    expect(backButton(wrapper).exists()).toBe(false)
  })

  it('0件でも一覧を出したままにする', async () => {
    const wrapper = await mountPage()
    await emitFromList(wrapper, 'loaded', 0)

    expect(list(wrapper).isVisible()).toBe(true)
    expect(emptyText(wrapper)).toBeUndefined()
  })
})
