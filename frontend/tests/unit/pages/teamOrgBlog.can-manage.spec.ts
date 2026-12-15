// @vitest-environment nuxt
// CMP-261202-1046: チーム・組織のブログ一覧へ渡す canManage は、BE の書込判定（スコープの user_roles の
// ADMIN/DEPUTY_ADMIN）と同じ canManageScope を使う。isAdminOrDeputy は SYSTEM_ADMIN も true になるため使わない。
import { describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import TeamBlogPage from '~/pages/teams/[slug]/blog.vue'
import OrgBlogPage from '~/pages/organizations/[slug]/blog.vue'

const access = vi.hoisted(() => ({
  isMember: true,
  /** SYSTEM_ADMIN だけを持つ人: isAdminOrDeputy は true、スコープの管理者ではない */
  isAdminOrDeputy: true,
  canManageScope: false,
  isScopeAdmin: false,
  permissions: [] as string[],
}))
mockNuxtImport('useRoleAccess', () => () => ({
  isMember: { __v_isRef: true, get value() { return access.isMember } },
  isAdminOrDeputy: { __v_isRef: true, get value() { return access.isAdminOrDeputy } },
  canManageScope: { __v_isRef: true, get value() { return access.canManageScope } },
  isScopeAdmin: { __v_isRef: true, get value() { return access.isScopeAdmin } },
  can: (p: string) => access.permissions.includes(p),
  loadPermissions: vi.fn(),
}))

const ListStub = defineComponent({
  name: 'BlogPostList',
  props: { scopeType: String, scopeId: String, canCreate: Boolean, canManage: Boolean, canManageTags: { type: Boolean, default: undefined } },
  setup(props) {
    return () => h('div', {
      'data-testid': 'list',
      'data-can-manage': String(props.canManage),
      'data-can-manage-tags': String(props.canManageTags),
    })
  },
})
const stubs = { BlogPostList: ListStub, PageHeader: true }

describe.each([
  ['チーム', TeamBlogPage, '/teams/t1/blog'],
  ['組織', OrgBlogPage, '/organizations/o1/blog'],
])('%sのブログ一覧の canManage', (_name, page, route) => {
  it('SYSTEM_ADMIN だけを持つ人（スコープの管理者でない）には canManage を渡さない', async () => {
    access.canManageScope = false
    const wrapper = await mountSuspended(page, { route, global: { stubs } })
    await flushPromises()
    expect(wrapper.get('[data-testid="list"]').attributes('data-can-manage')).toBe('false')
  })

  it('スコープの ADMIN には canManage（直接書込）を渡す', async () => {
    access.canManageScope = true
    access.isScopeAdmin = true
    access.permissions = []
    const wrapper = await mountSuspended(page, { route, global: { stubs } })
    await flushPromises()
    expect(wrapper.get('[data-testid="list"]').attributes('data-can-manage')).toBe('true')
    expect(wrapper.get('[data-testid="list"]').attributes('data-can-manage-tags')).toBe('true')
  })

  // CMP-261207-0832: DEPUTY_ADMIN が記事を直接書けるのは MANAGE_CONTENT を持つときだけ
  it('MANAGE_CONTENT を持つ DEPUTY_ADMIN には canManage を渡す', async () => {
    access.canManageScope = true
    access.isScopeAdmin = false
    access.permissions = ['MANAGE_CONTENT']
    const wrapper = await mountSuspended(page, { route, global: { stubs } })
    await flushPromises()
    expect(wrapper.get('[data-testid="list"]').attributes('data-can-manage')).toBe('true')
  })

  it('MANAGE_CONTENT を持たない DEPUTY_ADMIN には canManage を渡さない（タグ管理 canManageTags は渡す）', async () => {
    access.canManageScope = true
    access.isScopeAdmin = false
    access.permissions = []
    const wrapper = await mountSuspended(page, { route, global: { stubs } })
    await flushPromises()
    expect(wrapper.get('[data-testid="list"]').attributes('data-can-manage')).toBe('false')
    expect(wrapper.get('[data-testid="list"]').attributes('data-can-manage-tags')).toBe('true')
  })
})
