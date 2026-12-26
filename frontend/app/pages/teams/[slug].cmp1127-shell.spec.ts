// @vitest-environment happy-dom
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import TeamShell from './[slug].vue'
import SupportersPage from './[slug]/supporters.vue'
import { useTeamShellContext } from '~/composables/useTeamShellContext'

/**
 * CMP-261010-1127 AC-1127-27・30・36: チームの親シェル＋子ルート（サポーター管理）の結合。
 *
 * - タブ「サポーター」は、開放中（filterAvailable）・canManageScope・管理者レンズのときに出す（supporterEnabled は条件から外す）。
 * - 子ページ `supporters.vue` の canView も canManageScope（SYSTEM_ADMIN 単独は入れない）。
 * - コンテキストの `reloadDetail()` は詳細だけを取り直し、fetchTeam の結果（ok／denied／failed／stale）を返す
 *   （既存の refresh は結果を捨てているので使わない）。
 */
type Mode = 'deputy' | 'sysadmin'
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  getTeam: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  states: new Map<string, unknown>(),
  mode: { value: 'deputy' as 'deputy' | 'sysadmin' },
  gateOpen: { value: true },
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
vi.mock('~/components/TeamSidebar.vue', () => ({ default: { template: '<div />' } }))
mockNuxtImport('useRoute', () => () => mocks.route.current)
mockNuxtImport('useState', () => <T>(key: string, init?: () => T) => {
  if (!mocks.states.has(key)) mocks.states.set(key, ref(init?.()))
  return mocks.states.get(key)
})
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getPublicFlags: async () => [] }))
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useScopeLabels', () => () => ({ templateLabel: {}, visibilityLabel: {} }))
mockNuxtImport('useRoleAccess', () => () => {
  const m: Mode = mocks.mode.value
  return {
    roleName: ref(m === 'deputy' ? 'DEPUTY_ADMIN' : 'SYSTEM_ADMIN'),
    roleResolved: ref(true),
    roleLoadFailed: ref(false),
    permissions: ref([]),
    loading: ref(false),
    isAdmin: ref(m === 'sysadmin'),
    isScopeAdmin: ref(false),
    canGrantAdminOnlyPermissions: ref(false),
    isAdminOrDeputy: ref(true),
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
  fetchFollowStatus: vi.fn(async () => ({ data: [] })),
}))
mockNuxtImport('useJoinRequestSelfStatus', () => () => ({ joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false) }))
mockNuxtImport('useModuleApi', () => () => ({ getTeamModules: vi.fn(async () => ({ data: [] })) }))

interface TabLike { key: string, visible?: boolean }
const captured = { tabs: [] as TabLike[] }
const Shell = defineComponent({
  props: ['tabs'],
  setup: (props, { slots }) => () => {
    captured.tabs = (props.tabs ?? []) as TabLike[]
    return h('section', [slots.header?.(), slots.default?.()])
  },
})
const ctxOut: { value: ReturnType<typeof useTeamShellContext> | null } = { value: null }
const Probe = defineComponent({
  setup() {
    ctxOut.value = useTeamShellContext()
    return () => h('div', { 'data-testid': 'ctx-probe' })
  },
})
const ChildRoute = defineComponent({ setup: () => () => h('div', [h(Probe), h(SupportersPage)]) })

function teamBody() {
  return { data: { slug: 'a', id: 'a', numericId: 1, basicInfo: { name: 'A' }, visibility: { visibility: 'PUBLIC', supporterEnabled: false }, metadata: { version: 2 }, social: { supporterCount: 0 } } }
}
function mountShell() {
  return mount(TeamShell, {
    global: {
      stubs: {
        ScopePageShell: Shell,
        TeamPageHeader: true,
        NuxtPage: ChildRoute,
        NuxtLink: true,
        LoadingBounce: true,
        Button: true,
        TeamSidebar: true,
        Dialog: true,
        MemberPermissionSetupDialog: true,
        DashboardErrorState: true,
        ScopeNotFound: true,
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
  // 詳細の拒否で描く ScopeDeniedEntry がストアを読む（CMP-261010-1128。閉鎖状態は未取得なので「見つかりません」になる）
  setActivePinia(createPinia())
  vi.clearAllMocks()
  mocks.states.clear()
  mocks.route.current = reactive({})
  Object.assign(mocks.route.current, { path: '/teams/a/supporters', fullPath: '/teams/a/supporters', params: { slug: 'a' }, query: {}, hash: '' })
  mocks.getTeam.mockResolvedValue(teamBody())
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.mode.value = 'deputy'
  mocks.gateOpen.value = true
  captured.tabs = []
  ctxOut.value = null
})

describe('AC-1127-30 / 36: チームのタブ・子ページ・直リンクの判定が一致する', () => {
  it('DEPUTY_ADMIN（canManageScope）・開放中・supporterEnabled=false・サポーター 0 人でも、タブが出て子ページで管理パネルが開く', async () => {
    const w = mountShell()
    await settle()
    expect(supportersTabVisible()).toBe(true)
    expect(w.find('[data-testid="supporter-panel"]').exists()).toBe(true)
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

describe('AC-1127-27: チームシェルの reloadDetail', () => {
  async function reload(): Promise<string> {
    const fn = (ctxOut.value as unknown as { reloadDetail?: () => Promise<string> } | null)?.reloadDetail
    expect(typeof fn).toBe('function')
    return fn!()
  }

  it('成功は ok', async () => {
    const w = mountShell()
    await settle()
    await expect(reload()).resolves.toBe('ok')
    w.unmount()
  })

  it('5xx は例外を投げずに failed', async () => {
    const w = mountShell()
    await settle()
    mocks.getTeam.mockRejectedValueOnce({ response: { status: 500 }, statusCode: 500 })
    await expect(reload()).resolves.toBe('failed')
    w.unmount()
  })

  it('403 は denied', async () => {
    const w = mountShell()
    await settle()
    mocks.getTeam.mockRejectedValueOnce({ response: { status: 403 }, statusCode: 403 })
    await expect(reload()).resolves.toBe('denied')
    w.unmount()
  })

  it('殿の補正 中-2: 再取得 A の後に後発 B を出すと A は stale', async () => {
    const w = mountShell()
    await settle()
    let resolveA!: (v: unknown) => void
    mocks.getTeam.mockReturnValueOnce(new Promise((r) => { resolveA = r }))
    mocks.getTeam.mockRejectedValueOnce({ response: { status: 503 }, statusCode: 503 })
    const a = reload()
    const b = reload()
    await expect(b).resolves.toBe('failed')
    resolveA(teamBody())
    await expect(a).resolves.toBe('stale')
    w.unmount()
  })
})
