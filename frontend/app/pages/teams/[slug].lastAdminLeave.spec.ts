// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import TeamShell from './[slug].vue'

/**
 * CMP-261004-1940（2026-12-28 マスター御裁可②③）: チームの ADMIN もヘッダから退会でき、唯一の ADMIN の退会が 409 ROLE_004 で
 * 断られたら、BE の日本語 message ではなく利用中の言語の案内（error.ROLE_004）を出して、画面は移動しない。
 *
 *   AC-7 ADMIN にも PC の退出ボタンが出て、確認ダイアログから退会 API に届く
 *   AC-8 ADMIN が 2 人いて退会が通れば /dashboard へ移る
 *   AC-9 唯一の ADMIN の退会（409 ROLE_004）は案内を出し、/dashboard へ移らない
 *
 * 親シェル（pages/teams/[slug].vue）と実物の TeamPageHeader・実物の useErrorHandler を通す。API 境界（useTeamApi）・
 * ルート・i18n（キーをそのまま返す）・通知だけをモックする。i18n の 6 言語の中身は resolveApiErrorMessage.lastAdmin.spec.ts で見る。
 */
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  getTeam: vi.fn(),
  leaveTeam: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  states: new Map<string, unknown>(),
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
  loadPermissions: vi.fn(),
}))
// 登録済みのキーは error.ROLE_004 だけとみなす（翻訳を優先するコードかどうかを、BE の message との優先順位で確かめる）
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: (key: string) => key === 'error.ROLE_004' }))
vi.mock('~/components/TeamSidebar.vue', () => ({ default: { template: '<div />' } }))
mockNuxtImport('useRoute', () => () => mocks.route.current)
mockNuxtImport('useState', () => <T>(key: string, init?: () => T) => {
  if (!mocks.states.has(key)) mocks.states.set(key, ref(init?.()))
  return mocks.states.get(key)
})
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getPublicFlags: async () => [] }))
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam, leaveTeam: mocks.leaveTeam, updateTeam: vi.fn(), getVisibilityChangePreview: vi.fn() }))
mockNuxtImport('useMatchingApi', () => () => ({ getPrefectures: async () => ({ data: [] }), getCities: async () => ({ data: [] }) }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn(), capture: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: mocks.notifySuccess, error: mocks.notifyError, warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useScopeLabels', () => () => ({ templateLabel: {}, visibilityLabel: {} }))
mockNuxtImport('useNoShowWaiverHeader', () => () => ({ allowed: ref(false), moduleState: ref('off'), retry: vi.fn() }))
mockNuxtImport('useTeamArchiveAction', () => () => ({ available: ref(false), busy: ref(false), syncError: ref(false), retrySync: vi.fn(), request: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('ADMIN'),
  roleResolved: ref(true),
  roleLoadFailed: ref(false),
  permissions: ref([]),
  loading: ref(false),
  isAdmin: ref(true),
  isScopeAdmin: ref(true),
  canGrantAdminOnlyPermissions: ref(true),
  isAdminOrDeputy: ref(true),
  canManageScope: ref(true),
  can: () => false,
  loadPermissions: mocks.loadPermissions,
}))
mockNuxtImport('useDashboardWidgetVisibility', () => () => ({ settings: ref([]), fetch: async () => {} }))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({ error: ref(null), isVisible: () => true }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => true))
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: () => true,
  filterAvailable: <T>(items: readonly T[]) => items,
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

const Shell = defineComponent({
  props: ['tabs'],
  setup: (_props, { slots }) => () => h('section', [slots.header?.(), slots.default?.()]),
})

/** BE の既定の日本語 message（RoleErrorCode.ROLE_004）。ロケールに依らず日本語で返る。 */
const BE_MESSAGE = '最後の管理者を除名・変更できません'

function teamBody() {
  return {
    data: {
      slug: 'a', id: 'a', numericId: 1,
      basicInfo: { name: 'A' },
      location: { template: 'CLUB' },
      visibility: { visibility: 'PUBLIC', supporterEnabled: false },
      metadata: { version: 2, memberCount: 3 },
      social: { supporterCount: 0, teamFriendCount: 0 },
    },
  }
}
function lastAdminError() {
  return Object.assign(new Error('HTTP 409'), {
    statusCode: 409, status: 409, response: { status: 409 },
    data: { error: { code: 'ROLE_004', message: BE_MESSAGE } },
  })
}

function mountShell() {
  return mount(TeamShell, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        ScopePageShell: Shell,
        NuxtPage: { template: '<div />' },
        NuxtLink: true,
        LoadingBounce: true,
        TeamSidebar: true,
        MemberPermissionSetupDialog: true,
        DashboardErrorState: true,
        ScopeNotFound: true,
        FriendRequestEntry: true,
        TeamExtendedProfileDisplay: true,
        InputText: true,
        ProfileHeader: { template: '<div><slot /></div>' },
        FavoriteToggleButton: true,
        RoleBadge: true,
        Tag: true,
        Menu: true,
        BroadcastWizard: true,
        Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' },
        Button: { props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" :data-label="label" @click="$emit(\'click\')">{{ label }}</button>' },
        Select: true,
        ToggleSwitch: true,
      },
    },
  })
}
async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

/** ヘッダの退出ボタン → 確認ダイアログの「退出する」まで進める。 */
async function leaveFromHeader(w: ReturnType<typeof mountShell>) {
  const button = w.find('[data-testid="team-leave-button"]')
  expect(button.exists(), 'ADMIN にも PC の退出ボタンが出る（AC-7）').toBe(true)
  await button.trigger('click')
  await settle()
  const confirm = w.find('button[data-label="common.scopeShell.leave_action"]')
  expect(confirm.exists(), '確認ダイアログの退出ボタン').toBe(true)
  await confirm.trigger('click')
  await settle()
}

const dashboardCalls = () => mocks.navigate.mock.calls.filter(([to]) => to === '/dashboard')

beforeEach(() => {
  vi.clearAllMocks()
  mocks.states.clear()
  mocks.route.current = reactive({})
  Object.assign(mocks.route.current, { path: '/teams/a', fullPath: '/teams/a', params: { slug: 'a' }, query: {}, hash: '' })
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.getTeam.mockResolvedValue(teamBody())
  mocks.loadPermissions.mockResolvedValue({ ok: true })
})

describe('CMP-261004-1940 チームの ADMIN の退会（ヘッダから）', () => {
  it('AC-7・AC-8: ADMIN が 2 人いて退会が通れば、退会 API を呼び /dashboard へ移る', async () => {
    mocks.leaveTeam.mockResolvedValue(undefined)
    const w = mountShell()
    await settle()
    await leaveFromHeader(w)
    expect(mocks.leaveTeam).toHaveBeenCalledWith('a')
    expect(mocks.notifySuccess).toHaveBeenCalledWith('teamShell.action.left')
    expect(dashboardCalls()).toHaveLength(1)
    w.unmount()
  })

  it('AC-9: 唯一の ADMIN の退会が 409 ROLE_004 なら、BE の日本語 message ではなく案内（error.ROLE_004）を出し、移動しない', async () => {
    mocks.leaveTeam.mockRejectedValue(lastAdminError())
    const w = mountShell()
    await settle()
    await leaveFromHeader(w)
    expect(mocks.leaveTeam).toHaveBeenCalledWith('a')
    expect(mocks.notifyError).toHaveBeenCalledTimes(1)
    expect(mocks.notifyError).toHaveBeenCalledWith('dialog.error', 'error.ROLE_004')
    expect(mocks.notifyError).not.toHaveBeenCalledWith(expect.anything(), BE_MESSAGE)
    expect(mocks.notifySuccess).not.toHaveBeenCalled()
    expect(dashboardCalls()).toHaveLength(0)
    // 所属中のまま: ヘッダの退出ボタンは残り、確認ダイアログは閉じる
    expect(w.find('[data-testid="team-leave-button"]').exists()).toBe(true)
    expect(w.find('button[data-label="common.scopeShell.leave_action"]').exists()).toBe(false)
    w.unmount()
  })
})
