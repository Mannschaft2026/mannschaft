import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import UserFollowButton from './UserFollowButton.vue'

// CMP-261008-1704: ユーザー（USER→USER）のフォロー／解除ボタン。
// 表示は GET /api/v1/users/{id}/follow-state に従い、送るのは followedType=USER だけ（SOCIAL_PROFILE は BE が受理しない）。

const apiMock = vi.fn()
const { notification } = vi.hoisted(() => ({
  notification: { success: vi.fn(), error: vi.fn(), warn: vi.fn() },
}))

mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => notification)

const stubs = {
  Button: {
    props: ['label', 'loading', 'disabled', 'icon', 'severity', 'size', 'outlined'],
    emits: ['click'],
    template: '<button :disabled="disabled || loading" v-bind="$attrs" @click="$emit(\'click\', $event)">{{ label }}</button>',
  },
}

function apiError(status: number) {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status })
}

function state(following: boolean, canFollow: boolean, reason: string | null) {
  return { data: { following, canFollow, reason } }
}

async function mountButton() {
  const wrapper = await mountSuspended(UserFollowButton, { props: { userId: 5 }, global: { stubs } })
  await flushPromises()
  return wrapper
}

describe('UserFollowButton（CMP-261008-1704）', () => {
  beforeEach(() => {
    apiMock.mockReset()
    Object.values(notification).forEach(fn => fn.mockReset())
  })

  it('follow-state を取得して、フォロー可能ならフォローボタンを出す', async () => {
    apiMock.mockResolvedValueOnce(state(false, true, null))
    const wrapper = await mountButton()
    expect(apiMock).toHaveBeenCalledWith('/api/v1/users/5/follow-state')
    const button = wrapper.find('[data-testid="user-follow-button"]')
    expect(button.exists()).toBe(true)
    expect(button.text()).toBe('Follow')
    expect(button.attributes('disabled')).toBeUndefined()
  })

  it.each(['SELF', 'PLATFORM_ACCOUNT'])('%s ではボタンを出さない', async (reason) => {
    apiMock.mockResolvedValueOnce(state(false, false, reason))
    const wrapper = await mountButton()
    expect(wrapper.find('[data-testid="user-follow-button"]').exists()).toBe(false)
  })

  it('UNAVAILABLE はボタンを出さない（理由は出し分けない。AC-51⑤）', async () => {
    apiMock.mockResolvedValueOnce(state(false, false, 'UNAVAILABLE'))
    const wrapper = await mountButton()
    expect(wrapper.find('[data-testid="user-follow-button"]').exists()).toBe(false)
  })

  it('連打しても API は 1 回だけ', async () => {
    apiMock.mockResolvedValueOnce(state(false, true, null))
    const wrapper = await mountButton()
    let release: () => void = () => {}
    apiMock.mockImplementationOnce(() => new Promise<void>((r) => { release = r }))
    const button = wrapper.find('[data-testid="user-follow-button"]')
    await button.trigger('click')
    await button.trigger('click')
    release()
    await flushPromises()
    expect(apiMock).toHaveBeenCalledTimes(2) // follow-state + POST 1 回
    expect(wrapper.emitted('changed')).toEqual([[true]])
  })

  it('フォローは followedType=USER だけを POST し、changed(true) を通知する', async () => {
    apiMock.mockResolvedValueOnce(state(false, true, null))
    const wrapper = await mountButton()
    apiMock.mockResolvedValueOnce(undefined)
    await wrapper.find('[data-testid="user-follow-button"]').trigger('click')
    await flushPromises()
    expect(apiMock).toHaveBeenLastCalledWith('/api/v1/social/follows', {
      method: 'POST',
      body: { followedType: 'USER', followedId: 5 },
    })
    expect(wrapper.emitted('changed')).toEqual([[true]])
    expect(wrapper.find('[data-testid="user-follow-button"]').text()).toBe('Following')
  })

  it('フォロー中なら解除を DELETE し、changed(false) を通知する', async () => {
    apiMock.mockResolvedValueOnce(state(true, true, null))
    const wrapper = await mountButton()
    apiMock.mockResolvedValueOnce(undefined)
    await wrapper.find('[data-testid="user-follow-button"]').trigger('click')
    await flushPromises()
    // BE の DELETE /api/v1/social/follows は @RequestParam（クエリ）で受ける。JSON ボディでは届かない
    expect(apiMock).toHaveBeenLastCalledWith('/api/v1/social/follows?followedType=USER&followedId=5', {
      method: 'DELETE',
    })
    expect(wrapper.emitted('changed')).toEqual([[false]])
  })

  it.each([403, 404])('%i は通知を出し、follow-state を取り直す（changed は出さない）', async (status) => {
    apiMock.mockResolvedValueOnce(state(false, true, null))
    const wrapper = await mountButton()
    apiMock.mockRejectedValueOnce(apiError(status))
    apiMock.mockResolvedValueOnce(state(false, false, 'UNAVAILABLE'))
    await wrapper.find('[data-testid="user-follow-button"]').trigger('click')
    await flushPromises()
    expect(notification.error).toHaveBeenCalledTimes(1)
    expect(wrapper.emitted('changed')).toBeUndefined()
    expect(wrapper.find('[data-testid="user-follow-button"]').exists()).toBe(false)
  })
})
