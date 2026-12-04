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
}))
mockNuxtImport('useRoleAccess', () => () => ({
  isMember: { __v_isRef: true, get value() { return access.isMember } },
  isAdminOrDeputy: { __v_isRef: true, get value() { return access.isAdminOrDeputy } },
  canManageScope: { __v_isRef: true, get value() { return access.canManageScope } },
  loadPermissions: vi.fn(),
}))

const ListStub = defineComponent({
  name: 'BlogPostList',
  props: { scopeType: String, scopeId: String, canCreate: Boolean, canManage: Boolean },
  setup(props) {
    return () => h('div', { 'data-testid': 'list', 'data-can-manage': String(props.canManage) })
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

  it('スコープの ADMIN/DEPUTY_ADMIN には canManage を渡す', async () => {
    access.canManageScope = true
    const wrapper = await mountSuspended(page, { route, global: { stubs } })
    await flushPromises()
    expect(wrapper.get('[data-testid="list"]').attributes('data-can-manage')).toBe('true')
  })
})
