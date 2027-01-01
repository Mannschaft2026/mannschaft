import { describe, it, expect, vi, afterEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import TeamChatPage from '~/pages/teams/[slug]/chat.vue'
import ChatMessagePanel from '~/components/chat/ChatMessagePanel.vue'
import ChatCreateDialog from '~/components/chat/ChatCreateDialog.vue'
import type { ChatChannelResponse } from '~/types/chat'

/**
 * チームのチャットの狭い幅（768px 未満）で、組織のチャットと共用する小部品
 * （ChatMobileConversationHeader / ChatMobileEmptyChannels）が画面につながっていることを固定する。
 */

mockNuxtImport('useIsDesktop', () => () => ({ isDesktop: ref(false) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'lions-fc' }, query: {} }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(false),
  isAdminOrDeputy: ref(false),
  loadPermissions: vi.fn(),
}))
mockNuxtImport('useTeamShellContext', () => () => ({ team: ref({ numericId: 1 }) }))

const CHANNEL = {
  id: 1,
  identity: { channelType: 'TEAM_PUBLIC', teamId: 1, organizationId: null },
  meta: { name: 'room-1', iconKey: null, description: null },
} as ChatChannelResponse

const ChatChannelListStub = defineComponent({
  name: 'ChatChannelList',
  emits: ['select', 'create', 'loaded'],
  setup: () => () => h('div'),
})

let mounted: { unmount: () => void } | null = null
afterEach(() => {
  mounted?.unmount()
  mounted = null
})

async function mountPage() {
  const wrapper = await mountSuspended(TeamChatPage, {
    shallow: true,
    attachTo: document.body, // v-show の可視判定（isVisible）は document に付いていないと働かない
    global: {
      stubs: {
        ChatChannelList: ChatChannelListStub,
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

const t = (key: string) => useNuxtApp().$i18n.t(key)

describe('チームのチャット（768px 未満）', () => {
  it('会話の上にチャンネル名と戻るボタンを出し、押すと一覧へ戻る', async () => {
    const wrapper = await mountPage()
    const list = wrapper.findComponent({ name: 'ChatChannelList' })
    list.vm.$emit('loaded', 1)
    list.vm.$emit('select', CHANNEL)
    await flushPromises()

    expect(wrapper.find('span.truncate').text()).toBe('room-1')
    expect(wrapper.findComponent({ name: 'ChatChannelList' }).exists()).toBe(false)

    await wrapper.find(`button[aria-label="${t('chat.mobile.backToList')}"]`).trigger('click')
    await flushPromises()

    expect(wrapper.findComponent(ChatMessagePanel).exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'ChatChannelList' }).isVisible()).toBe(true)
  })

  it('0件なら空状態を出し、作成ボタンで作成ダイアログが開く。1件以上なら一覧を出す', async () => {
    const wrapper = await mountPage()
    const list = wrapper.findComponent({ name: 'ChatChannelList' })
    list.vm.$emit('loaded', 0)
    await flushPromises()

    const message = wrapper.findAll('p').find((p) => p.text() === t('chat.mobile.noChannels'))!
    expect(message.isVisible()).toBe(true)
    expect(list.isVisible()).toBe(false)

    await wrapper.findAll('button').find((b) => b.text() === t('chat.mobile.createChannel'))!.trigger('click')
    expect(wrapper.findComponent(ChatCreateDialog).props('visible')).toBe(true)

    list.vm.$emit('loaded', 1)
    await flushPromises()
    expect(message.isVisible()).toBe(false)
    expect(list.isVisible()).toBe(true)
  })
})
