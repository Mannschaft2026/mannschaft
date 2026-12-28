// @vitest-environment nuxt
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, ref } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import TeamDashboard from '../../../app/pages/teams/[slug]/index.vue'
import GuardedLink from '../../../app/components/GuardedLink.vue'

const state = vi.hoisted(() => ({ role: 'MEMBER', resolved: true, failed: false, gate: 'ok', slug: 'team-a', adminLens: true, visible: true, available: true }))
const visibility = vi.hoisted(() => ({ use: vi.fn() }))
vi.mock('~/composables/useScopeFeatureVisibility', () => ({ useScopeFeatureVisibility: visibility.use }))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => state.available }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: state.slug } }))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 'self' } }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: computed(() => state.gate), error: ref(null), load: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useFeatureFlagStore', () => () => ({ publicLoaded: true, isEnabled: () => false }))
mockNuxtImport('useExtendedScopeOpen', () => () => ref(false))
mockNuxtImport('useAttendancePermissions', () => () => ({ ready: ref(true), canRecordDaily: ref(false), canRecordPeriod: ref(false), loadPermissions: vi.fn() }))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    team: ref({ numericId: 42 }), displayName: ref('Team A'),
    roleName: computed(() => state.role),
    effectiveViewerRole: computed(() => !state.adminLens && ['ADMIN', 'DEPUTY_ADMIN'].includes(state.role) ? 'MEMBER' : state.role), roleResolved: computed(() => state.resolved),
    roleLoadFailed: computed(() => state.failed), adminLens: computed(() => state.adminLens), isAdminOrDeputy: ref(false),
    widgetVisibilitySettings: ref([]),
  }),
}))

async function mountPage() {
  return mountSuspended(TeamDashboard, { global: { components: { GuardedLink }, stubs: {
    NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
    ScopeDashboard: { template: '<div />' }, ScopeDeniedEntry: { template: '<div />' },
    DashboardErrorState: { template: '<div />' }, LoadingBounce: { template: '<div />' },
  } } })
}
beforeEach(() => {
  Object.assign(state, { role: 'MEMBER', resolved: true, failed: false, gate: 'ok', slug: 'team-a', adminLens: true, visible: true, available: true })
  visibility.use.mockReset().mockReturnValue({ isVisible: (key: string) => key === 'announcements' && state.visible })
})

describe('チームダッシュボード既定のお知らせ導線', () => {
  it.each(['MEMBER', 'DEPUTY_ADMIN', 'ADMIN'])('%s はウィジェット設定に依存せず一覧へ進める', async (role) => {
    state.role = role
    const wrapper = await mountPage()
    const link = wrapper.get('[data-testid="team-dashboard-announcements-link"]')
    expect(link.attributes('href')).toBe('/teams/team-a/announcements')
    expect(link.text()).toBe('teamSidebar.item.announcements')
    expect(link.classes()).toContain('min-h-11')
    expect(wrapper.get('[data-testid="team-dashboard-billing-link"]').attributes('href')).toBe('/teams/team-a/settings/billing')
    wrapper.unmount()
  })
  it.each(['PUBLIC', 'SUPPORTER', 'GUEST', 'SYSTEM_ADMIN', 'UNKNOWN'])('%s に会員向け導線を出さない', async (role) => {
    state.role = role
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="team-dashboard-announcements-link"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="team-dashboard-billing-link"]').exists()).toBe(false)
    expect(visibility.use.mock.calls[0]![2].value).toBeNull()
    wrapper.unmount()
  })
  it.each(['unresolved', 'failed', 'notFound', 'loading', 'error'])('%s の間は導線を出さない', async (mode) => {
    if (mode === 'unresolved') state.resolved = false
    else if (mode === 'failed') state.failed = true
    else state.gate = mode
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="team-dashboard-announcements-link"]').exists()).toBe(false)
    expect(visibility.use.mock.calls[0]![2].value).toBeNull()
    wrapper.unmount()
  })
  it('表示中のチームslugでリンクを作る', async () => {
    state.slug = 'team-b'
    const wrapper = await mountPage()
    expect(wrapper.get('[data-testid="team-dashboard-announcements-link"]').attributes('href')).toBe('/teams/team-b/announcements')
    wrapper.unmount()
  })
  it.each([
    ['MEMBER', true, false], ['ADMIN', true, true], ['ADMIN', false, false],
    ['DEPUTY_ADMIN', true, true], ['DEPUTY_ADMIN', false, false],
  ])('%s の管理者レンズ=%sで共通表示設定の結果に従う', async (role, adminLens, visible) => {
    Object.assign(state, { role, adminLens, visible })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="team-dashboard-announcements-link"]').exists()).toBe(visible)
    const [scopeType, slug, actualRole, memberLens] = visibility.use.mock.calls[0]!
    expect(scopeType).toBe('team')
    expect(slug.value).toBe('team-a')
    expect(actualRole.value).toBe(role)
    expect(memberLens()).toBe(!adminLens)
    expect(wrapper.find('[data-testid="team-dashboard-billing-link"]').exists()).toBe(true)
    wrapper.unmount()
  })
  it.each(['loading', 'error'])('表示設定が%sのため共通判定がfalseなら出さない', async () => {
    state.visible = false
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="team-dashboard-announcements-link"]').exists()).toBe(false)
    wrapper.unmount()
  })
  it('共通GuardedLinkが閉鎖中の到達先を出さない', async () => {
    state.available = false
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="team-dashboard-announcements-link"]').exists()).toBe(false)
    expect(wrapper.find('a[href="/teams/team-a/announcements"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
