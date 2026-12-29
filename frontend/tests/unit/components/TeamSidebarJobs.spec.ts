import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'

vi.mock('~/composables/useScopeAdminMenuItems', () => ({ getScopeAdminMenuItems: () => [] }))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => true }))
mockNuxtImport('useAttendancePermissions', () => () => ({
  ready: ref(false), loadFailed: ref(false), loadPermissions: vi.fn(),
}))
mockNuxtImport('useSidebarAdminMenuScope', () => () => ({
  alignedNumericScopeId: ref(null), loadError: ref(null), retry: vi.fn(),
}))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default

describe('CMP-261127-1120 求人管理のサイドバー配線', () => {
  it('運営業務カテゴリから対象チームの求人管理へのリンクを共通サイドバーへ渡す', async () => {
    const wrapper = await mountSuspended(TeamSidebar, {
      props: { teamId: 'my-team' },
      global: { stubs: { BaseSidebar: true } },
    })
    const sidebar = wrapper.findComponent({ name: 'BaseSidebar' })
    expect(sidebar.props('scopeType')).toBe('team')
    expect(sidebar.props('scopeId')).toBe('my-team')
    expect(sidebar.props('categories')).toEqual(expect.arrayContaining([
      expect.objectContaining({ key: 'ops_admin', items: expect.arrayContaining([
        expect.objectContaining({
          labelKey: 'jobmatching.list.teamTitle', path: 'jobs', moduleSlug: null,
          requiredRole: 'DEPUTY_ADMIN', access: 'jobs-manage',
        }),
      ]) }),
    ]))
    wrapper.unmount()
  })
})
