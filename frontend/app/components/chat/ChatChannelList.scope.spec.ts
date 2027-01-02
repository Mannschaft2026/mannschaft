// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import ChatChannelList from './ChatChannelList.vue'

/**
 * CMP-261124-0159 PR-ALIC-FE ALIC-7: チームのチャット画面に他チームのチャンネルが混ざった。
 * BE の一覧は絞り込みを受け取らず本人が参加する全スコープを返すため、応答の identity を解決済みのスコープと照合する。
 * 数値 ID は親シェルが取得済みのもの（props）を使い、揃うまで取得しない。
 */
const mocks = vi.hoisted(() => ({
  getChannels: vi.fn(),
  showError: vi.fn(),
}))
// 未読購読の接続試験は ChatChannelList.unreadSync.spec.ts が担当する。
vi.mock('~/composables/chat/useChatUnreadSync', () => ({ useChatUnreadSync: () => {} }))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => ({ user: { id: 42 } }) }))
vi.mock('~/composables/chat/useChatReadSync', () => ({ useChatReadSync: () => ({ onChannelRead: () => () => {} }) }))
vi.mock('~/composables/chat/useChatListSync', () => ({ useChatListSync: () => ({ onChannelContentChanged: () => () => {} }) }))
vi.mock('~/composables/useChatApi', () => ({ useChatApi: () => ({ getChannels: mocks.getChannels }) }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ showError: mocks.showError }) }))
vi.stubGlobal('useChatApi', () => ({ getChannels: mocks.getChannels }))
vi.stubGlobal('useNotification', () => ({ showError: mocks.showError }))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('watch', watch)
vi.stubGlobal('computed', computed)
vi.stubGlobal('onMounted', onMounted)
vi.stubGlobal('onUnmounted', onUnmounted)

const ch = (id: number, teamId: number | null, organizationId: number | null = null) => ({
  id,
  identity: { channelType: 'TEAM_PUBLIC', teamId, organizationId },
  meta: { name: `c${id}` },
  settings: { isPrivate: false },
  dmPartner: null,
  derivedName: null,
  viewer: null,
})
const mixed = [ch(1, 42), ch(2, 99), ch(3, null, 7), ch(4, 42), ch(5, null, 8)]

function mountList(props: Record<string, unknown>) {
  return mount(ChatChannelList, {
    props,
    global: { plugins: [createI18n({ legacy: false, locale: 'ja', messages: { ja: {}, en: {}, zh: {}, ko: {}, es: {}, de: {} }, missingWarn: false, fallbackWarn: false })] },
  })
}

describe('ChatChannelList: スコープの照合（ALIC-7）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.getChannels.mockResolvedValue({ data: mixed })
  })

  it('チームのチャットには、そのチームのチャンネルだけを出す（件数も同じ）', async () => {
    const w = mountList({ teamId: 'fc-u-18', teamNumericId: 42 })
    await flushPromises()
    expect(w.emitted('loaded')?.[0]).toEqual([2])
    expect(w.text()).toContain('c1')
    expect(w.text()).toContain('c4')
    expect(w.text()).not.toContain('c2')
    expect(w.text()).not.toContain('c3')
  })

  it('他チームのチャンネルは ?channel= の初期選択にも使わない', async () => {
    const w = mountList({ teamId: 'fc-u-18', teamNumericId: 42, initialChannelId: 2 })
    await flushPromises()
    expect(w.emitted('select')).toBeUndefined()
  })

  it('組織のチャットには、その組織のチャンネルだけを出す', async () => {
    const w = mountList({ organizationId: 'org-x', organizationNumericId: 7 })
    await flushPromises()
    expect(w.emitted('loaded')?.[0]).toEqual([1])
  })

  it('NaN を送らない（数値 ID を渡す）', async () => {
    mountList({ teamId: 'fc-u-18', teamNumericId: 42 })
    await flushPromises()
    expect(mocks.getChannels).toHaveBeenCalledWith({ teamId: 42, organizationId: undefined })
  })

  it('数値 ID が揃うまで取得せず、揃ったら取得する', async () => {
    const w = mountList({ teamId: 'fc-u-18' })
    await flushPromises()
    expect(mocks.getChannels).not.toHaveBeenCalled()
    await w.setProps({ teamNumericId: 42 })
    await flushPromises()
    expect(mocks.getChannels).toHaveBeenCalledTimes(1)
    expect(w.emitted('loaded')?.[0]).toEqual([2])
  })

  it('スコープ指定なし（全体のチャット）は絞り込まず全件を出す', async () => {
    const w = mountList({})
    await flushPromises()
    expect(w.emitted('loaded')?.[0]).toEqual([5])
  })
})
