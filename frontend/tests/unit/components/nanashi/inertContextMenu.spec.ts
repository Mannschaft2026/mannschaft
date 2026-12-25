import { describe, it, expect, vi, afterEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import ChatMessageBubble from '~/components/chat/ChatMessageBubble.vue'
import { mapBeMessage } from '~/composables/chat/chatMessageMapper'
import type { ChatMessageResponse } from '~/types/chat'
import { makeBeMessage } from './fixtures'

/**
 * CMP-261222-2300 AC20（第3回検分 P3-1）: 削除済み・取り直しに失敗した行では、右クリック・長押しでも
 * コンテキストメニュー（返信・リアクション・ブックマーク等）を開かない。表示中に削除されたら開いているメニューを閉じる。
 */
vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({ user: { id: 42 }, isAuthenticated: false, loadFromStorage: vi.fn() }),
}))

let wrapper: VueWrapper | undefined
afterEach(() => {
  vi.useRealTimers()
  wrapper?.unmount()
})

const live = () => mapBeMessage(makeBeMessage(5, { isMine: true, canEdit: true, canDelete: true }), 42)
const deleted = (): ChatMessageResponse => ({
  ...live(), isDeleted: true, body: null, sender: null, isMine: false, canEdit: false, canDelete: false,
})
const failed = (): ChatMessageResponse => ({ ...live(), loadFailed: true, body: null, sender: null })

async function mountBubble(message: ChatMessageResponse) {
  wrapper = await mountSuspended(ChatMessageBubble, { props: { message } })
  return wrapper
}
const menuVisible = () => wrapper!.findComponent({ name: 'ChatContextMenu' }).props('visible') as boolean
const root = () => wrapper!.find('[data-testid="chat-message"]')

async function longPress() {
  vi.useFakeTimers()
  await root().trigger('touchstart', { touches: [{ clientX: 10, clientY: 20 }] })
  vi.advanceTimersByTime(600)
  await wrapper!.vm.$nextTick()
}

describe('削除済み・取得失敗の行のコンテキストメニュー', () => {
  it('通常の行は右クリックでメニューを開く（前提）', async () => {
    await mountBubble(live())
    await root().trigger('contextmenu', { clientX: 10, clientY: 20 })
    expect(menuVisible()).toBe(true)
  })

  it('通常の行は長押しでメニューを開く（前提）', async () => {
    await mountBubble(live())
    await longPress()
    expect(menuVisible()).toBe(true)
  })

  it.each([
    ['削除済み', deleted],
    ['取得失敗', failed],
  ])('%s の行は右クリックでメニューを開かない', async (_label, make) => {
    await mountBubble(make())
    await root().trigger('contextmenu', { clientX: 10, clientY: 20 })
    expect(menuVisible()).toBe(false)
  })

  it.each([
    ['削除済み', deleted],
    ['取得失敗', failed],
  ])('%s の行は長押しでメニューを開かない', async (_label, make) => {
    await mountBubble(make())
    await longPress()
    expect(menuVisible()).toBe(false)
  })

  it('メニューを開いている間に削除されたら、メニューを閉じる', async () => {
    await mountBubble(live())
    await root().trigger('contextmenu', { clientX: 10, clientY: 20 })
    expect(menuVisible()).toBe(true)
    await wrapper!.setProps({ message: deleted() })
    expect(menuVisible()).toBe(false)
  })

  it('長押しの途中で削除されたら、時間が来てもメニューを開かない', async () => {
    await mountBubble(live())
    vi.useFakeTimers()
    await root().trigger('touchstart', { touches: [{ clientX: 10, clientY: 20 }] })
    await wrapper!.setProps({ message: deleted() })
    vi.advanceTimersByTime(600)
    await wrapper!.vm.$nextTick()
    expect(menuVisible()).toBe(false)
  })
})
