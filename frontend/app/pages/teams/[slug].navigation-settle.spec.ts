// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref, toValue, type MaybeRefOrGetter } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import OrganizationShell from '../organizations/[slug].vue'
import TeamShell from './[slug].vue'

/**
 * CMP-261124-0159 PR-E2EFIX: シェルが子ページを描かずに遷移を終えるとき（拒否・取得失敗）の後始末と、判定前の取得の抑止。
 *
 *   NS-1 シェルの詳細取得が 403/404 で「見つかりません」を出したら、遷移の読み込み表示を終える（page:loading:end）。
 *        子ページ（NuxtPage）を描かないので、子ページの Suspense からは完了通知が来ない（実機 #5901 の無限スピナー）
 *   NS-2 取得失敗（5xx）の表示でも同じく終える
 *   NS-3 取得に成功して子ページを描くときは、シェルからは終えない（子ページの Suspense が終える）
 *   NS-4 非シェルルートでルートミドルウェアが拒否したとき（子ページを描かない）も終える
 *   NS-5 （チーム）拒否のまま同じチームの別ページへ移ったときも、遷移ごとに終える
 *   FV-1 機能の表示設定（feature-display-policies）は、シェルの判定（詳細取得）が終わって閲覧できると決まるまで取得させない
 *        （実ロールを渡さない）。拒否のときは最後まで渡さない（AC-0159-98: 拒否のとき子の API は 0 本）
 */
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  getDetail: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  error: vi.fn(),
  notifyError: vi.fn(),
  /** シェルの補助取得（所属チーム・上位/下位組織・フォロー状態・モジュール）。スコープ拒否後は呼ばない */
  aux: vi.fn(async () => ({ data: [] })),
  featureError: { value: null as unknown },
  /** useState の代替（happy-dom 環境は Nuxt アプリが無い）。キー単位で同じ ref を返す */
  states: new Map<string, unknown>(),
  callHook: vi.fn<(name: string) => Promise<void>>(async () => {}),
  featureArgs: [] as unknown[],
}))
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
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.error }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: mocks.notifyError }))
mockNuxtImport('useScopeLabels', () => () => ({ templateLabel: {}, visibilityLabel: {} }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('MEMBER'),
  roleResolved: ref(true),
  roleLoadFailed: ref(false),
  permissions: ref([]),
  loading: ref(false),
  isAdmin: ref(false),
  isScopeAdmin: ref(false),
  canGrantAdminOnlyPermissions: ref(false),
  isAdminOrDeputy: ref(false),
  canManageScope: ref(false),
  can: () => false,
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useDashboardWidgetVisibility', () => () => ({
  settings: ref([]),
  fetch: async () => {},
}))
mockNuxtImport('useScopeFeatureVisibility', () => (...args: unknown[]) => {
  mocks.featureArgs = args
  return { error: mocks.featureError, isVisible: () => true }
})
mockNuxtImport('tryUseNuxtApp', () => () => ({ callHook: mocks.callHook, isHydrating: false }))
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
  fetchFollowStatus: mocks.aux,
}))
mockNuxtImport('useJoinRequestSelfStatus', () => () => ({
  joinRequestStatus: ref('NONE'),
  joinRequestLoading: ref(false),
}))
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
  setup: (props) => () => h('div', { 'data-testid': 'shell-header' }, props.displayName ?? props.org?.basicInfo?.name),
})
const Shell = defineComponent({
  setup:
    (_, { slots }) =>
    () =>
      h('section', { 'data-testid': 'shell-tabs' }, [slots.header?.(), slots.default?.()]),
})
const ChildPage = { template: '<div data-testid="child-page" />' }
const NotFoundStub = { template: '<div data-testid="scope-not-found" />' }
// CMP-261010-1128 AC-1128-30・40: 詳細の拒否では ScopeNotFound の代わりに入口判定の部品 ScopeDeniedEntry を描く（実描画は app/components/ScopeDeniedEntry.spec.ts）
const DeniedEntryStub = { template: '<div data-testid="scope-denied-entry" />' }

function setRoute(scope: string, slug: string, tail = 'info') {
  Object.assign(mocks.route.current, {
    path: `/${scope}/${slug}/${tail}`,
    fullPath: `/${scope}/${slug}/${tail}`,
    params: { slug },
    query: {},
    hash: '',
  })
}
async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}
function mountShell(scope: 'organizations' | 'teams') {
  return mount(scope === 'organizations' ? OrganizationShell : TeamShell, {
    global: {
      stubs: {
        ScopePageShell: Shell,
        OrgPageHeader: Header,
        TeamPageHeader: Header,
        NuxtPage: ChildPage,
        NuxtLink: true,
        LoadingBounce: true,
        Button: true,
        OrganizationSidebar: true,
        TeamSidebar: true,
        Dialog: true,
        MemberPermissionSetupDialog: true,
        DashboardErrorState: true,
        ScopeNotFound: NotFoundStub,
        ScopeDeniedEntry: DeniedEntryStub,
      },
    },
  })
}
function loadingEndCalls(): number {
  return mocks.callHook.mock.calls.filter(([name]) => name === 'page:loading:end').length
}
/** シェルが useScopeFeatureVisibility へ渡した実ロール（取得可否の判定材料）。 */
function featureRole(): unknown {
  return toValue(mocks.featureArgs[2] as MaybeRefOrGetter<unknown>)
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.states.clear()
  mocks.featureError = ref(null)
  mocks.featureArgs = []
  mocks.route.current = reactive({})
  mocks.getDetail.mockImplementation(async (slug: string) => ({
    data: { slug, id: slug, numericId: 1, basicInfo: { name: `成功:${slug}` } },
  }))
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
})

for (const scope of ['organizations', 'teams'] as const) {
  describe(`${scope} シェル: 子ページを描かずに遷移を終えるときの後始末（CMP-261124-0159 PR-E2EFIX）`, () => {
    for (const status of [403, 404] as const) {
      it(`NS-1: 詳細取得が ${status} で「見つかりません」を出したら、遷移の読み込み表示を終える`, async () => {
        setRoute(scope, 'secret', scope === 'teams' ? '' : 'info')
        mocks.getDetail.mockRejectedValueOnce({ response: { status }, statusCode: status })
        const wrapper = mountShell(scope)
        await settle()

        expect(wrapper.find('[data-testid="scope-denied-entry"]').exists(), 'CMP-261010-1128: 詳細の拒否は入口判定の部品 ScopeDeniedEntry').toBe(true)
        expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
        expect(loadingEndCalls()).toBeGreaterThan(0)
        wrapper.unmount()
      })
    }

    it('NS-2: 取得失敗（500）の表示でも、遷移の読み込み表示を終える', async () => {
      setRoute(scope, 'broken')
      mocks.getDetail.mockRejectedValueOnce({ response: { status: 500 }, statusCode: 500 })
      const wrapper = mountShell(scope)
      await settle()

      expect(wrapper.find('[data-testid="child-page"]').exists()).toBe(false)
      expect(loadingEndCalls()).toBeGreaterThan(0)
      wrapper.unmount()
    })

    it('NS-3: 取得に成功して子ページを描くときは、シェルからは終えない（子ページの Suspense が終える）', async () => {
      setRoute(scope, 'open')
      const wrapper = mountShell(scope)
      await settle()

      expect(wrapper.find('[data-testid="child-page"]').exists()).toBe(true)
      expect(loadingEndCalls()).toBe(0)
      wrapper.unmount()
    })

    it('NS-4: 非シェルルートでルートミドルウェアが拒否したら（子ページを描かない）、遷移の読み込み表示を終える', async () => {
      setRoute(scope, 'secret', 'admin')
      const { useScopeNotFound } = await import('~/composables/useScopeNotFound')
      useScopeNotFound().setRouteDenied(`/${scope}/secret/admin`, true)
      const wrapper = mountShell(scope)
      await settle()

      if (scope === 'organizations') {
        expect(wrapper.find('[data-testid="scope-denied-entry"]').exists(), 'CMP-261010-1128: 詳細の拒否は入口判定の部品 ScopeDeniedEntry').toBe(true)
        expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
      }
      else expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="child-page"]').exists()).toBe(false)
      expect(loadingEndCalls()).toBeGreaterThan(0)
      wrapper.unmount()
    })

    it('FV-1: 詳細取得が終わるまでは機能の表示設定を取得させず、拒否（403）なら最後まで取得させない', async () => {
      setRoute(scope, 'secret')
      let reject: (e: unknown) => void = () => {}
      mocks.getDetail.mockImplementationOnce(() => new Promise((_, rej) => { reject = rej }))
      const wrapper = mountShell(scope)
      await settle()

      // 判定中（詳細取得の応答待ち）: 実ロールは MEMBER でも渡さない
      expect(featureRole()).toBeFalsy()

      reject({ response: { status: 403 }, statusCode: 403 })
      await settle()
      expect(wrapper.find('[data-testid="scope-denied-entry"]').exists(), 'CMP-261010-1128: 詳細の拒否は入口判定の部品 ScopeDeniedEntry').toBe(true)
      expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
      expect(featureRole()).toBeFalsy()
      wrapper.unmount()
    })

    it('FV-1: 閲覧できると決まったら実ロールを渡す（取得してよい）', async () => {
      setRoute(scope, 'open')
      const wrapper = mountShell(scope)
      await settle()

      expect(wrapper.find('[data-testid="child-page"]').exists()).toBe(true)
      expect(featureRole()).toBe('MEMBER')
      wrapper.unmount()
    })
  })
}

describe('teams シェル: 拒否のまま同じチームの別ページへ移る（CMP-261124-0159 PR-E2EFIX）', () => {
  it('NS-5: 遷移ごとに読み込み表示を終える（再判定も拒否で、子ページを描かない）', async () => {
    setRoute('teams', 'secret', 'info')
    mocks.getDetail.mockRejectedValue({ response: { status: 403 }, statusCode: 403 })
    const wrapper = mountShell('teams')
    await settle()
    const first = loadingEndCalls()
    expect(first).toBeGreaterThan(0)

    setRoute('teams', 'secret', 'members')
    await settle()

    expect(wrapper.find('[data-testid="scope-denied-entry"]').exists(), 'CMP-261010-1128: 詳細の拒否は入口判定の部品 ScopeDeniedEntry').toBe(true)
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="child-page"]').exists()).toBe(false)
    expect(loadingEndCalls()).toBeGreaterThan(first)
    wrapper.unmount()
  })
})
