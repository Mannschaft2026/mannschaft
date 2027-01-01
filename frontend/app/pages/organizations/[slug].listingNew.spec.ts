// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import OrgShell from './[slug].vue'

// CMP-261005-2105 AC-25: 親シェルの権限（MANAGE_RECRUITMENTS）がヘッダーの canCreateListing へ渡ることを固定する。
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  getTeam: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  error: vi.fn(),
  followFetch: vi.fn(),
  states: new Map<string, unknown>(),
  perms: { value: [] as string[] },
  resolved: { value: true },
  /** me/permissions の canManageRecruitments（BE の募集管理の門の値）。null は返さない旧 BE（MANAGE_RECRUITMENTS の保有で代用）。 */
  gate: { value: null as boolean | null },
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
vi.mock('~/components/OrganizationSidebar.vue', () => ({ default: { template: '<div />' } }))
mockNuxtImport('useRoute', () => () => mocks.route.current)
mockNuxtImport('useState', () => <T>(key: string, init?: () => T) => {
  if (!mocks.states.has(key)) mocks.states.set(key, ref(init?.()))
  return mocks.states.get(key)
})
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('useOrgDetail', () => () => ({
  org: ref({ slug: 'a', numericId: 1, basicInfo: { name: 'A' } }),
  orgTeams: ref([]), orgTeamsError: ref(null), orgTeamsLoading: ref(false), permissionGroups: ref([]),
  loading: ref(false), detailDenied: ref(false),
  joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false), joinRequestWithdrawLoading: ref(false),
  showLeaveConfirm: ref(false),
  fetchOrg: async () => {}, fetchOrgTeams: async () => {}, fetchPermissionGroups: async () => {},
  fetchJoinRequestStatus: async () => {}, applyJoinRequest: async () => {}, withdrawJoinRequest: async () => {},
  leaveOrganization: async () => {},
}))
mockNuxtImport('useOrgHierarchy', () => () => ({
  ancestors: ref([]), children: ref([]), loading: ref(false), childrenHasNext: ref(false),
  fetchAncestors: async () => {}, fetchChildren: async () => {},
}))
mockNuxtImport('useOrganizationApi', () => () => ({
  followOrganization: vi.fn(), unfollowOrganization: vi.fn(), getFollowStatus: vi.fn(),
  getMemberSubtabVisibility: vi.fn().mockResolvedValue({ data: {} }),
}))
mockNuxtImport('useOrganizationModuleApi', () => () => ({ getOrganizationModules: async () => [] }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.error }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useScopeLabels', () => () => ({ templateLabel: {}, visibilityLabel: {} }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('MEMBER'),
  roleResolved: ref(mocks.resolved.value),
  roleLoadFailed: ref(false),
  permissions: ref([]),
  loading: ref(false),
  isAdmin: ref(false),
  isScopeAdmin: ref(false),
  canGrantAdminOnlyPermissions: ref(false),
  isAdminOrDeputy: ref(false),
  canManageScope: ref(false),
  // useRoleAccess#canManageRecruitments の契約: 未確定は false、門の値があればそれ、無ければ MANAGE_RECRUITMENTS の保有（CMP-261217-1436）
  canManageRecruitments: ref(mocks.resolved.value && (mocks.gate.value ?? mocks.perms.value.includes('MANAGE_RECRUITMENTS'))),
  can: (p: string) => mocks.perms.value.includes(p),
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useDashboardWidgetVisibility', () => () => ({ settings: ref([]), fetch: async () => {} }))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({ error: ref(null), isVisible: () => true }))
// 先行リリースの閉鎖は開（フォロー・サポーターは範囲外機能。陣 A4-2 T5）。本 spec はシェルの取得・出し分けを見るので、
// 閉鎖判定と導線の絞り込みは従来どおり全て通す（閉鎖中の挙動は useScopeFollowWiring.closure.spec.ts ほか）。
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => true))
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: () => true,
  filterAvailable: <T>(items: readonly T[]) => [...items],
}))
mockNuxtImport('useScopeFollowWiring', () => () => ({
  followStatus: ref('NONE'),
  followLoading: ref(false),
  followPermissionSyncError: ref(false),
  showCancelSupporterConfirm: ref(false),
  fetchFollowStatus: mocks.followFetch,
}))
mockNuxtImport('useJoinRequestSelfStatus', () => () => ({
  joinRequestStatus: ref('NONE'),
  joinRequestLoading: ref(false),
}))

const Shell = defineComponent({
  setup: (_, { slots }) => () => h('section', [slots.header?.(), slots.default?.()]),
})
const NotFound = defineComponent({ setup: () => () => h('div', { 'data-testid': 'scope-not-found' }) })
const Page = defineComponent({ setup: () => () => h('div', { 'data-testid': 'child-page' }) })

function setRoute(path: string, slug = 'a') {
  Object.assign(mocks.route.current, { path, params: { slug }, query: {}, hash: '' })
}
async function settle() {
  await flushPromises()
  await nextTick()
}
const HeaderStub = defineComponent({
  props: ['canCreateListing'],
  setup: (props) => () => h('div', { 'data-testid': 'header', 'data-can-create': String(props.canCreateListing) }),
})
function mountShell() {
  return mount(OrgShell, {
    global: {
      stubs: {
        ScopePageShell: Shell,
        OrgPageHeader: HeaderStub,
        ScopeNotFound: NotFound,
        NuxtPage: Page,
        NuxtLink: true,
        LoadingBounce: true,
        Button: true,
        Dialog: true,
        MemberPermissionSetupDialog: true,
        DashboardErrorState: true,
      },
    },
  })
}

beforeEach(() => {
  mocks.states.clear()
  vi.clearAllMocks()
  mocks.route.current = reactive({})
  setRoute('/organizations/a/bulletin')
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
    mocks.perms.value = []
  mocks.resolved.value = true
  mocks.gate.value = null
})

describe('組織の親シェルの権限からヘッダーの canCreateListing への接続（AC-25）', () => {
  it('MANAGE_RECRUITMENTS 保有ならヘッダーへ true を渡す', async () => {
    mocks.perms.value = ['MANAGE_RECRUITMENTS']
    const w = mountShell()
    await settle()
    expect(w.get('[data-testid="header"]').attributes('data-can-create')).toBe('true')
    w.unmount()
  })

  it('権限が無ければ false を渡す', async () => {
    mocks.perms.value = ['MANAGE_CONTENT']
    const w = mountShell()
    await settle()
    expect(w.get('[data-testid="header"]').attributes('data-can-create')).toBe('false')
    w.unmount()
  })

  it('CMP-261217-1436: 権限の一覧に MANAGE_RECRUITMENTS があっても、BE の門が通さない（在籍していない ADMIN 等）なら false を渡す', async () => {
    mocks.perms.value = ['MANAGE_RECRUITMENTS']
    mocks.gate.value = false
    const w = mountShell()
    await settle()
    expect(w.get('[data-testid="header"]').attributes('data-can-create')).toBe('false')
    w.unmount()
  })

  it('権限が未確定のあいだは保有していても false を渡す', async () => {
    mocks.perms.value = ['MANAGE_RECRUITMENTS']
    mocks.resolved.value = false
    const w = mountShell()
    await settle()
    expect(w.get('[data-testid="header"]').attributes('data-can-create')).toBe('false')
    w.unmount()
  })
})
