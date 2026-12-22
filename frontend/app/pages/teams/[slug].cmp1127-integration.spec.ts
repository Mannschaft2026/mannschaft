// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import TeamShell from './[slug].vue'
import InfoPage from './[slug]/info.vue'
import { useTeamShellContext } from '~/composables/useTeamShellContext'

/**
 * CMP-261010-1127 AC-1127-36（検分 中⑤）: 親シェル・子ルート（基本情報）・実物のヘッダを結合して確かめる。
 * ヘッダ・TeamDetailInfo・info.vue は実物（スタブにしない）。API 境界とルートだけをモックする。
 *
 *  - 保存後の GET（応答でシェルを置き換えない）がヘッダへ反映される
 *  - 取り直しが失敗したら、同一スコープのタブ往復でも編集禁止が保たれる（検分 高①）
 *  - 保存後の再取得 A が stale で後発 B が成功なら解除、B が失敗なら維持（検分 中②）
 *  - 保存が 403 なら権限を取り直し、編集欄が消える（AC-34）
 */
interface Deferred { promise: Promise<unknown>, resolve: (v: unknown) => void, reject: (e: unknown) => void }
function deferred(): Deferred {
  let resolve!: (v: unknown) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<unknown>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  getTeam: vi.fn(),
  updateTeam: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  states: new Map<string, unknown>(),
  gateOpen: { value: true },
  canManage: { value: null as unknown },
  permissionLost: { value: false },
  loadPermissions: vi.fn(),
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
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam, updateTeam: mocks.updateTeam, getVisibilityChangePreview: vi.fn() }))
mockNuxtImport('useMatchingApi', () => () => ({ getPrefectures: async () => ({ data: [] }), getCities: async () => ({ data: [] }) }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useScopeLabels', () => () => ({ templateLabel: {}, visibilityLabel: {} }))
mockNuxtImport('useNoShowWaiverHeader', () => () => ({ allowed: ref(false), moduleState: ref('off'), retry: vi.fn() }))
mockNuxtImport('useTeamArchiveAction', () => () => ({ available: ref(false), busy: ref(false), syncError: ref(false), retrySync: vi.fn(), request: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('DEPUTY_ADMIN'),
  roleResolved: ref(true),
  roleLoadFailed: ref(false),
  permissions: ref([]),
  loading: ref(false),
  isAdmin: ref(false),
  isScopeAdmin: ref(false),
  canGrantAdminOnlyPermissions: ref(false),
  isAdminOrDeputy: ref(true),
  canManageScope: mocks.canManage.value,
  can: () => false,
  loadPermissions: mocks.loadPermissions,
}))
mockNuxtImport('useDashboardWidgetVisibility', () => () => ({ settings: ref([]), fetch: async () => {} }))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({ error: ref(null), isVisible: () => true }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => mocks.gateOpen.value))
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
const ctxOut: { value: ReturnType<typeof useTeamShellContext> | null } = { value: null }
const Probe = defineComponent({
  setup() {
    ctxOut.value = useTeamShellContext()
    return () => h('i')
  },
})
/** 子ルート: 基本情報なら実物の info.vue、それ以外のタブは空（タブの往復で info.vue が作り直される）。 */
const ChildRoute = defineComponent({
  setup: () => () => String(mocks.route.current.path).endsWith('/info') ? h('div', [h(Probe), h(InfoPage)]) : h('div', { 'data-testid': 'other-tab' }),
})

function teamBody(over: { supporterEnabled?: boolean, version?: number, supporterCount?: number } = {}) {
  return {
    data: {
      slug: 'a', id: 'a', numericId: 1,
      basicInfo: { name: 'A' },
      location: { template: 'CLUB' },
      visibility: { visibility: 'PUBLIC', supporterEnabled: over.supporterEnabled ?? false },
      metadata: { version: over.version ?? 2, memberCount: 3 },
      social: { supporterCount: over.supporterCount ?? 2, teamFriendCount: 0 },
    },
  }
}
function httpError(status: number) {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, response: { status } })
}

function mountShell() {
  return mount(TeamShell, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        ScopePageShell: Shell,
        NuxtPage: ChildRoute,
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
        Button: { props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
        Select: { props: ['modelValue', 'disabled', 'options'], template: '<select :disabled="disabled" />' },
        ToggleSwitch: {
          props: ['modelValue', 'disabled'],
          emits: ['update:modelValue'],
          template: '<input type="checkbox" :checked="modelValue" :disabled="disabled" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
        },
      },
    },
  })
}
async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}
const q = (id: string) => `[data-testid="${id}"]`
function goTo(tab: string) {
  Object.assign(mocks.route.current, { path: `/teams/a/${tab}`, fullPath: `/teams/a/${tab}` })
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.states.clear()
  mocks.route.current = reactive({})
  Object.assign(mocks.route.current, { path: '/teams/a/info', fullPath: '/teams/a/info', params: { slug: 'a' }, query: {}, hash: '' })
  mocks.canManage.value = ref(true)
  mocks.gateOpen.value = true
  mocks.permissionLost.value = false
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.getTeam.mockResolvedValue(teamBody())
  mocks.updateTeam.mockResolvedValue({ data: {} })
  mocks.loadPermissions.mockImplementation(async () => {
    // 権限を失った後の取り直しだけ、設定権限が消える
    if (mocks.permissionLost.value) (mocks.canManage.value as { value: boolean }).value = false
    return { ok: true }
  })
})

describe('AC-1127-36: 保存後の GET がヘッダへ反映される', () => {
  it('ON にして保存すると、PATCH の応答ではなく GET で取り直した詳細（版・サポーター数）がヘッダと設定欄に出る', async () => {
    const w = mountShell()
    await settle()
    expect(w.find(q('scope-header-supporter-count')).exists()).toBe(false)
    mocks.getTeam.mockResolvedValue(teamBody({ supporterEnabled: true, version: 3, supporterCount: 2 }))
    await w.find(q('team-supporter-enabled-toggle')).setValue(true)
    await settle()
    expect(mocks.updateTeam).toHaveBeenCalledWith('a', { supporterEnabled: true, version: 2 })
    expect(w.find(q('scope-header-supporter-count')).exists()).toBe(true)
    expect(w.find(q('team-supporter-enabled-current')).text()).toBe('scope_settings.supporter.enabled')
    // 取り直しが成功したので編集できる
    expect(w.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(false)
    // 取り直した版（3）が次回の保存の PATCH に使われる
    mocks.getTeam.mockResolvedValue(teamBody({ supporterEnabled: false, version: 4 }))
    await w.find(q('team-supporter-enabled-toggle')).setValue(false)
    await settle()
    await w.find(q('team-supporter-disable-confirm')).trigger('click')
    await settle()
    expect(mocks.updateTeam).toHaveBeenLastCalledWith('a', { supporterEnabled: false, version: 3 })
    w.unmount()
  })
})

describe('検分 高①: 取り直しの失敗は編集禁止のまま。最新取得の成功でだけ解除', () => {
  it('failed の間は、基本情報が作り直されても（タブ往復）案内とロックが残り、古い版で再送できない', async () => {
    const w = mountShell()
    await settle()
    mocks.getTeam.mockRejectedValue(httpError(503))
    await w.find(q('team-supporter-enabled-toggle')).setValue(true)
    await settle()
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(true)

    // 基本情報を破棄する（シェル外のルートへ出る）。ロックは設定欄ではなくシェルが持つので残る
    const lock = ctxOut.value!.reloadLock
    expect(lock.locked.value).toBe(true)
    goTo('schedule')
    await settle()
    expect(w.find(q('team-supporter-enabled-toggle')).exists()).toBe(false)
    expect(lock.locked.value).toBe(true)
    // 戻ったときの再判定の取得が終わるまでは古い版のまま（失敗の応答なので ok を確認できない）
    const back = deferred()
    mocks.getTeam.mockReturnValueOnce(back.promise)
    goTo('info')
    await settle()
    expect(lock.locked.value).toBe(true)
    back.resolve(teamBody({ supporterEnabled: true, version: 3 }))
    await settle()
    // 最新の取得が成功したので解除される（再取得で ok を確認できたとき）
    expect(lock.locked.value).toBe(false)
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(false)
    w.unmount()
  })

  it('failed のまま設定欄が作り直されても、再試行の ok までは古い版で再送できない', async () => {
    const w = mountShell()
    await settle()
    mocks.getTeam.mockRejectedValue(httpError(503))
    await w.find(q('team-supporter-enabled-toggle')).setValue(true)
    await settle()
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(true)
    mocks.updateTeam.mockClear()
    await w.find(q('team-supporter-enabled-toggle')).setValue(false)
    await settle()
    expect(mocks.updateTeam).not.toHaveBeenCalled()
    mocks.getTeam.mockResolvedValue(teamBody({ supporterEnabled: true, version: 3 }))
    await w.find(q('team-detail-reload-retry')).trigger('click')
    await settle()
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(false)
    expect(w.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
    w.unmount()
  })
})

describe('検分 中②: 保存後の再取得 A と後発 B の競合', () => {
  async function saveWithPendingReloadA() {
    const w = mountShell()
    await settle()
    const a = deferred()
    mocks.getTeam.mockReturnValueOnce(a.promise)
    await w.find(q('team-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    return { w, a }
  }

  it('A は stale・後発 B は ok → 解除され、失敗の案内は残らない', async () => {
    const { w, a } = await saveWithPendingReloadA()
    mocks.getTeam.mockResolvedValueOnce(teamBody({ supporterEnabled: true, version: 3 }))
    await expect(ctxOut.value!.reloadDetail()).resolves.toBe('ok') // 後発 B
    await settle()
    // A が未完了のまま、後発 B の成功で解除される
    expect(ctxOut.value!.reloadLock.locked.value).toBe(false)
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(false)
    expect(w.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
    a.resolve(teamBody({ supporterEnabled: true, version: 9 }))
    await settle()
    expect(ctxOut.value!.reloadLock.locked.value).toBe(false)
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(false)
    expect(w.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
    w.unmount()
  })

  it('B 成功後に次の PATCH を始め、その途中で A が完了しても保存中のまま。確認の再押下で二重送信しない', async () => {
    const { w, a } = await saveWithPendingReloadA()
    mocks.getTeam.mockResolvedValueOnce(teamBody({ supporterEnabled: true, version: 3 }))
    await expect(ctxOut.value!.reloadDetail()).resolves.toBe('ok')
    await settle()
    const patch = deferred()
    mocks.updateTeam.mockReturnValueOnce(patch.promise)
    await w.find(q('team-supporter-enabled-toggle')).setValue(false)
    await settle()
    await w.find(q('team-supporter-disable-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.updateTeam).toHaveBeenCalledTimes(2)
    a.resolve(teamBody({ supporterEnabled: true, version: 9 }))
    await flushPromises()
    // 保存中のままなのでスイッチは操作できず、再送もされない
    expect(w.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    await w.find(q('team-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    expect(mocks.updateTeam).toHaveBeenCalledTimes(2)
    patch.resolve({})
    await settle()
    w.unmount()
  })

  it('A は stale・後発 B は failed → 編集禁止のまま', async () => {
    const { w, a } = await saveWithPendingReloadA()
    mocks.getTeam.mockRejectedValueOnce(httpError(503))
    await expect(ctxOut.value!.reloadDetail()).resolves.toBe('failed')
    await settle()
    // A が未完了のまま、後発 B の失敗で案内と再試行がすぐ出る
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(true)
    expect(w.find(q('team-detail-reload-retry')).exists()).toBe(true)
    expect(w.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    a.resolve(teamBody({ supporterEnabled: true, version: 9 }))
    await settle()
    expect(ctxOut.value!.reloadLock.locked.value).toBe(true)
    expect(w.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    expect(w.find(q('team-detail-reload-failed')).exists()).toBe(true)
    w.unmount()
  })
})

describe('AC-1127-34: 保存が 403 なら権限を取り直して編集欄が消える', () => {
  it('permissions-stale で親が権限を再取得し、スイッチが消える', async () => {
    const w = mountShell()
    await settle()
    mocks.permissionLost.value = true
    mocks.updateTeam.mockRejectedValueOnce(httpError(403))
    await w.find(q('team-supporter-enabled-toggle')).setValue(true)
    await settle()
    expect(mocks.loadPermissions).toHaveBeenCalled()
    expect(w.find(q('team-supporter-enabled-toggle')).exists()).toBe(false)
    w.unmount()
  })
})
