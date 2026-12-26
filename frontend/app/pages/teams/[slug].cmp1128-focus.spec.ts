// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref, type VNode } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import OrganizationShell from '../organizations/[slug].vue'
import TeamShell from './[slug].vue'
import TeamSignagePage from './[slug]/signage.vue'
import orgRoleGuard from '~/middleware/org-role-guard'

/**
 * CMP-261010-1128 修正の検分（Codex 第2回）低-1（FE 試練）: 承認の後に親が入口部品を取り外す経路のフォーカスの引き継ぎ。
 *
 * 承認（申請で APPROVED・409 の後の取り直しで APPROVED・「状態を更新」で APPROVED）の後、
 *   - チーム・組織のシェル（pages/teams/[slug].vue・pages/organizations/[slug].vue）は approved で詳細を取り直し、
 *     `shellDenied`／`detailDenied` を下ろして ScopeDeniedEntry を v-if で取り外す。
 *   - ゲートを使う子ページ（代表: pages/teams/[slug]/signage.vue）は TEAM_ACCESS_GATE_RELOAD でゲートを取り直し、
 *     state が loading → ok になって ScopeDeniedEntry を取り外す。
 * 部品がカードの h2 に置いたフォーカスはこのとき DOM から消える。殿の裁定により、親（シェル）またはゲートが、
 * 承認をきっかけにした再判定の後に、新しく出た画面の主な見出しへフォーカスを引き継ぐ:
 *   - シェル: ヘッダの h1（TeamPageHeader.vue:162・OrgPageHeader.vue:154 のスコープ名の h1）
 *   - ゲートの子ページ: ページ本文の h1（signage は SignageManager の PageHeader の h1）
 * 最初の表示では移さない。再判定の途中で利用者がほかの有効な要素へ移していたら動かさない（同じ規則）。
 *
 * 実物と代役: シェル・ゲート（useTeamAccessGate）・v-if の切り替え・ScopeDeniedEntry とその composable・カードは実物。
 * ヘッダ（TeamPageHeader・OrgPageHeader）と signage の本文（SignageScopePage）は、依存が多いので
 * 「tabindex="-1" の h1 を描き、focusHeading() を公開する」最小の代役にした。実物の h1 が tabindex="-1" を持つことは
 * ソースの照合で別に固定する。マウント流儀は同階層の [slug].cmp1128-entry.spec.ts に合わせる。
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


/** ヘッダの代役: 実物と同じくスコープ名の h1 を描く（フォーカスを受けられるよう tabindex="-1"）。 */
const Header = defineComponent({
  props: ['displayName', 'org'],
  setup(props, { expose }) {
    const heading = ref<HTMLElement | null>(null)
    expose({ focusHeading: () => heading.value?.focus() })
    return (): VNode => h('div', { 'data-testid': 'shell-header' }, [
      h('h1', { ref: heading, tabindex: '-1', 'data-testid': 'shell-heading' }, String(props.displayName ?? props.org?.basicInfo?.name ?? '')),
    ])
  },
})
const Shell = defineComponent({
  setup: (_, { slots }) => () => h('section', { 'data-testid': 'shell-tabs' }, [slots.header?.(), slots.default?.()]),
})
/** 子ページの代役: 実物の子ページ（budget など）と同じく本文の主な見出し h1 を持つ。 */
const ChildPage = { template: '<div data-testid="child-page"><h1 data-testid="child-heading">child.title</h1></div>' }
/** signage の本文の h1 を描くか（false の間は本文の読み込み中＝h1 が遅れて描かれる）。 */
const signageHeadingReady = ref(true)
/** signage の本文の代役: 本文の主な見出し（実物は SignageManager の PageHeader の h1）。 */
const SignageBody = defineComponent({
  setup(_, { expose }) {
    const heading = ref<HTMLElement | null>(null)
    expose({ focusHeading: () => heading.value?.focus() })
    return (): VNode => h('div', { 'data-testid': 'signage-body' }, signageHeadingReady.value
      ? [h('h1', { ref: heading, tabindex: '-1', 'data-testid': 'page-heading' }, 'signage.title')]
      : [h('div', { 'data-testid': 'signage-loading' })])
  },
})
/** 「見つかりません」の代役: 実物（ScopeNotFound.vue）と同じく h2 を持ち、focusHeading() を公開する。 */
const NotFoundStub = defineComponent({
  setup(_, { expose }) {
    const heading = ref<HTMLElement | null>(null)
    expose({ focusHeading: () => heading.value?.focus() })
    return (): VNode => h('div', { 'data-testid': 'scope-not-found' }, [h('h2', { ref: heading, tabindex: '-1' }, 'not found')])
  },
})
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
  await nextTick()
  await flushPromises()
}
const commonStubs = {
  ScopePageShell: Shell,
  PageHeader: true,
  OrgPageHeader: Header,
  TeamPageHeader: Header,
  NuxtPage: ChildPage,
  NuxtLink: true,
  LoadingBounce: true,
  Button: ButtonStub,
  OrganizationSidebar: true,
  TeamSidebar: true,
  Dialog: true,
  MemberPermissionSetupDialog: true,
  DashboardErrorState: { template: '<div data-testid="dashboard-error" />' },
  ScopeNotFound: NotFoundStub,
  SignageScopePage: SignageBody,
}
let wrapper: VueWrapper | undefined
function mountPage(page: 'teams' | 'organizations' | 'signage') {
  const component = page === 'organizations' ? OrganizationShell : page === 'teams' ? TeamShell : TeamSignagePage
  wrapper = mount(component, {
    attachTo: document.body,
    global: { mocks: { $t: (key: string) => key }, stubs: commonStubs },
  })
  return wrapper
}

const q = (id: string) => `[data-testid="${id}"]`
const denied = (status: number) => Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, response: { status } })
const conflict = () => Object.assign(new Error('HTTP 409'), { statusCode: 409, status: 409, response: { status: 409 }, data: { error: { code: 'SUPPORTER_001' } } })

let routes: Map<string, () => Promise<unknown>>
function on(method: string, path: string, fn: () => Promise<unknown>) {
  routes.set(`${method} ${path}`, fn)
}

/** 押す（キーボード利用者と同じく、押す前にフォーカスを置く）。 */
async function press(w: VueWrapper, id: string) {
  const button = w.find(q(id))
  expect(button.exists(), `${id} がある`).toBe(true)
  ;(button.element as HTMLElement).focus()
  await button.trigger('click')
}

let outside: HTMLButtonElement | undefined
function focusOutside(): HTMLButtonElement {
  outside = document.createElement('button')
  outside.textContent = 'elsewhere'
  document.body.appendChild(outside)
  outside.focus()
  expect(document.activeElement).toBe(outside)
  return outside
}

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
  signageHeadingReady.value = true
  ;(document.activeElement as HTMLElement | null)?.blur?.()
  mocks.getDetail.mockImplementation(async (slug: string) => ({
    data: { slug, id: slug, numericId: 1, basicInfo: { name: `成功:${slug}` } },
  }))
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.api.mockImplementation(async (url: unknown, opts?: { method?: string }) => {
    const fn = routes.get(`${String(opts?.method ?? 'GET').toUpperCase()} ${String(url).split('?')[0]}`)
    return fn ? fn() : { data: [] }
  })
})


afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  outside?.remove()
  outside = undefined
})

const scopeType = (page: ScopePath) => (page === 'teams' ? 'TEAM' : 'ORGANIZATION')
const apiBase = (scope: ScopePath, slug: string) => `/api/v1/${scope}/${slug}`

type Flow = { label: string, initial: 'NONE' | 'PENDING', button: string, arrange: (scope: ScopePath) => void }
const FLOWS: Flow[] = [
  {
    label: '申請で APPROVED（自動承認など）',
    initial: 'NONE',
    button: 'supporter-entry-apply',
    arrange: (scope) => {
      on('POST', `${apiBase(scope, 'secret')}/follow`, async () => ({ data: {} }))
      on('GET', `${apiBase(scope, 'secret')}/follow/status`, async () => ({ data: { status: 'APPROVED' } }))
    },
  },
  {
    label: '申請の 409 の後の取り直しで APPROVED',
    initial: 'NONE',
    button: 'supporter-entry-apply',
    arrange: (scope) => {
      on('POST', `${apiBase(scope, 'secret')}/follow`, async () => { throw conflict() })
      on('GET', `${apiBase(scope, 'secret')}/follow/status`, async () => ({ data: { status: 'APPROVED' } }))
    },
  },
  {
    label: '「状態を更新」で APPROVED',
    initial: 'PENDING',
    button: 'supporter-entry-refresh',
    arrange: (scope) => {
      on('GET', `${apiBase(scope, 'secret')}/follow/status`, async () => ({ data: { status: 'APPROVED' } }))
    },
  },
]

for (const scope of ['teams', 'organizations'] as const) {
  describe(`検分2 低-1: ${scope} シェルが承認後に入口部品を取り外したら、ヘッダの h1 へフォーカスを引き継ぐ`, () => {
    it.each(FLOWS)('$label → 詳細を取り直してシェルに戻ったら、フォーカスはヘッダの h1（DOM に残る）', async ({ initial, button, arrange }) => {
      setRoute(scope, 'secret', scope === 'teams' ? '' : 'info')
      mocks.getDetail.mockRejectedValueOnce(denied(403))
      on('GET', `${apiBase(scope, 'secret')}/supporter-entry`, async () => ({
        data: { scopeType: scopeType(scope), name: 'Hidden Name', followStatus: initial },
      }))
      arrange(scope)
      const w = mountPage(scope)
      await settle()
      expect(w.find(q('supporter-entry-card')).exists(), '前提: 入口カード').toBe(true)

      await press(w, button)
      await settle()

      expect(mocks.getDetail, '前提: シェルが詳細を取り直した').toHaveBeenCalledTimes(2)
      expect(w.find(q('supporter-entry-card')).exists(), '前提: 入口部品は取り外された').toBe(false)
      const heading = w.find(q('shell-heading'))
      expect(heading.exists()).toBe(true)
      expect(document.activeElement).not.toBe(document.body)
      expect(document.activeElement).toBe(heading.element)
      expect(heading.element.isConnected).toBe(true)
    })

    it('回帰の固定: 最初の表示（詳細 200）ではヘッダの h1 へフォーカスを移さない', async () => {
      setRoute(scope, 'secret', scope === 'teams' ? '' : 'info')
      const w = mountPage(scope)
      await settle()
      expect(w.find(q('shell-heading')).exists()).toBe(true)
      expect(document.activeElement).toBe(document.body)
    })

    it('回帰の固定: 詳細の取り直しの保留中に利用者が別の要素へ移したら、シェルに戻っても動かさない', async () => {
      setRoute(scope, 'secret', scope === 'teams' ? '' : 'info')
      let resolveDetail!: () => void
      mocks.getDetail.mockRejectedValueOnce(denied(403)).mockImplementationOnce((slug: string) => new Promise((r) => {
        resolveDetail = () => r({ data: { slug, id: slug, numericId: 1, basicInfo: { name: `成功:${slug}` } } })
      }))
      on('GET', `${apiBase(scope, 'secret')}/supporter-entry`, async () => ({
        data: { scopeType: scopeType(scope), name: 'Hidden Name', followStatus: 'PENDING' },
      }))
      on('GET', `${apiBase(scope, 'secret')}/follow/status`, async () => ({ data: { status: 'APPROVED' } }))
      const w = mountPage(scope)
      await settle()

      await press(w, 'supporter-entry-refresh')
      await settle()
      const elsewhere = focusOutside()
      resolveDetail()
      await settle()

      expect(w.find(q('shell-heading')).exists(), '前提: シェルに戻った').toBe(true)
      expect(document.activeElement).toBe(elsewhere)
    })
  })
}

describe('検分2 低-1: ゲートの子ページ（signage）が承認後に入口部品を取り外したら、本文の h1 へフォーカスを引き継ぐ', () => {
  it.each(FLOWS)('$label → ゲートを取り直して ok になったら、フォーカスは本文の h1（DOM に残る）', async ({ initial, button, arrange }) => {
    setRoute('teams', 'secret', 'signage')
    mocks.getDetail.mockRejectedValueOnce(denied(403))
    on('GET', `${apiBase('teams', 'secret')}/supporter-entry`, async () => ({
      data: { scopeType: 'TEAM', name: 'Hidden Name', followStatus: initial },
    }))
    arrange('teams')
    const w = mountPage('signage')
    await settle()
    expect(w.find(q('supporter-entry-card')).exists(), '前提: 入口カード').toBe(true)

    await press(w, button)
    await settle()

    expect(mocks.getDetail, '前提: ゲートが詳細を取り直した').toHaveBeenCalledTimes(2)
    expect(w.find(q('supporter-entry-card')).exists(), '前提: 入口部品は取り外された').toBe(false)
    const heading = w.find(q('page-heading'))
    expect(heading.exists()).toBe(true)
    expect(document.activeElement).not.toBe(document.body)
    expect(document.activeElement).toBe(heading.element)
    expect(heading.element.isConnected).toBe(true)
  })

  it('回帰の固定: 最初の表示（ゲート ok）では本文の h1 へフォーカスを移さない', async () => {
    setRoute('teams', 'secret', 'signage')
    const w = mountPage('signage')
    await settle()
    expect(w.find(q('page-heading')).exists()).toBe(true)
    expect(document.activeElement).toBe(document.body)
  })

  it('回帰の固定: ゲートの取り直しの保留中に利用者が別の要素へ移したら、ok になっても動かさない', async () => {
    setRoute('teams', 'secret', 'signage')
    let resolveDetail!: () => void
    mocks.getDetail.mockRejectedValueOnce(denied(403)).mockImplementationOnce((slug: string) => new Promise((r) => {
      resolveDetail = () => r({ data: { slug, id: slug, numericId: 1, basicInfo: { name: `成功:${slug}` } } })
    }))
    on('GET', `${apiBase('teams', 'secret')}/supporter-entry`, async () => ({
      data: { scopeType: 'TEAM', name: 'Hidden Name', followStatus: 'PENDING' },
    }))
    on('GET', `${apiBase('teams', 'secret')}/follow/status`, async () => ({ data: { status: 'APPROVED' } }))
    const w = mountPage('signage')
    await settle()

    await press(w, 'supporter-entry-refresh')
    await settle()
    const elsewhere = focusOutside()
    resolveDetail()
    await settle()

    expect(w.find(q('page-heading')).exists(), '前提: 本文に戻った').toBe(true)
    expect(document.activeElement).toBe(elsewhere)
  })
})

describe('検分2 低-1: 引き継ぐ先の実物の見出しがフォーカスを受けられる', () => {
  it.each([
    ['app/components/team/TeamPageHeader.vue'],
    ['app/components/organization/OrgPageHeader.vue'],
    ['app/components/PageHeader.vue'],
  ])('%s の h1 は tabindex="-1" を持つ', (path) => {
    const source = readFileSync(resolve(path), 'utf-8')
    const h1 = source.match(/<h1\b[^>]*>/)
    expect(h1, 'h1 がある').not.toBeNull()
    expect(h1?.[0]).toMatch(/tabindex="-1"/)
  })
})

// ───────── 検分（Codex 第3回）低-1・低-2・低-3 ─────────

/** 描画と MutationObserver の通知を流す。 */
async function settleMutations() {
  await settle()
  await new Promise<void>(r => queueMicrotask(r))
  await settle()
}

/** signage で、承認（「状態を更新」で APPROVED）→ ゲート ok まで進め、本文の h1 がまだ無い（読み込み中の）状態にする。 */
async function approveSignageWithLateHeading() {
  setRoute('teams', 'secret', 'signage')
  mocks.getDetail.mockRejectedValueOnce(denied(403))
  on('GET', `${apiBase('teams', 'secret')}/supporter-entry`, async () => ({
    data: { scopeType: 'TEAM', name: 'Hidden Name', followStatus: 'PENDING' },
  }))
  on('GET', `${apiBase('teams', 'secret')}/follow/status`, async () => ({ data: { status: 'APPROVED' } }))
  signageHeadingReady.value = false
  const w = mountPage('signage')
  await settle()
  await press(w, 'supporter-entry-refresh')
  await settleMutations()
  expect(mocks.getDetail, '前提: ゲートが詳細を取り直した').toHaveBeenCalledTimes(2)
  expect(w.find(q('signage-loading')).exists(), '前提: ゲートは ok、本文の h1 はまだ無い').toBe(true)
  expect(w.find(q('supporter-entry-card')).exists()).toBe(false)
  expect(document.activeElement, '前提: 見出しの待機中（フォーカスは失われたまま）').toBe(document.body)
  return w
}

describe('検分3 低-3: ゲートの承認後、本文の h1 が遅れて描かれるときの待機と後始末（signage）', () => {
  it('回帰の固定: ゲートを通ったときに h1 が無く、後から描かれたら、描かれた後に本文の h1 へ移る', async () => {
    const w = await approveSignageWithLateHeading()
    signageHeadingReady.value = true
    await settleMutations()
    const heading = w.find(q('page-heading'))
    expect(heading.exists()).toBe(true)
    expect(document.activeElement).toBe(heading.element)
  })

  it('回帰の固定: 待機中に利用者が別の要素へ移したら、後から h1 が描かれても移らない', async () => {
    const w = await approveSignageWithLateHeading()
    const elsewhere = focusOutside()
    signageHeadingReady.value = true
    await settleMutations()
    expect(w.find(q('page-heading')).exists()).toBe(true)
    expect(document.activeElement).toBe(elsewhere)
  })

  it('回帰の固定: 待機中にアンマウントされたら（ページ遷移）、遷移先の h1 へ移らない', async () => {
    const w = await approveSignageWithLateHeading()
    w.unmount()
    wrapper = undefined
    const next = document.createElement('h1')
    next.textContent = 'next page'
    document.body.appendChild(next)
    await settleMutations()
    expect(document.activeElement).not.toBe(next)
    next.remove()
  })
})

describe('検分3 低-2: ゲートのインスタンスを保ったまま、見出しの待機中に slug が変わったら古い待機でフォーカスを移さない', () => {
  it('待機中に slug を変えて load() が走り、新しい判定先の h1 が描かれても、フォーカスは移らない', async () => {
    const w = await approveSignageWithLateHeading()

    setRoute('teams', 'other', 'signage')
    await settleMutations()
    expect(mocks.getDetail, '前提: 新しい slug でゲートが判定し直した').toHaveBeenLastCalledWith('other')
    expect(w.find(q('signage-loading')).exists(), '前提: 新しい判定先も ok、h1 はまだ無い').toBe(true)

    signageHeadingReady.value = true
    await settleMutations()
    const heading = w.find(q('page-heading'))
    expect(heading.exists(), '前提: 新しい判定先の h1 が描かれた').toBe(true)
    expect(document.activeElement, '古い承認の待機は slug の切替で失効している').not.toBe(heading.element)
    expect(document.activeElement).toBe(document.body)
  })
})

describe('検分3 低-1: 組織の非シェル（reevaluateChildAfterApproval）で承認後に子ページが出たら、子ページの h1 へ引き継ぐ', () => {
  /** 本物のミドルウェアを現在のルートで走らせる（Nuxt のルーターが遷移のたびに行うこと）。ENT-H1 と同じ。 */
  const runGuard = () => (orgRoleGuard as unknown as (to: unknown, from: unknown) => Promise<unknown>)(mocks.route.current, mocks.route.current)

  async function approveFromDeniedRoute(tail: string, beforeGuard?: () => Promise<void>) {
    setRoute('organizations', 'secret', tail)
    mocks.navigate.mockImplementation(async (to: { force?: boolean }) => {
      if (!to?.force) return
      if (beforeGuard) await beforeGuard()
      await runGuard()
    })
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
    const w = mountPage('organizations')
    await settle()
    expect(w.find(q('supporter-entry-card')).exists(), '前提: 入口カード').toBe(true)
    expect(w.find(q('child-page')).exists()).toBe(false)
    approved = true
    return w
  }

  for (const tail of ['budget', 'analytics']) {
    it(`/${tail}: 判定し直して閲覧資格があり子ページが出たら、フォーカスは子ページの h1（DOM に残る）`, async () => {
      const w = await approveFromDeniedRoute(tail)
      mocks.orgAdmin.value = true

      await press(w, 'supporter-entry-refresh')
      await settleMutations()

      expect(mocks.navigate, '前提: 同じルートへ強制遷移して判定し直した').toHaveBeenCalledWith(
        expect.objectContaining({ path: `/organizations/secret/${tail}`, force: true }),
        { replace: true },
      )
      expect(w.find(q('supporter-entry-card')).exists(), '前提: 入口部品は取り外された').toBe(false)
      const heading = w.find(q('child-heading'))
      expect(heading.exists(), '前提: 子ページが出た').toBe(true)
      expect(document.activeElement).not.toBe(document.body)
      expect(document.activeElement).toBe(heading.element)
      expect(heading.element.isConnected).toBe(true)
    })

    it(`回帰の固定: /${tail}: 承認されても閲覧資格が無く拒否が続くなら、verifyDetail の側が「見つかりません」の h2 へ移す`, async () => {
      const w = await approveFromDeniedRoute(tail)

      await press(w, 'supporter-entry-refresh')
      await settleMutations()

      expect(w.find(q('child-page')).exists()).toBe(false)
      const notFound = w.find(q('scope-not-found'))
      expect(notFound.exists(), '前提: 見つかりませんに収束した').toBe(true)
      expect(document.activeElement).toBe(notFound.find('h2').element)
    })
  }

  it('回帰の固定: 判定し直しの遷移の保留中に利用者が別の要素へ移したら、子ページが出ても動かさない', async () => {
    let release!: () => void
    const hold = () => new Promise<void>((r) => { release = r })
    const w = await approveFromDeniedRoute('budget', hold)
    mocks.orgAdmin.value = true

    await press(w, 'supporter-entry-refresh')
    await settle()
    const elsewhere = focusOutside()
    release()
    await settleMutations()

    expect(w.find(q('child-heading')).exists(), '前提: 子ページが出た').toBe(true)
    expect(document.activeElement).toBe(elsewhere)
  })
})
