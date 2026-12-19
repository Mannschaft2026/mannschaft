import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, reactive, ref } from 'vue'
import FollowerList from '~/components/social/FollowerList.vue'
import HandlePage from '~/pages/social/[handle].vue'

const api = vi.hoisted(() => ({ self: vi.fn(), following: vi.fn(), followers: vi.fn(), profile: vi.fn(), error: vi.fn() }))
const route = reactive({ params: { handle: 'first' } })
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useExtendedScopeOpen', () => () => ref(false))
mockNuxtImport('useSocialProfileApi', () => () => ({
  listFollowing: api.self, listFollowers: api.self, getUserFollowing: api.following,
  getUserFollowers: api.followers, getByHandle: api.profile,
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleError: api.error }))
mockNuxtImport('useNotification', () => () => ({ error: api.error }))
const RowLink = defineComponent({ props: ['to'], template: '<a :href="to"><slot /></a>' })
const Retry = defineComponent({ emits: ['retry'], template: '<button data-test="error" @click="$emit(\'retry\')">retry</button>' })
const Button = defineComponent({ props: ['label', 'loading'], emits: ['click'], template: '<button :disabled="loading" @click="$emit(\'click\')">{{ label }}</button>' })
const stubs = { GuardedLink: RowLink, NuxtLink: RowLink, PageLoading: true, LoadingBounce: true,
  DashboardErrorState: Retry, DashboardEmptyState: { template: '<div data-test="empty" />' }, Button }
const actor = { id: 31, followerType: 'USER', followerId: 501, followedType: 'USER', followedId: 99,
  createdAt: '2026-11-20T12:00:00', displayName: '対象側の相手', avatarUrl: null, handle: 'actor', slug: null }
const terminal = { data: [actor], meta: { nextCursor: null } }
beforeEach(() => {
  for (const fn of Object.values(api)) fn.mockReset()
  route.params.handle = 'first'
  api.self.mockResolvedValue({ data: [], meta: { nextCursor: null } })
  api.following.mockResolvedValue(terminal)
  api.followers.mockResolvedValue(terminal)
})

describe('handle画面から対象利用者の一覧へ接続する', () => {
  it('profile.id=7/userId=99/actor=501を混同せずリンクと部品へuserIdを渡す', async () => {
    api.profile.mockResolvedValue({ id: 7, userId: 99, handle: 'first', displayName: '対象', followingCount: 1, followerCount: 1 })
    const ListStub = defineComponent({ props: ['userId'], template: '<div data-test="target">{{ userId }}</div>' })
    const Slot = { template: '<div><slot /></div>' }
    const wrapper = mount(HandlePage, { global: { mocks: { $t: (key: string) => key }, stubs: {
      ...stubs, FollowerList: ListStub, Tabs: Slot, TabList: Slot, Tab: Slot, TabPanels: Slot, TabPanel: Slot,
    } } })
    await flushPromises()
    expect(wrapper.findAll('a').map(a => a.attributes('href'))).toEqual(['/users/99/followers', '/users/99/following'])
    expect(wrapper.findAll('[data-test="target"]').map(node => node.text())).toEqual(['99', '99'])
  })

  it.each(['following', 'followers'] as const)('%sはotherAPIへ対象IDを渡し、selfへfallbackしない', async (mode) => {
    const wrapper = mount(FollowerList, { props: { mode, userId: 99 }, global: { stubs, mocks: { $t: (key: string) => key } } })
    await flushPromises()
    expect(api[mode]).toHaveBeenCalledWith(99, { size: 20 })
    expect(api.self).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('対象側の相手')
  })

  it('対象切替後に旧取得が返っても新対象の行とcursorを上書きしない', async () => {
    let finishOld!: (value: typeof terminal) => void
    api.followers.mockReturnValueOnce(new Promise(resolve => { finishOld = resolve }))
      .mockResolvedValueOnce({ data: [{ ...actor, id: 32, displayName: '新対象' }], meta: { nextCursor: null } })
    const wrapper = mount(FollowerList, { props: { mode: 'followers', userId: 99 }, global: { stubs, mocks: { $t: (key: string) => key } } })
    await wrapper.setProps({ userId: 100 })
    await flushPromises()
    finishOld(terminal)
    await flushPromises()
    expect(wrapper.text()).toContain('新対象')
    expect(wrapper.text()).not.toContain('対象側の相手')
    expect(api.followers).toHaveBeenLastCalledWith(100, { size: 20 })
  })

  it('初回失敗から再試行し、追加失敗は行と同cursorを保持する', async () => {
    api.followers.mockRejectedValueOnce({ statusCode: 503 })
      .mockResolvedValueOnce({ data: [actor], meta: { nextCursor: 'position' } })
      .mockRejectedValueOnce({ statusCode: 503 })
      .mockResolvedValueOnce({ data: [{ ...actor, id: 32, displayName: '次の相手' }], meta: { nextCursor: null } })
    const wrapper = mount(FollowerList, { props: { mode: 'followers', userId: 99 }, global: { stubs, mocks: { $t: (key: string) => key } } })
    await flushPromises()
    expect(wrapper.find('[data-test="error"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="empty"]').exists()).toBe(false)
    await wrapper.find('[data-test="error"]').trigger('click')
    await flushPromises()
    const more = () => wrapper.findAll('button').find(button => button.text() === 'label.loadMore')!
    await more().trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('対象側の相手')
    expect(more().attributes('disabled')).toBeUndefined()
    await more().trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('次の相手')
    expect(api.followers.mock.calls.slice(2)).toEqual([
      [99, { cursor: 'position', size: 20 }], [99, { cursor: 'position', size: 20 }],
    ])
  })
})
