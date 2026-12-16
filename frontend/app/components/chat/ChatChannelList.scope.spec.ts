// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import ChatChannelList from './ChatChannelList.vue'

/**
 * CMP-261124-0159 PR-ALIC-FE ALIC-7: チームのチャット画面が team_id=NaN を送り、他チームのチャンネルが混ざった。
 * 画面は URL 識別子（slug）しか持たないので、一覧が数値 ID へ解決してから取得する（解決前・解決失敗では取得しない）。
 */
const mocks = vi.hoisted(() => ({
  getChannels: vi.fn(),
  resolveScopeIds: vi.fn(),
  showError: vi.fn(),
}))
vi.mock('~/composables/useChatScopeIds', () => ({ useChatScopeIds: () => ({ resolveScopeIds: mocks.resolveScopeIds }) }))
vi.mock('~/composables/chat/useChatReadSync', () => ({ useChatReadSync: () => ({ onChannelRead: () => () => {} }) }))
vi.mock('~/composables/chat/useChatListSync', () => ({ useChatListSync: () => ({ onChannelContentChanged: () => () => {} }) }))
vi.mock('~/composables/useChatApi', () => ({ useChatApi: () => ({ getChannels: mocks.getChannels }) }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ showError: mocks.showError }) }))
vi.stubGlobal('useChatScopeIds', () => ({ resolveScopeIds: mocks.resolveScopeIds }))
vi.stubGlobal('useChatApi', () => ({ getChannels: mocks.getChannels }))
vi.stubGlobal('useNotification', () => ({ showError: mocks.showError }))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('onMounted', onMounted)
vi.stubGlobal('onUnmounted', onUnmounted)

function mountList(props: Record<string, unknown>) {
  return mount(ChatChannelList, {
    props,
    global: { plugins: [createI18n({ legacy: false, locale: 'ja', messages: { ja: {}, en: {}, zh: {}, ko: {}, es: {}, de: {} }, missingWarn: false, fallbackWarn: false })] },
  })
}

describe('ChatChannelList: スコープの数値 ID 解決（ALIC-7）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.getChannels.mockResolvedValue({ data: [] })
  })

  it('チームの slug を数値 ID に解決してから取得し、NaN を送らない', async () => {
    mocks.resolveScopeIds.mockResolvedValue({ teamId: 42 })
    mountList({ teamId: 'fc-u-18' })
    await flushPromises()
    expect(mocks.resolveScopeIds).toHaveBeenCalledWith({ teamId: 'fc-u-18', organizationId: undefined })
    expect(mocks.getChannels).toHaveBeenCalledTimes(1)
    expect(mocks.getChannels).toHaveBeenCalledWith({ teamId: 42 })
  })

  it('組織の slug も数値 ID に解決して送る', async () => {
    mocks.resolveScopeIds.mockResolvedValue({ organizationId: 7 })
    mountList({ organizationId: 'org-x' })
    await flushPromises()
    expect(mocks.getChannels).toHaveBeenCalledWith({ organizationId: 7 })
  })

  it('解決が終わる前は取得しない', async () => {
    mocks.resolveScopeIds.mockReturnValue(new Promise(() => {}))
    mountList({ teamId: 'fc-u-18' })
    await flushPromises()
    expect(mocks.getChannels).not.toHaveBeenCalled()
  })

  it('解決に失敗したら取得せず、失敗を通知する（絞り込み無しで全件を取らない）', async () => {
    mocks.resolveScopeIds.mockRejectedValue(new Error('team numericId missing'))
    mountList({ teamId: 'ghost' })
    await flushPromises()
    expect(mocks.getChannels).not.toHaveBeenCalled()
    expect(mocks.showError).toHaveBeenCalled()
  })

  it('スコープ指定なし（全体のチャット）は従来どおり絞り込み無しで取得する', async () => {
    mocks.resolveScopeIds.mockResolvedValue({})
    mountList({})
    await flushPromises()
    expect(mocks.getChannels).toHaveBeenCalledWith({})
  })
})
