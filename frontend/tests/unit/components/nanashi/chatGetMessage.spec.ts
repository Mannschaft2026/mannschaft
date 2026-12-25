import { describe, it, expect, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useChatApi } from '~/composables/useChatApi'

/** CMP-261222-2300: 画面が使う窓口（useChatApi）の単件取得が、契約の URL を呼ぶ。 */
const api = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => api)

describe('useChatApi.getMessage', () => {
  it('単件取得の URL を呼び、閲覧者ごとの判定を写す', async () => {
    api.mockResolvedValue({ data: {
      id: 5, channelId: 77, senderId: null, sender: { id: null, displayName: null, avatarUrl: null, anonymous: true },
      thread: null, content: null, engagement: null, audit: null, isMine: false, canEdit: false, canDelete: true,
    } })
    const res = await useChatApi().getMessage(77, 5)
    expect(api).toHaveBeenCalledWith('/api/v1/chat/channels/77/messages/5')
    expect(res.data.sender?.anonymous).toBe(true)
    expect(res.data.canDelete).toBe(true)
  })
})
