import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent } from 'vue'
import FollowingPage from '~/pages/profile/following.vue'
import FollowersPage from '~/pages/profile/followers.vue'
import type { FollowRecord } from '~/types/social-profile'

const mocks = vi.hoisted(() => ({ list: vi.fn(), profile: vi.fn(), unfollow: vi.fn(), error: vi.fn() }))
mockNuxtImport('useSocialProfileApi', () => () => ({
  listFollowing: mocks.list, listFollowers: mocks.list, getMyProfile: mocks.profile, unfollow: mocks.unfollow,
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleError: mocks.error }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const Retry = defineComponent({ emits: ['retry'], template: '<button data-test="error" @click="$emit(\'retry\')">retry</button>' })
const MoreButton = defineComponent({ props: ['label', 'loading'], emits: ['click'], template: '<button :disabled="loading" @click="$emit(\'click\')">{{ label }}</button>' })
const Link = defineComponent({ props: ['to'], template: '<a :href="to"><slot /></a>' })
const stubs = {
  PageHeader: true, PageLoading: true, DashboardErrorState: Retry,
  DashboardEmptyState: { template: '<div data-test="empty" />' }, Button: MoreButton, GuardedLink: Link,
}
function row(id: number, following: boolean): FollowRecord {
  return { id, followerType: 'USER', followerId: following ? 1 : id + 100,
    followedType: 'USER', followedId: following ? id + 100 : 1,
    createdAt: '2026-11-20T12:00:00', displayName: `公開${id}`, avatarUrl: null, handle: `actor-${id}`, slug: null }
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.list.mockReset()
  mocks.profile.mockResolvedValue({ followingCount: 21, followerCount: 21 })
  mocks.unfollow.mockResolvedValue(undefined)
})

for (const [name, Page, following] of [['following', FollowingPage, true], ['followers', FollowersPage, false]] as const) {
  describe(name, () => {
    it('初回失敗は空と区別し、同じ取得処理を再試行して成功0件に戻る', async () => {
      mocks.list.mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce({ data: [], meta: { nextCursor: null } })
      const wrapper = mount(Page, { global: { stubs, mocks: { $t: (key: string) => key } } })
      await flushPromises()
      expect(wrapper.find('[data-test="error"]').exists()).toBe(true)
      expect(wrapper.find('[data-test="empty"]').exists()).toBe(false)
      await wrapper.find('[data-test="error"]').trigger('click')
      await flushPromises()
      expect(wrapper.find('[data-test="error"]').exists()).toBe(false)
      expect(wrapper.find('[data-test="empty"]').exists()).toBe(true)
      expect(mocks.profile).toHaveBeenCalledTimes(1)
    })

    it('表示名付き20件に追加失敗しても行/cursorを保持し、同cursor再試行で21件・終端となる', async () => {
      mocks.list.mockResolvedValueOnce({ data: Array.from({ length: 20 }, (_, i) => row(i + 1, following)), meta: { nextCursor: 'next-position' } })
        .mockRejectedValueOnce({ statusCode: 503 })
        .mockResolvedValueOnce({ data: [row(21, following)], meta: { nextCursor: null } })
      const wrapper = mount(Page, { global: { stubs, mocks: { $t: (key: string) => key } } })
      await flushPromises()
      expect(wrapper.findAll('a')).toHaveLength(20)
      expect(wrapper.findAll('a').map(link => link.attributes('href'))).toContain('/social/actor-20')
      const more = () => wrapper.findAll('button').find(button => button.text() === 'label.loadMore')!
      await more().trigger('click')
      await flushPromises()
      expect(wrapper.findAll('a')).toHaveLength(20)
      expect(more().attributes('disabled')).toBeUndefined()
      await more().trigger('click')
      await flushPromises()
      expect(mocks.list.mock.calls.slice(1)).toEqual([
        [{ cursor: 'next-position', size: 20 }], [{ cursor: 'next-position', size: 20 }],
      ])
      expect(wrapper.findAll('a')).toHaveLength(21)
      expect(wrapper.text()).toContain('公開21')
      expect(more()).toBeUndefined()
      expect(mocks.error).toHaveBeenCalledTimes(1)
    })
  })
}

describe('following解除後の再取得', () => {
  it('相手側のIDで解除し初回取得をし直して成功0件を表示する', async () => {
    mocks.list.mockResolvedValueOnce({ data: [row(1, true)], meta: { nextCursor: null } })
      .mockResolvedValueOnce({ data: [], meta: { nextCursor: null } })
    const wrapper = mount(FollowingPage, { global: { stubs, mocks: { $t: (key: string) => key } } })
    await flushPromises()
    await wrapper.findAll('button').find(button => button.text() === 'label.unfollow')!.trigger('click')
    await flushPromises()
    expect(mocks.unfollow).toHaveBeenCalledWith({ followedType: 'USER', followedId: 101 })
    expect(mocks.list.mock.calls).toEqual([[{ size: 20 }], [{ size: 20 }]])
    expect(wrapper.findAll('a')).toHaveLength(0)
    expect(wrapper.find('[data-test="empty"]').exists()).toBe(true)
  })
})
