// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import OrganizationShell from '../organizations/[slug].vue'
import TeamShell from './[slug].vue'
import TeamBudgetPage from './[slug]/budget.vue'
import orgRoleGuard from '~/middleware/org-role-guard'
import authMiddleware from '~/middleware/auth'
import authClientMiddleware from '~/middleware/auth.client'
import { useLoginSession } from '~/composables/useLoginSession'

/**
 * CMP-261010-1128 AC-1128-30・33・33b（FE 試練）: シェル結合。シェルの詳細拒否 → 入口 → 状態 → カード／見つかりません。
 * 入口判定の部品 ScopeDeniedEntry とその composable・カードは実物（スタブしない）で、要求は useApi() のスパイで観測する。
 *
 *   ENT-A1 経路 (a) シェル: チーム（親ルート・schedule・chat）・組織（親ルート・8 タブ）の詳細 403/404 → 入口 200 で入口カード（名前）
 *   ENT-A2 経路 (a): 入口 404・本人 PENDING → 取消カード（名前なし）／NONE → 見つかりません
 *   ENT-A3 経路 (a): 詳細 GET を useApi で取り直さない（シェルの getTeam/getOrganization 1 回だけ）
 *   ENT-A4 経路 (a): 「状態を更新」で APPROVED → シェルが詳細を取り直して通常表示（子ページ）に戻る（AC-1128-33）
 *   ENT-A5 slug 切替: 旧 slug の遅れた入口応答を捨てる
 *   ENT-B1 経路 (b) 組織の非シェル（budget・analytics）: 子の拒否 → 詳細 GET を 1 回 → 403 なら入口カード／200 なら見つかりません（入口・状態を呼ばない）
 *   ENT-B2 チームの非シェルの子の拒否（親の childNotFound）は経路 (b) に入らない（チームは子自身のゲートが経路 (c)）
 *   ENT-H1 経路 (b) をミドルウェア（org-role-guard の setRouteDenied）の拒否で通し、承認後に詳細と閲覧資格を判定し直す
 *   ENT-M1 チームの budget.vue の本文 API だけの 403/404 → 共通の拒否表示（トーストなし）
 *   ENT-M2 未ログインの直リンク → /login?redirect= → ログイン成功で元 URL → 入口カード・取消カード
 *   ENT-D  閉鎖中は入口・状態を呼ばず見つかりません
 *
 * マウント流儀は同階層の [slug].scope-not-found.spec.ts に合わせる。
 * 要求の契約（パス）は app/components/ScopeDeniedEntry.spec.ts の冒頭を参照。
 */
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  getDetail: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  error: vi.fn(),
  notifyError: vi.fn(),
  aux: vi.fn(async () => ({ data: [] })),
  featureError: { value: null as unknown },
  states: new Map<string, unknown>(),
  api: vi.fn(),
  gateOpen: { value: true },
  auth: {
    isAuthenticated: true,
    isPendingParentalConsent: false,
    isSystemAdmin: false,
    setTokens: vi.fn(),
    setUser: vi.fn(),
    syncAccountSettings: vi.fn(),
  },
  orgAdmin: { value: false },
  fiscalYears: vi.fn(),
  fiscalSummary: vi.fn(),
  // この試験は Nuxt を立てない（happy-dom）ので、ミドルウェア・ログイン処理が使う Nuxt アプリは最小の形で与える
  nuxtApp: { $i18n: { t: (key: string) => key }, $config: { public: {} }, isHydrating: false, payload: {}, hook: () => () => {}, callHook: async () => {}, runWithContext: (fn: () => unknown) => fn() },
}))
mockNuxtImport('useNuxtApp', () => () => mocks.nuxtApp)
mockNuxtImport('useRuntimeConfig', () => () => mocks.nuxtApp.$config)
mockNuxtImport('useBudgetApi', () => () => ({ getFiscalYears: mocks.fiscalYears, getSummary: mocks.fiscalSummary, createFiscalYear: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useLocale', () => () => ({ applyAccountLocale: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
vi.mock('~/components/OrganizationSidebar.vue', () => ({ default: { template: '<div />' } }))
vi.mock('~/components/TeamSidebar.vue', () => ({ default: { template: '<div />' } }))
mockNuxtImport('useRoute', () => () => mocks.route.current)
mockNuxtImport('useState', () => <T>(key: string, init?: () => T) => {
  if (!mocks.states.has(key)) mocks.states.set(key, ref(init?.()))
  return mocks.states.get(key)
})
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getDetail }))
mockNuxtImport('useOrganizationApi', () => () => ({
  getOrganization: mocks.getDetail,
  getTeamsInOrg: mocks.aux,
  getPermissionGroups: async () => ({ data: [] }),
}))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useAuthStore', () => () => mocks.auth)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.error, getFieldErrors: () => ({}) }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: mocks.notifyError, warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useScopeLabels', () => () => ({ templateLabel: {}, visibilityLabel: {} }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('MEMBER'),
  roleResolved: ref(true),
  roleLoadFailed: ref(false),
  permissions: ref([]),
  loading: ref(false),
  isAdmin: ref(mocks.orgAdmin.value),
  isScopeAdmin: ref(false),
  canGrantAdminOnlyPermissions: ref(false),
  isAdminOrDeputy: ref(false),
  canManageScope: ref(false),
  can: () => false,
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useDashboardWidgetVisibility', () => () => ({ settings: ref([]), fetch: async () => {} }))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({ error: mocks.featureError, isVisible: () => true }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => mocks.gateOpen.value))
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: () => true,
  filterAvailable: <T>(items: readonly T[]) => [...items],
}))
mockNuxtImport('useScopeFollowWiring', () => () => ({
  followStatus: ref('NONE'),
  followLoading: ref(false),
  followPermissionSyncError: ref(false),
  showCancelSupporterConfirm: ref(false),
  fetchFollowStatus: mocks.aux,
}))
mockNuxtImport('useJoinRequestSelfStatus', () => () => ({ joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false) }))
mockNuxtImport('useOrgHierarchy', () => () => ({
  ancestors: ref([]),
  children: ref([]),
  loading: ref(false),
  childrenHasNext: ref(false),
  fetchAncestors: mocks.aux,
  fetchChildren: mocks.aux,
}))
mockNuxtImport('useModuleApi', () => () => ({ getTeamModules: mocks.aux }))

const Header = defineComponent({
  props: ['displayName', 'org'],
  setup: props => () => h('div', { 'data-testid': 'shell-header' }, props.displayName ?? props.org?.basicInfo?.name),
})
const Shell = defineComponent({
  setup: (_, { slots }) => () => h('section', { 'data-testid': 'shell-tabs' }, [slots.header?.(), slots.default?.()]),
})
const ChildPage = { template: '<div data-testid="child-page" />' }
const NotFoundStub = { template: '<div data-testid="scope-not-found" />' }
const ButtonStub = {
  props: ['label', 'disabled', 'loading'],
  emits: ['click'],
  template: '<button type="button" :disabled="disabled || loading" @click="$emit(\'click\')">{{ label }}</button>',
}

type ScopePath = 'organizations' | 'teams'
function setRoute(scope: ScopePath, slug: string, tail = '') {
  const path = tail ? `/${scope}/${slug}/${tail}` : `/${scope}/${slug}`
  Object.assign(mocks.route.current, { path, fullPath: path, params: { slug }, query: {}, hash: '', meta: {} })
}
async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}
function mountShell(scope: ScopePath, childPage: object = ChildPage) {
  return mount(scope === 'organizations' ? OrganizationShell : TeamShell, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        ScopePageShell: Shell,
        PageHeader: true,
        OrgPageHeader: Header,
        TeamPageHeader: Header,
        NuxtPage: childPage,
        NuxtLink: true,
        LoadingBounce: true,
        Button: ButtonStub,
        OrganizationSidebar: true,
        TeamSidebar: true,
        Dialog: true,
        MemberPermissionSetupDialog: true,
        DashboardErrorState: { template: '<div data-testid="dashboard-error" />' },
        ScopeNotFound: NotFoundStub,
      },
    },
  })
}

const q = (id: string) => `[data-testid="${id}"]`
const denied = (status: number) => Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, response: { status } })

/** useApi の応答表（"METHOD /path" → 応答）。表に無い要求は空の成功（シェルの補助取得を壊さない）で返し、パスごとの回数で観測する。 */
let routes: Map<string, () => Promise<unknown>>
function on(method: string, path: string, fn: () => Promise<unknown>) {
  routes.set(`${method} ${path}`, fn)
}
const apiCount = (path: string, method = 'GET') => mocks.api.mock.calls.filter(c =>
  String(c[0]).split('?')[0] === path && String((c[1] as { method?: string } | undefined)?.method ?? 'GET').toUpperCase() === method).length

beforeEach(() => {
  vi.clearAllMocks()
  mocks.states.clear()
  mocks.featureError = ref(null)
  mocks.route.current = reactive({})
  mocks.gateOpen.value = true
  mocks.auth.isAuthenticated = true
  mocks.auth.setUser.mockImplementation(async () => { mocks.auth.isAuthenticated = true })
  mocks.orgAdmin.value = false
  mocks.navigate.mockReset()
  mocks.fiscalYears.mockReset().mockResolvedValue({ data: [] })
  routes = new Map()
  mocks.getDetail.mockImplementation(async (slug: string) => ({
    data: { slug, id: slug, numericId: 1, basicInfo: { name: `成功:${slug}` } },
  }))
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.api.mockImplementation(async (url: unknown, opts?: { method?: string }) => {
    const fn = routes.get(`${String(opts?.method ?? 'GET').toUpperCase()} ${String(url).split('?')[0]}`)
    return fn ? fn() : { data: [] }
  })
})

const SHELL_TAILS: Record<ScopePath, string[]> = {
  teams: ['', 'schedule', 'chat'],
  organizations: ['', 'info', 'members', 'member-teams', 'children', 'invites', 'permission-groups', 'supporters', 'join-requests'],
}
const apiBase = (scope: ScopePath, slug: string) => `/api/v1/${scope}/${slug}`

for (const scope of ['teams', 'organizations'] as const) {
  describe(`${scope} シェル: 経路 (a)（CMP-261010-1128 AC-1128-30）`, () => {
    for (const tail of SHELL_TAILS[scope]) {
      for (const status of [403, 404] as const) {
        it(`ENT-A1: /${tail || '(親ルート)'} で詳細 ${status} → 入口 200 なら入口カード（名前）。詳細 GET は取り直さない（ENT-A3）`, async () => {
          setRoute(scope, 'secret', tail)
          mocks.getDetail.mockRejectedValueOnce(denied(status))
          on('GET', `${apiBase(scope, 'secret')}/supporter-entry`, async () => ({
            data: { scopeType: scope === 'teams' ? 'TEAM' : 'ORGANIZATION', name: 'Hidden Name', followStatus: 'NONE' },
          }))
          const wrapper = mountShell(scope)
          await settle()

          expect(wrapper.find(q('supporter-entry-card')).text()).toContain('Hidden Name')
          expect(wrapper.find(q('scope-not-found')).exists()).toBe(false)
          expect(wrapper.find(q('child-page')).exists()).toBe(false)
          expect(apiCount(`${apiBase(scope, 'secret')}/supporter-entry`)).toBe(1)
          expect(apiCount(`${apiBase(scope, 'secret')}/follow/status`)).toBe(0)
          expect(apiCount(apiBase(scope, 'secret'))).toBe(0)
          expect(mocks.getDetail).toHaveBeenCalledTimes(1)
          expect(mocks.error).not.toHaveBeenCalled()
          wrapper.unmount()
        })
      }
    }

    it('ENT-A2: 入口 404・本人 PENDING → 取消カード（名前なし）、本人 NONE → 見つかりません', async () => {
      setRoute(scope, 'off')
      mocks.getDetail.mockRejectedValueOnce(denied(403))
      on('GET', `${apiBase(scope, 'off')}/supporter-entry`, async () => { throw denied(404) })
      on('GET', `${apiBase(scope, 'off')}/follow/status`, async () => ({ data: { status: 'PENDING' } }))
      const pending = mountShell(scope)
      await settle()
      expect(pending.find(q('supporter-pending-cancel-card')).exists()).toBe(true)
      expect(pending.find(q('supporter-entry-card')).exists()).toBe(false)
      pending.unmount()

      mocks.states.clear()
      mocks.getDetail.mockRejectedValueOnce(denied(403))
      on('GET', `${apiBase(scope, 'off')}/follow/status`, async () => ({ data: { status: 'NONE' } }))
      const none = mountShell(scope)
      await settle()
      expect(none.find(q('scope-not-found')).exists()).toBe(true)
      expect(none.find(q('supporter-pending-cancel-card')).exists()).toBe(false)
      expect(apiCount(`${apiBase(scope, 'off')}/supporter-entry`)).toBe(2)
      none.unmount()
    })

    it('ENT-A4: 承認待ちで「状態を更新」→ APPROVED ならシェルが詳細を取り直し、子ページを通常表示する', async () => {
      setRoute(scope, 'secret', scope === 'teams' ? '' : 'info')
      mocks.getDetail.mockRejectedValueOnce(denied(403))
      on('GET', `${apiBase(scope, 'secret')}/supporter-entry`, async () => ({
        data: { scopeType: scope === 'teams' ? 'TEAM' : 'ORGANIZATION', name: 'Hidden Name', followStatus: 'PENDING' },
      }))
      on('GET', `${apiBase(scope, 'secret')}/follow/status`, async () => ({ data: { status: 'APPROVED' } }))
      const wrapper = mountShell(scope)
      await settle()
      expect(wrapper.find(q('supporter-entry-refresh')).exists()).toBe(true)

      await wrapper.find(q('supporter-entry-refresh')).trigger('click')
      await settle()
      expect(mocks.getDetail).toHaveBeenCalledTimes(2)
      expect(wrapper.find(q('child-page')).exists()).toBe(true)
      expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
      wrapper.unmount()
    })

    it('ENT-A5: slug を x → y に切り替えたあと、x の遅れた入口応答（名前）を出さない', async () => {
      setRoute(scope, 'x')
      mocks.getDetail.mockRejectedValue(denied(403))
      let resolveX: (v: unknown) => void = () => {}
      on('GET', `${apiBase(scope, 'x')}/supporter-entry`, () => new Promise((r) => { resolveX = r }))
      on('GET', `${apiBase(scope, 'y')}/supporter-entry`, async () => { throw denied(404) })
      on('GET', `${apiBase(scope, 'y')}/follow/status`, async () => ({ data: { status: 'NONE' } }))
      const wrapper = mountShell(scope)
      await settle()
      expect(apiCount(`${apiBase(scope, 'x')}/supporter-entry`)).toBe(1)

      setRoute(scope, 'y')
      await settle()
      expect(apiCount(`${apiBase(scope, 'y')}/supporter-entry`)).toBe(1)
      expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)

      resolveX({ data: { scopeType: scope === 'teams' ? 'TEAM' : 'ORGANIZATION', name: 'Name of X', followStatus: 'NONE' } })
      await settle()
      expect(wrapper.text()).not.toContain('Name of X')
      expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
      wrapper.unmount()
    })

    it('ENT-D: 閉鎖中は詳細 403 でも入口・状態を呼ばず見つかりません（対照: 開放中は入口カード）', async () => {
      mocks.gateOpen.value = false
      setRoute(scope, 'secret')
      mocks.getDetail.mockRejectedValue(denied(403))
      on('GET', `${apiBase(scope, 'secret')}/supporter-entry`, async () => ({
        data: { scopeType: scope === 'teams' ? 'TEAM' : 'ORGANIZATION', name: 'Hidden Name', followStatus: 'NONE' },
      }))
      const closed = mountShell(scope)
      await settle()
      expect(closed.find(q('scope-not-found')).exists()).toBe(true)
      expect(apiCount(`${apiBase(scope, 'secret')}/supporter-entry`)).toBe(0)
      expect(apiCount(`${apiBase(scope, 'secret')}/follow/status`)).toBe(0)
      closed.unmount()

      mocks.states.clear()
      mocks.gateOpen.value = true
      const open = mountShell(scope)
      await settle()
      expect(open.find(q('supporter-entry-card')).exists()).toBe(true)
      open.unmount()
    })
  })
}

describe('組織シェル: 経路 (b) 非シェルルートの子の拒否（AC-1128-30）', () => {
  async function markChildDenied() {
    const { useScopeNotFound } = await import('~/composables/useScopeNotFound')
    const state = useScopeNotFound()
    state.markIfDenied(denied(403))
    return state
  }

  for (const tail of ['budget', 'analytics']) {
    it(`ENT-B1: /${tail} で子が拒否 → 詳細 GET を 1 回 → 403 なら入口カード`, async () => {
      setRoute('organizations', 'secret', tail)
      on('GET', apiBase('organizations', 'secret'), async () => { throw denied(403) })
      on('GET', `${apiBase('organizations', 'secret')}/supporter-entry`, async () => ({
        data: { scopeType: 'ORGANIZATION', name: 'Hidden Org', followStatus: 'NONE' },
      }))
      const wrapper = mountShell('organizations')
      await settle()
      const state = await markChildDenied()
      await settle()

      expect(apiCount(apiBase('organizations', 'secret'))).toBe(1)
      expect(apiCount(`${apiBase('organizations', 'secret')}/supporter-entry`)).toBe(1)
      expect(wrapper.find(q('supporter-entry-card')).text()).toContain('Hidden Org')
      expect(wrapper.find(q('child-page')).exists()).toBe(false)
      state.reset()
      wrapper.unmount()
    })

    it(`ENT-B1: /${tail} で子が拒否されても、詳細 GET が 200（閲覧できる所属者）なら入口・状態を呼ばず見つかりません`, async () => {
      setRoute('organizations', 'mine', tail)
      on('GET', apiBase('organizations', 'mine'), async () => ({ data: { id: 'mine' } }))
      on('GET', `${apiBase('organizations', 'mine')}/supporter-entry`, async () => ({
        data: { scopeType: 'ORGANIZATION', name: 'Mine', followStatus: 'APPROVED' },
      }))
      const wrapper = mountShell('organizations')
      await settle()
      const state = await markChildDenied()
      await settle()

      expect(apiCount(apiBase('organizations', 'mine'))).toBe(1)
      expect(apiCount(`${apiBase('organizations', 'mine')}/supporter-entry`)).toBe(0)
      expect(apiCount(`${apiBase('organizations', 'mine')}/follow/status`)).toBe(0)
      expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
      state.reset()
      wrapper.unmount()
    })
  }

  it('ENT-B2: チームの非シェルルートで子が拒否しても、親は入口判定へ進まない（詳細・入口・状態を呼ばない）。組織は進む', async () => {
    setRoute('teams', 'secret', 'budget')
    on('GET', `${apiBase('teams', 'secret')}/supporter-entry`, async () => ({
      data: { scopeType: 'TEAM', name: 'Hidden Team', followStatus: 'NONE' },
    }))
    const team = mountShell('teams')
    await settle()
    const teamState = await markChildDenied()
    await settle()
    expect(team.find(q('scope-not-found')).exists()).toBe(true)
    expect(mocks.api.mock.calls.filter(c => String(c[0]).startsWith('/api/v1/teams/secret'))).toEqual([])
    teamState.reset()
    team.unmount()

    // 対照: 組織の同じ状況は経路 (b) で入口判定へ進む
    mocks.states.clear()
    setRoute('organizations', 'secret', 'budget')
    on('GET', apiBase('organizations', 'secret'), async () => { throw denied(403) })
    on('GET', `${apiBase('organizations', 'secret')}/supporter-entry`, async () => ({
      data: { scopeType: 'ORGANIZATION', name: 'Hidden Org', followStatus: 'NONE' },
    }))
    const org = mountShell('organizations')
    await settle()
    const orgState = await markChildDenied()
    await settle()
    expect(org.find(q('supporter-entry-card')).exists()).toBe(true)
    orgState.reset()
    org.unmount()
  })
})

describe('組織の非シェル: ミドルウェア（org-role-guard）が拒否したルートの承認後（AC-1128-30・33）', () => {
  /** 本物のミドルウェアを現在のルートで走らせる（Nuxt のルーターが遷移のたびに行うこと）。 */
  const runGuard = () => (orgRoleGuard as unknown as (to: unknown, from: unknown) => Promise<unknown>)(mocks.route.current, mocks.route.current)

  async function approveFromDeniedRoute(tail: string) {
    setRoute('organizations', 'secret', tail)
    // router の同一パスの強制遷移（force）はミドルウェアを走らせ直す
    mocks.navigate.mockImplementation(async (to: { force?: boolean }) => { if (to?.force) await runGuard() })
    let approved = false
    on('GET', apiBase('organizations', 'secret'), async () => {
      if (!approved) throw denied(403)
      return { data: { id: 'secret' } }
    })
    on('GET', `${apiBase('organizations', 'secret')}/supporter-entry`, async () => ({
      data: { scopeType: 'ORGANIZATION', name: 'Hidden Org', followStatus: 'PENDING' },
    }))
    on('GET', `${apiBase('organizations', 'secret')}/follow/status`, async () => ({ data: { status: 'APPROVED' } }))

    await runGuard()
    const wrapper = mountShell('organizations')
    await settle()
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(true)
    expect(wrapper.find(q('child-page')).exists()).toBe(false)
    approved = true
    return wrapper
  }

  for (const tail of ['budget', 'analytics']) {
    it(`ENT-H1: /${tail} で承認されても閲覧資格が無い（SUPPORTER）なら、詳細を取り直して「見つかりません」に収束する`, async () => {
      const wrapper = await approveFromDeniedRoute(tail)

      await wrapper.find(q('supporter-entry-refresh')).trigger('click')
      await settle()

      expect(mocks.navigate).toHaveBeenCalledWith(
        expect.objectContaining({ path: `/organizations/secret/${tail}`, force: true }),
        { replace: true },
      )
      expect(apiCount(apiBase('organizations', 'secret'))).toBe(2)
      expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
      expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
      expect(wrapper.find(q('child-page')).exists()).toBe(false)
      wrapper.unmount()
    })
  }

  it('ENT-H1: 判定し直して閲覧資格があれば子ページを表示する', async () => {
    const wrapper = await approveFromDeniedRoute('budget')
    mocks.orgAdmin.value = true

    await wrapper.find(q('supporter-entry-refresh')).trigger('click')
    await settle()

    expect(wrapper.find(q('child-page')).exists()).toBe(true)
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('チームの budget.vue: 本文 API だけの拒否（AC-1128-30・40）', () => {
  for (const status of [403, 404] as const) {
    it(`ENT-M1: 会計年度 ${status} → 共通の「見つかりません」。トースト・入口・状態なし`, async () => {
      setRoute('teams', 'mine', 'budget')
      mocks.fiscalYears.mockRejectedValue(denied(status))
      const wrapper = mountShell('teams', TeamBudgetPage)
      await settle()

      expect(mocks.fiscalYears).toHaveBeenCalledTimes(1)
      expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
      expect(wrapper.find(q('dashboard-error')).exists()).toBe(false)
      expect(mocks.error).not.toHaveBeenCalled()
      expect(mocks.notifyError).not.toHaveBeenCalled()
      expect(apiCount(`${apiBase('teams', 'mine')}/supporter-entry`)).toBe(0)
      expect(apiCount(`${apiBase('teams', 'mine')}/follow/status`)).toBe(0)
      wrapper.unmount()
    })

    it(`ENT-M1: 会計年度 200・集計 ${status} → 共通の「見つかりません」。トースト・入口・状態なし`, async () => {
      setRoute('teams', 'mine', 'budget')
      mocks.fiscalYears.mockResolvedValue({ data: [{ id: 1, name: 'FY', startDate: '2026-04-01', endDate: '2027-03-31' }] })
      mocks.fiscalSummary.mockRejectedValue(denied(status))
      const wrapper = mountShell('teams', TeamBudgetPage)
      await settle()

      expect(mocks.fiscalSummary).toHaveBeenCalledTimes(1)
      expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
      expect(wrapper.find(q('dashboard-error')).exists()).toBe(false)
      expect(mocks.error).not.toHaveBeenCalled()
      expect(mocks.notifyError).not.toHaveBeenCalled()
      expect(apiCount(`${apiBase('teams', 'mine')}/supporter-entry`)).toBe(0)
      expect(apiCount(`${apiBase('teams', 'mine')}/follow/status`)).toBe(0)
      wrapper.unmount()
    })
  }
})

describe('未ログインの直リンクからログインして戻る（AC-1128-31・40）', () => {
  type Guard = (to: unknown, from: unknown) => unknown
  const guards: [string, Guard][] = [
    ['auth', authMiddleware as unknown as Guard],
    ['auth.client', authClientMiddleware as unknown as Guard],
  ]

  for (const scope of ['teams', 'organizations'] as const) {
    for (const [guardName, guard] of guards) {
      for (const [card, entryOpen] of [['supporter-entry-card', true], ['supporter-pending-cancel-card', false]] as const) {
        it(`ENT-M2: ${scope}（${guardName}）直リンク → /login → ログイン → 元 URL で ${card}`, async () => {
          const original = `/${scope}/secret?from=mail`
          mocks.auth.isAuthenticated = false

          await guard({ path: `/${scope}/secret`, fullPath: original }, {})
          const [login] = mocks.navigate.mock.calls[0] as [{ path: string, query: { redirect: string } }]
          expect(login).toEqual({ path: '/login', query: { redirect: original } })
          expect(mocks.api).not.toHaveBeenCalled()

          Object.assign(mocks.route.current, { path: login.path, fullPath: login.path, params: {}, query: login.query, hash: '', meta: {} })
          on('GET', '/api/v1/users/me', async () => ({ data: { id: 1, email: 'a@example.com', lastName: 'a', firstName: 'b' } }))
          const target = await useLoginSession().completeLogin({ accessToken: 'a', refreshToken: 'r' })
          expect(target).toBe(original)
          expect(mocks.auth.isAuthenticated).toBe(true)

          mocks.navigate.mockClear()
          setRoute(scope, 'secret')
          Object.assign(mocks.route.current, { fullPath: target, query: { from: 'mail' } })
          expect(await guard(mocks.route.current, {})).toBeUndefined()
          expect(mocks.navigate).not.toHaveBeenCalled()

          mocks.getDetail.mockRejectedValue(denied(403))
          on('GET', `${apiBase(scope, 'secret')}/supporter-entry`, async () => {
            if (!entryOpen) throw denied(404)
            return { data: { scopeType: scope === 'teams' ? 'TEAM' : 'ORGANIZATION', name: 'Hidden Name', followStatus: 'NONE' } }
          })
          on('GET', `${apiBase(scope, 'secret')}/follow/status`, async () => ({ data: { status: 'PENDING' } }))
          const wrapper = mountShell(scope)
          await settle()
          expect(wrapper.find(q(card)).exists()).toBe(true)
          expect(wrapper.find(q('scope-not-found')).exists()).toBe(false)
          wrapper.unmount()
        })
      }
    }
  }
})
