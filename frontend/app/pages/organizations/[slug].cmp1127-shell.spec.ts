// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import OrgShell from './[slug].vue'
import SupportersPage from './[slug]/supporters.vue'
import { useOrgShellContext } from '~/composables/useOrgShellContext'

/**
 * CMP-261010-1127 AC-1127-27・30・36: 組織の親シェル＋子ルート（サポーター管理）の結合。
 *
 * 親シェルが provide した状態で子を mount し、タブ・子ページの判定が一致することを確かめる。
 * - タブ「サポーター」は、開放中（filterAvailable）・canManageScope・管理者レンズのときに出す（supporterEnabled は条件から外す）。
 * - 子ページ `supporters.vue` の canView も canManageScope（DEPUTY_ADMIN は入れる・SYSTEM_ADMIN 単独は入れない）。
 * - コンテキストは `canManageScope` と `reloadDetail()`（詳細だけを取り直して結果を返す。組織は fetchOrg の結果）を持つ。
 */
type Mode = 'deputy' | 'sysadmin' | 'member'
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  navigate: vi.fn(),
  resolve: vi.fn(),
  fetchOrg: vi.fn(),
  states: new Map<string, unknown>(),
  mode: { value: 'deputy' as 'deputy' | 'sysadmin' | 'member' },
  gateOpen: { value: true },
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
  // サポーター受け入れ OFF・サポーター 0 人（タブ・子ページの条件に supporterEnabled と人数を使わないことの確認）
  org: ref({ id: 'a', slug: 'a', numericId: 1, basicInfo: { name: 'A' }, visibility: { visibility: 'PUBLIC', supporterEnabled: false }, metadata: { version: 3 }, social: { supporterCount: 0 } }),
  orgTeams: ref([]), orgTeamsError: ref(null), orgTeamsLoading: ref(false), permissionGroups: ref([]),
  loading: ref(false), detailDenied: ref(false),
  joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false), joinRequestWithdrawLoading: ref(false),
  showLeaveConfirm: ref(false),
  fetchOrg: mocks.fetchOrg, fetchOrgTeams: async () => {}, fetchPermissionGroups: async () => {},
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
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useScopeLabels', () => () => ({ templateLabel: {}, visibilityLabel: {} }))
mockNuxtImport('useRoleAccess', () => () => {
  const m: Mode = mocks.mode.value
  return {
    roleName: ref(m === 'deputy' ? 'DEPUTY_ADMIN' : m === 'sysadmin' ? 'SYSTEM_ADMIN' : 'MEMBER'),
    roleResolved: ref(true),
    roleLoadFailed: ref(false),
    permissions: ref([]),
    loading: ref(false),
    // SYSTEM_ADMIN 単独: isAdmin は true（運営の判定）だが、当該組織の ADMIN/DEPUTY の割当は無い（canManageScope=false）
    isAdmin: ref(m === 'sysadmin'),
    isScopeAdmin: ref(false),
    canGrantAdminOnlyPermissions: ref(false),
    canGrantAdminOnlyPermissionsConfirmed: ref(false),
    isAdminOrDeputy: ref(m !== 'member'),
    canManageScope: ref(m === 'deputy'),
    can: () => false,
    loadPermissions: async () => ({ ok: true }),
  }
})
mockNuxtImport('useDashboardWidgetVisibility', () => () => ({ settings: ref([]), fetch: async () => {} }))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({ error: ref(null), isVisible: () => true }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => mocks.gateOpen.value))
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: (to: string) => mocks.gateOpen.value || !to.endsWith('/supporters'),
  filterAvailable: <T>(items: readonly T[], to: (item: T) => string) =>
    items.filter(item => mocks.gateOpen.value || !to(item).endsWith('/supporters')),
}))
mockNuxtImport('useScopeFollowWiring', () => () => ({
  followStatus: ref('NONE'),
  followLoading: ref(false),
  followPermissionSyncError: ref(false),
  showCancelSupporterConfirm: ref(false),
  fetchFollowStatus: vi.fn(),
}))
mockNuxtImport('useJoinRequestSelfStatus', () => () => ({ joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false) }))

interface TabLike { key: string, visible?: boolean }
const captured = { tabs: [] as TabLike[] }
const Shell = defineComponent({
  props: ['tabs'],
  setup: (props, { slots }) => () => {
    captured.tabs = (props.tabs ?? []) as TabLike[]
    return h('section', [slots.header?.(), slots.default?.()])
  },
})
/** 子ルート: コンテキストの中身を書き出すプローブ＋実物のサポーター管理ページ。 */
const ctxOut: { value: ReturnType<typeof useOrgShellContext> | null } = { value: null }
const Probe = defineComponent({
  setup() {
    const ctx = useOrgShellContext()
    ctxOut.value = ctx
    return () => h('div', { 'data-testid': 'ctx-probe', 'data-can-manage': String((ctx as unknown as { canManageScope?: { value: boolean } }).canManageScope?.value) })
  },
})
const ChildRoute = defineComponent({ setup: () => () => h('div', [h(Probe), h(SupportersPage)]) })

function mountShell() {
  return mount(OrgShell, {
    global: {
      stubs: {
        ScopePageShell: Shell,
        OrgPageHeader: true,
        ScopeNotFound: true,
        NuxtPage: ChildRoute,
        NuxtLink: true,
        LoadingBounce: true,
        Button: true,
        Dialog: true,
        MemberPermissionSetupDialog: true,
        DashboardErrorState: true,
        SupporterManagementPanel: { template: '<div data-testid="supporter-panel" />' },
      },
    },
  })
}
async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}
const supportersTabVisible = () => {
  const tab = captured.tabs.find(t => t.key === 'supporters')
  return !!tab && tab.visible !== false
}

beforeEach(() => {
  mocks.states.clear()
  vi.clearAllMocks()
  mocks.route.current = reactive({})
  Object.assign(mocks.route.current, { path: '/organizations/a/supporters', fullPath: '/organizations/a/supporters', params: { slug: 'a' }, query: {}, hash: '' })
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.fetchOrg.mockResolvedValue('ok')
  mocks.mode.value = 'deputy'
  mocks.gateOpen.value = true
  captured.tabs = []
  ctxOut.value = null
})

describe('AC-1127-30 / 36: 組織のタブ・子ページ・直リンクの判定が一致する', () => {
  it('DEPUTY_ADMIN（canManageScope）・開放中・supporterEnabled=false・サポーター 0 人でも、タブ「サポーター」が出て、子ページで管理パネルが開く', async () => {
    const w = mountShell()
    await settle()
    expect(supportersTabVisible()).toBe(true)
    expect(w.find('[data-testid="supporter-panel"]').exists()).toBe(true)
    expect(mocks.navigate).not.toHaveBeenCalledWith('/organizations/a')
    w.unmount()
  })

  it('SYSTEM_ADMIN 単独は、タブにも子ページ（直リンク）にも管理パネルが出ない', async () => {
    mocks.mode.value = 'sysadmin'
    const w = mountShell()
    await settle()
    expect(supportersTabVisible()).toBe(false)
    expect(w.find('[data-testid="supporter-panel"]').exists()).toBe(false)
    w.unmount()
  })

  it('閉鎖中は DEPUTY_ADMIN でもタブを出さない', async () => {
    mocks.gateOpen.value = false
    const w = mountShell()
    await settle()
    expect(supportersTabVisible()).toBe(false)
    w.unmount()
  })
})

describe('AC-1127-25 / 27: 組織シェルのコンテキスト', () => {
  it('canManageScope を子へ渡す', async () => {
    const w = mountShell()
    await settle()
    expect(w.get('[data-testid="ctx-probe"]').attributes('data-can-manage')).toBe('true')
    w.unmount()
  })

  it.each(['ok', 'failed', 'denied', 'stale'] as const)('reloadDetail() は詳細だけを取り直し、fetchOrg の結果（%s）を返す', async (result) => {
    const w = mountShell()
    await settle()
    mocks.fetchOrg.mockClear()
    mocks.fetchOrg.mockResolvedValueOnce(result)
    const reload = (ctxOut.value as unknown as { reloadDetail?: () => Promise<string> } | null)?.reloadDetail
    expect(typeof reload).toBe('function')
    await expect(reload!()).resolves.toBe(result)
    expect(mocks.fetchOrg).toHaveBeenCalledTimes(1)
    w.unmount()
  })
})
