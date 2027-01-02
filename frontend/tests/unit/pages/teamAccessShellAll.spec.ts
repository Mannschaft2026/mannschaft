// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import TeamShell from '../../../app/pages/teams/[slug].vue'
import { TEAM_ACCESS_LEDGER } from './teamAccessLedger'

/**
 * CMP-261124-0159 PR-F2d / AC-0159-88（系統 1 の全画面）: 台帳の系統 1（親シェル `pages/teams/[slug].vue` が一括対応する画面）を表駆動で検証する。
 * 親シェルは SHELL_SEGMENTS に一致する子ルートでチーム詳細を読み、403/404 のときは子ページ（NuxtPage）を描かない
 * ＝子の本文 API は呼ばれず、共通部品 ScopeNotFound の「見つかりません」が出る（理由は出さない・トーストなし）。
 * マウント流儀は app/pages/teams/[slug].scope-not-found.spec.ts に合わせる。
 */
const SHELL_ENTRIES = TEAM_ACCESS_LEDGER.filter(e => e.system === 1)

// この表はブラウザーでの入口検査。happy-domでもclient側の初回ゲートを必ず通す。
vi.mock('~/utils/isClientRuntime', () => ({ isClientRuntime: () => true }))
// ルート認証を通過済みの利用者を再現する。チームの閲覧可否は各行の詳細APIで別に検査する。
mockNuxtImport('useAuthStore', () => () => ({
  isAuthenticated: true,
  isPendingParentalConsent: false,
}))

const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  getDetail: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  error: vi.fn(),
  notifyError: vi.fn(),
  /** シェルの補助取得（所属チーム・フォロー状態・モジュール）。スコープ拒否後は呼ばない */
  aux: vi.fn(async () => ({ data: [] })),
  states: new Map<string, unknown>(),
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
vi.mock('~/components/TeamSidebar.vue', () => ({ default: { template: '<div />' } }))
mockNuxtImport('useRoute', () => () => mocks.route.current)
mockNuxtImport('useState', () => <T>(key: string, init?: () => T) => {
  if (!mocks.states.has(key)) mocks.states.set(key, ref(init?.()))
  return mocks.states.get(key)
})
mockNuxtImport('navigateTo', () => mocks.navigate)
// 公開フラグはアプリ全体の plugins/feature-flags.client.ts がログイン成立のたびに読み込む（#5521）。
// この画面の検証対象ではないので、フラグ読取APIだけを差し替える（プラグイン側は変えない）。
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getPublicFlags: async () => [] }))
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getDetail }))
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
  fetchFollowStatus: mocks.aux,
}))
mockNuxtImport('useJoinRequestSelfStatus', () => () => ({ joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false) }))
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
/**
 * CMP-261010-1128 AC-1128-30 (a)・40: シェルの詳細取得が 403/404 のとき、シェルは ScopeNotFound の代わりに入口判定の部品
 * ScopeDeniedEntry（チーム・slug・詳細の取り直しなし）を描く。部品の実描画は app/components/ScopeDeniedEntry.spec.ts。
 */
const DeniedEntryStub = defineComponent({
  props: { scopeType: { type: String, default: undefined }, slug: { type: String, default: undefined }, verifyDetail: { type: Boolean, default: false } },
  setup: p => () => h('div', { 'data-testid': 'scope-denied-entry', 'data-scope-type': p.scopeType, 'data-slug': p.slug, 'data-verify-detail': String(p.verifyDetail) }),
})
const ButtonStub = { props: ['label'], template: '<button type="button" data-testid="button">{{ label }}</button>' }

function setRoute(tail: string) {
  Object.assign(mocks.route.current, {
    path: `/teams/a/${tail}`,
    fullPath: `/teams/a/${tail}`,
    params: { slug: 'a' },
    query: {},
    hash: '',
  })
}
async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}
function mountShell() {
  return mount(TeamShell, {
    global: {
      stubs: {
        ScopePageShell: Shell,
        TeamPageHeader: Header,
        NuxtPage: ChildPage,
        NuxtLink: true,
        LoadingBounce: true,
        Button: ButtonStub,
        TeamSidebar: true,
        Dialog: true,
        MemberPermissionSetupDialog: true,
        DashboardErrorState: { template: '<div data-testid="dashboard-error" />' },
        ScopeNotFound: NotFoundStub,
        ScopeDeniedEntry: DeniedEntryStub,
      },
    },
  })
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.states.clear()
  mocks.route.current = reactive({})
  mocks.getDetail.mockImplementation(async (slug: string) => ({
    data: { slug, id: slug, numericId: 1, basicInfo: { name: `成功:${slug}` } },
  }))
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
})

describe('系統 1 の台帳行が 1 件以上ある', () => {
  it('台帳から系統 1 の画面を拾える', () => {
    expect(SHELL_ENTRIES.length).toBeGreaterThan(0)
  })
})

describe.each(SHELL_ENTRIES.map(e => e.file))('%s（AC-0159-88・親シェル）', (file) => {
  const tail = file.replace(/\.vue$/, '').replace(/\/index$/, '').replace(/\[[^\]]+\]/g, '1')

  for (const status of [403, 404] as const) {
    it(`${status}: 入口判定の部品（ScopeDeniedEntry）を出し、子ページ（本文）を描かない・トーストを出さない（CMP-261010-1128）`, async () => {
      setRoute(tail)
      mocks.getDetail.mockRejectedValueOnce({ response: { status }, statusCode: status })
      const wrapper = mountShell()
      await settle()

      const entry = wrapper.find('[data-testid="scope-denied-entry"]')
      expect(entry.exists(), 'シェルの詳細拒否で ScopeDeniedEntry を描いていない').toBe(true)
      expect(entry.attributes('data-scope-type')).toBe('TEAM')
      expect(entry.attributes('data-slug')).toBe('a')
      expect(entry.attributes('data-verify-detail')).toBe('false')
      expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="child-page"]').exists()).toBe(false)
      expect(mocks.error).not.toHaveBeenCalled()
      expect(mocks.notifyError).not.toHaveBeenCalled()
      expect(mocks.aux).not.toHaveBeenCalled()
      wrapper.unmount()
    })
  }

  it('200: 従来どおり子ページを描き、「見つかりません」は出さない', async () => {
    setRoute(tail)
    const wrapper = mountShell()
    await settle()

    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="scope-denied-entry"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="child-page"]').exists()).toBe(true)
    wrapper.unmount()
  })
})
