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
    expect(button.text()).toBe('label.follow')
    expect(button.attributes('disabled')).toBeUndefined()
  })

  it.each(['SELF', 'PLATFORM_ACCOUNT'])('%s ではボタンを出さない', async (reason) => {
    apiMock.mockResolvedValueOnce(state(false, false, reason))
    const wrapper = await mountButton()
    expect(wrapper.find('[data-testid="user-follow-button"]').exists()).toBe(false)
  })

  it('UNAVAILABLE は押せない状態で出し、理由は出し分けない', async () => {
    apiMock.mockResolvedValueOnce(state(false, false, 'UNAVAILABLE'))
    const wrapper = await mountButton()
    const button = wrapper.find('[data-testid="user-follow-button"]')
    expect(button.exists()).toBe(true)
    expect(button.attributes('disabled')).toBeDefined()
    await button.trigger('click')
    expect(apiMock).toHaveBeenCalledTimes(1)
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
    expect(wrapper.find('[data-testid="user-follow-button"]').text()).toBe('label.following')
  })

  it('フォロー中なら解除を DELETE し、changed(false) を通知する', async () => {
    apiMock.mockResolvedValueOnce(state(true, true, null))
    const wrapper = await mountButton()
    apiMock.mockResolvedValueOnce(undefined)
    await wrapper.find('[data-testid="user-follow-button"]').trigger('click')
    await flushPromises()
    expect(apiMock).toHaveBeenLastCalledWith('/api/v1/social/follows', {
      method: 'DELETE',
      body: { followedType: 'USER', followedId: 5 },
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
    expect(wrapper.find('[data-testid="user-follow-button"]').attributes('disabled')).toBeDefined()
  })
})
