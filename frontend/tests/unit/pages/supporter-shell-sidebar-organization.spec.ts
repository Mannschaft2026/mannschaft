// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref, type Ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import OrgShell from '../../../app/pages/organizations/[slug].vue'

/**
 * 試練（CMP-261226-0029）: 組織 のトップなどの枠（親シェル）が、メニューを出すロールとサイドバーへ渡す値。
 * - A-1 / A-2 / A-6 / A-7: ハンバーガーと Drawer の表示（ScopePageShell の showSidebar）
 * - A-13: サポーターになった直後・解除した直後に、再読み込みなしで切り替わる（roleName の更新に追従する）
 */
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  navigate: vi.fn(),
  resolve: vi.fn(),
  fetchOrg: vi.fn(),
  states: new Map<string, unknown>(),
  role: { ref: null as unknown as Ref<string | null> },
  loadFailed: { ref: null as unknown as Ref<boolean> },
  followSyncError: { ref: null as unknown as Ref<boolean> },
  roleLoading: { ref: null as unknown as Ref<boolean> },
  followReloading: { ref: null as unknown as Ref<boolean> },
  loadError: { value: undefined as unknown },
  loadPermissions: vi.fn(),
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
mockNuxtImport('useOrgDetail', () => () => {
  // サポーター受け入れ OFF・サポーター 0 人（タブ・子ページの条件に supporterEnabled と人数を使わないことの確認）
  const body = () => ({ id: 'a', slug: 'a', numericId: 1, basicInfo: { name: 'A' }, visibility: { visibility: 'PUBLIC', supporterEnabled: false }, metadata: { version: 3 }, social: { supporterCount: 0 } })
  const org = ref<ReturnType<typeof body> | null>(body())
  return {
  org,
  orgTeams: ref([]), orgTeamsError: ref(null), orgTeamsLoading: ref(false), permissionGroups: ref([]),
  loading: ref(false), detailDenied: ref(false),
  joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false), joinRequestWithdrawLoading: ref(false),
  showLeaveConfirm: ref(false),
  fetchOrg: async () => { org.value = body(); return mocks.fetchOrg() }, fetchOrgTeams: async () => {}, fetchPermissionGroups: async () => {},
  fetchJoinRequestStatus: async () => {}, applyJoinRequest: async () => {}, withdrawJoinRequest: async () => {},
  leaveOrganization: async () => {},
  }
})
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
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: mocks.role.ref,
  roleResolved: ref(true),
  roleLoadFailed: mocks.loadFailed.ref,
  roleLoadError: computed(() => mocks.loadFailed.ref.value ? mocks.loadError.value : undefined),
  permissions: ref([]),
  loading: mocks.roleLoading.ref,
  isAdmin: computed(() => mocks.role.ref.value === 'ADMIN'),
  isScopeAdmin: computed(() => mocks.role.ref.value === 'ADMIN'),
  canGrantAdminOnlyPermissions: ref(false),
  canGrantAdminOnlyPermissionsConfirmed: ref(false),
  isAdminOrDeputy: computed(() => ['ADMIN', 'DEPUTY_ADMIN'].includes(mocks.role.ref.value ?? '')),
  canManageScope: ref(false),
  can: () => false,
  loadPermissions: mocks.loadPermissions,
}))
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
  followPermissionSyncError: mocks.followSyncError.ref,
  followPermissionReloading: mocks.followReloading.ref,
  showCancelSupporterConfirm: ref(false),
  fetchFollowStatus: vi.fn(),
}))
mockNuxtImport('useJoinRequestSelfStatus', () => () => ({
  joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false), withdrawLoading: ref(false),
  fetchJoinRequestStatus: async () => {}, applyJoinRequest: async () => {}, withdrawPendingJoinRequest: async () => {},
}))

const captured: { showSidebar?: boolean, sidebarProps?: Record<string, unknown> } = {}
const Shell = defineComponent({
  props: { showSidebar: Boolean, sidebarProps: { type: Object, default: () => ({}) } },
  setup: (props, { slots }) => () => {
    captured.showSidebar = props.showSidebar
    captured.sidebarProps = props.sidebarProps
    return h('section', [slots.header?.(), slots.notice?.(), slots.default?.()])
  },
})

function mountShell() {
  return mount(OrgShell, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        ScopePageShell: Shell,
        OrgPageHeader: true,
        ScopeNotFound: true,
        NuxtPage: true,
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
async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

beforeEach(() => {
  mocks.states.clear()
  vi.clearAllMocks()
  mocks.route.current = reactive({})
  Object.assign(mocks.route.current, { path: '/organizations/a', fullPath: '/organizations/a', params: { slug: 'a' }, query: {}, hash: '' })
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.fetchOrg.mockResolvedValue('ok')
  mocks.role.ref = ref<string | null>('SUPPORTER')
  mocks.loadFailed.ref = ref(false)
  mocks.followSyncError.ref = ref(false)
  mocks.roleLoading.ref = ref(false)
  mocks.followReloading.ref = ref(false)
  mocks.loadPermissions.mockResolvedValue({ ok: true })
  mocks.gateOpen.value = true
})

async function mounted(role: string | null) {
  mocks.role.ref.value = role
  const wrapper = mountShell()
  await settle()
  return wrapper
}

describe('CMP-261226-0029: トップなどの枠のメニュー', () => {
  it.each(['ADMIN', 'DEPUTY_ADMIN', 'MEMBER', 'SUPPORTER'])('A-1 / A-2 / A-7: %s にはメニューを出す', async (role) => {
    await mounted(role)
    expect(captured.showSidebar).toBe(true)
  })

  it.each(['GUEST', 'SYSTEM_ADMIN', 'OWNER', null])('A-6 / A-11: roleName=%s にはメニューを出さない', async (role) => {
    await mounted(role)
    expect(captured.showSidebar).toBe(false)
  })

  it('A-13: サポーターになった直後に出て、解除した直後に消える（再読み込みなし）', async () => {
    await mounted(null)
    expect(captured.showSidebar).toBe(false)
    mocks.role.ref.value = 'SUPPORTER'
    await settle()
    expect(captured.showSidebar).toBe(true)
    mocks.role.ref.value = null
    await settle()
    expect(captured.showSidebar).toBe(false)
  })

  it('A-9: 権限の取得に失敗したら（5xx）、枠にエラーと再試行を出し、再試行に成功したらメニューが出る', async () => {
    mocks.loadFailed.ref.value = true
    mocks.loadError.value = { response: { status: 503 } }
    const wrapper = await mounted(null)
    expect(captured.showSidebar).toBe(false)
    const error = wrapper.getComponent({ name: 'ScopeMenuLoadError' })
    expect(error.find('[data-testid="scope-menu-load-error"]').exists()).toBe(true)
    mocks.loadPermissions.mockImplementation(async () => {
      mocks.role.ref.value = 'SUPPORTER'
      mocks.loadFailed.ref.value = false
      return { ok: true }
    })
    error.vm.$emit('retry')
    await settle()
    expect(captured.showSidebar).toBe(true)
    expect(wrapper.find('[data-testid="scope-menu-load-error"]').exists()).toBe(false)
  })

  it.each([401, 403, 404])('A-9: 権限の取得が %s なら、枠にエラーを出さない', async (status) => {
    mocks.loadFailed.ref.value = true
    mocks.loadError.value = { response: { status } }
    const wrapper = await mounted(null)
    expect(wrapper.find('[data-testid="scope-menu-load-error"]').exists()).toBe(false)
  })

  it('A-9: 解除直後の権限の取り直しの失敗をヘッダーが出している間は、枠のエラーを重ねない（消えたら出す）', async () => {
    mocks.loadFailed.ref.value = true
    mocks.loadError.value = { response: { status: 503 } }
    mocks.followSyncError.ref.value = true
    const wrapper = await mounted(null)
    expect(wrapper.find('[data-testid="scope-menu-load-error"]').exists()).toBe(false)
    mocks.followSyncError.ref.value = false
    await settle()
    expect(wrapper.find('[data-testid="scope-menu-load-error"]').exists()).toBe(true)
  })

  it('A-13: 登録直後に裏で権限を取り直す間は本文を読み込み表示へ戻さず、開いているタブのページを残す。ほかの取り直しは従来どおり読み込み表示', async () => {
    const wrapper = await mounted(null)
    const page = wrapper.get('nuxt-page-stub').element
    mocks.followReloading.ref.value = true
    mocks.roleLoading.ref.value = true
    await settle()
    expect(wrapper.find('loading-bounce-stub').exists()).toBe(false)
    mocks.role.ref.value = 'SUPPORTER'
    mocks.roleLoading.ref.value = false
    mocks.followReloading.ref.value = false
    await settle()
    expect(captured.showSidebar).toBe(true)
    expect(wrapper.get('nuxt-page-stub').element).toBe(page)
    mocks.roleLoading.ref.value = true
    await settle()
    expect(wrapper.find('loading-bounce-stub').exists()).toBe(true)
  })
})
