// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref, type Component } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import TeamBulletin from '~/pages/teams/[slug]/bulletin.vue'
import OrgBulletin from '~/pages/organizations/[slug]/bulletin.vue'

/**
 * 掲示板の他人の添付の削除は、TEAM・ORG では ADMIN か MANAGE_CONTENT 付き DEPUTY だけ（CMP-261216-0922 AC-24）。
 * ピン・ロック・他人のスレッド削除・「保管庫へ」・保管庫の管理（can-manage）も、BE の requireManageContent と同じ
 * 「ADMIN か、MANAGE_CONTENT を明示付与された DEPUTY」で出す（権限グループの無い DEPUTY は BE が 403）。
 */
const mocks = vi.hoisted(() => ({ role: null as unknown }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoute', () => () => ({ path: '/x', params: { slug: 'a' }, query: {} }))
mockNuxtImport('useRoleAccess', () => () => mocks.role)
mockNuxtImport('useBulletinApi', () => () => ({ getScopedThread: vi.fn() }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn() }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))

const List = defineComponent({
  name: 'BulletinThreadList', props: ['canManage'], emits: ['select'],
  setup: (_, { emit }) => () => h('button', { 'data-testid': 'open', onClick: () => emit('select', { id: 1 }) }),
})
const Detail = defineComponent({ name: 'BulletinThreadDetail', props: ['canManage', 'canDeleteOthersAttachments'], template: '<div />' })
const Archive = defineComponent({ name: 'BulletinArchiveView', props: ['canManage'], template: '<div />' })

beforeEach(() => vi.clearAllMocks())

describe.each([
  { name: 'TEAM', page: TeamBulletin as Component },
  { name: 'ORGANIZATION', page: OrgBulletin as Component },
])('$name 掲示板の管理の資格（他人の添付の削除・ピン・ロック・スレッド削除・保管庫）', ({ page }) => {
  it.each([
    { who: 'ADMIN', isScopeAdmin: true, canManageScope: true, permissions: [], expected: true },
    { who: 'MANAGE_CONTENT 付き DEPUTY', isScopeAdmin: false, canManageScope: true, permissions: ['MANAGE_CONTENT'], expected: true },
    { who: 'MANAGE_CONTENT 無し DEPUTY', isScopeAdmin: false, canManageScope: true, permissions: [], expected: false },
    { who: 'MEMBER', isScopeAdmin: false, canManageScope: false, permissions: [], expected: false },
  ])('$who → $expected', async ({ isScopeAdmin, canManageScope, permissions, expected }) => {
    mocks.role = {
      isAdminOrDeputy: ref(canManageScope), isMember: ref(true), roleLoadFailed: ref(false),
      isScopeAdmin: ref(isScopeAdmin), canManageScope: ref(canManageScope),
      can: (permission: string) => permissions.includes(permission as never),
      loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
    }
    const wrapper = mount(page, {
      global: {
        stubs: {
          PageHeader: true, PageLoading: true, BulletinThreadList: List, BulletinArchiveView: Archive,
          BulletinThreadForm: true, BulletinThreadDetail: Detail, DashboardErrorState: true,
        },
      },
    })
    await flushPromises()
    expect(wrapper.findComponent(List).props('canManage')).toBe(expected)
    const archiveTab = wrapper.findAll('button').find(button => button.text().includes('bulletin.tab.archive'))!
    await archiveTab.trigger('click')
    expect(wrapper.findComponent(Archive).props('canManage')).toBe(expected)
    const threadsTab = wrapper.findAll('button').find(button => button.text().includes('bulletin.tab.threads'))!
    await threadsTab.trigger('click')
    await wrapper.get('[data-testid="open"]').trigger('click')
    expect(wrapper.findComponent(Detail).props('canDeleteOthersAttachments')).toBe(expected)
    expect(wrapper.findComponent(Detail).props('canManage')).toBe(expected)
  })
})
