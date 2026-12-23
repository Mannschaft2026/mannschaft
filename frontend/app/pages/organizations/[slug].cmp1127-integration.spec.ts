// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { type ComponentOptions, computed, defineComponent, h, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import OrgShell from './[slug].vue'
import InfoPage from './[slug]/info.vue'
import { useOrgShellContext } from '~/composables/useOrgShellContext'

/**
 * CMP-261010-1127 AC-1127-36（検分 中⑤・高①・中②）: 組織の親シェル・子ルート（基本情報）・実物のヘッダの結合。
 * 組織シェルにはチームのような同一スコープ内遷移時の再取得が無いので、編集禁止がシェルに保たれることがそのまま効く。
 */
interface Deferred { promise: Promise<unknown>, resolve: (v: unknown) => void }
function deferred(): Deferred {
  let resolve!: (v: unknown) => void
  const promise = new Promise<unknown>((res) => { resolve = res })
  return { promise, resolve }
}
const mocks = vi.hoisted(() => ({
  route: { current: {} as Record<string, unknown> },
  /** 次の取得の振る舞い（キュー）。値は本文（ok）か 'failed'、または Promise。 */
  queue: [] as Array<unknown>,
  updateOrganization: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  states: new Map<string, unknown>(),
  gateOpen: { value: true },
  canManage: { value: null as unknown },
  permissionLost: { value: false },
  loadPermissions: vi.fn(),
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
// useOrgDetail は実物を通す（取得の連番・stale 判定を再実装しない）。API 境界の getOrganization だけをキューで差し替える
mockNuxtImport('useOrgHierarchy', () => () => ({
  ancestors: ref([]), children: ref([]), loading: ref(false), childrenHasNext: ref(false),
  fetchAncestors: async () => {}, fetchChildren: async () => {},
}))
mockNuxtImport('useOrganizationApi', () => () => ({
  followOrganization: vi.fn(), unfollowOrganization: vi.fn(), getFollowStatus: vi.fn(),
  getMemberSubtabVisibility: vi.fn().mockResolvedValue({ data: {} }),
  getTeamsInOrg: vi.fn().mockResolvedValue({ data: [] }),
  getPermissionGroups: vi.fn().mockResolvedValue({ data: [] }),
  getOrganization: async () => {
    const next = mocks.queue.shift()
    const body = await (next === undefined ? orgBody() : next)
    if (body === 'failed') throw Object.assign(new Error('HTTP 503'), { statusCode: 503, status: 503, response: { status: 503 } })
    return body
  },
  updateOrganization: mocks.updateOrganization,
}))
mockNuxtImport('useOrganizationModuleApi', () => () => ({ getOrganizationModules: async () => [] }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useScopeLabels', () => () => ({ templateLabel: {}, visibilityLabel: {} }))
mockNuxtImport('useNoShowWaiverHeader', () => () => ({ allowed: ref(false), moduleState: ref('off'), retry: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('DEPUTY_ADMIN'),
  roleResolved: ref(true),
  roleLoadFailed: ref(false),
  permissions: ref([]),
  loading: ref(false),
  isAdmin: ref(false),
  isScopeAdmin: ref(false),
  canGrantAdminOnlyPermissions: ref(false),
  canGrantAdminOnlyPermissionsConfirmed: ref(false),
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
  fetchFollowStatus: vi.fn(),
}))
mockNuxtImport('useJoinRequestSelfStatus', () => () => ({ joinRequestStatus: ref('NONE'), joinRequestLoading: ref(false) }))

const Shell = defineComponent({
  props: ['tabs'],
  setup: (_props, { slots }) => () => h('section', [slots.header?.(), slots.default?.()]),
})
const ctxOut: { value: ReturnType<typeof useOrgShellContext> | null } = { value: null }
const Probe = defineComponent({
  setup() {
    ctxOut.value = useOrgShellContext()
    return () => h('i')
  },
})
const ChildRoute = defineComponent({
  setup: () => () => String(mocks.route.current.path).endsWith('/info') ? h('div', [h(Probe), h(InfoPage)]) : h('div', { 'data-testid': 'other-tab' }),
})

function orgBody(over: { supporterEnabled?: boolean, version?: number, supporterCount?: number } = {}) {
  return {
    data: {
      id: 'a', slug: 'a', numericId: 1,
      basicInfo: { name: 'A' },
      visibility: { visibility: 'PUBLIC', supporterEnabled: over.supporterEnabled ?? false },
      metadata: { version: over.version ?? 3, memberCount: 3 },
      social: { supporterCount: over.supporterCount ?? 2 },
    },
  }
}

function mountShell() {
  const pinia = createPinia()
  setActivePinia(pinia)
  return mount(OrgShell, {
    global: {
      plugins: [pinia],
      mocks: { $t: (key: string) => key },
      stubs: {
        ScopePageShell: Shell,
        NuxtPage: ChildRoute,
        NuxtLink: true,
        LoadingBounce: true,
        MemberPermissionSetupDialog: true,
        DashboardErrorState: true,
        ScopeNotFound: true,
        OrgBasicInfoEditDialog: true,
        TeamAffiliationApplyButton: true,
        OrgExtendedProfileDisplay: true,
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
  Object.assign(mocks.route.current, { path: `/organizations/a/${tab}`, fullPath: `/organizations/a/${tab}` })
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.states.clear()
  mocks.queue.length = 0
  mocks.route.current = reactive({})
  Object.assign(mocks.route.current, { path: '/organizations/a/info', fullPath: '/organizations/a/info', params: { slug: 'a' }, query: {}, hash: '' })
  mocks.canManage.value = ref(true)
  mocks.gateOpen.value = true
  mocks.permissionLost.value = false
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.updateOrganization.mockResolvedValue({ data: {} })
  mocks.loadPermissions.mockImplementation(async () => {
    if (mocks.permissionLost.value) (mocks.canManage.value as { value: boolean }).value = false
    return { ok: true }
  })
})

describe('AC-1127-36: 保存後の GET がヘッダへ反映される', () => {
  it('ON にして保存すると、GET で取り直した詳細（版・サポーター数）がヘッダと設定欄に出る', async () => {
    const w = mountShell()
    await settle()
    expect(w.find(q('scope-header-supporter-count')).exists()).toBe(false)
    mocks.queue.push(orgBody({ supporterEnabled: true, version: 4 }))
    await w.find(q('org-supporter-enabled-toggle')).setValue(true)
    await settle()
    expect(mocks.updateOrganization).toHaveBeenCalledWith('a', { supporterEnabled: true, version: 3 })
    expect(w.find(q('scope-header-supporter-count')).exists()).toBe(true)
    expect(w.find(q('org-supporter-enabled-current')).text()).toBe('scope_settings.supporter.enabled')
    expect(w.find(q('org-detail-reload-failed')).exists()).toBe(false)
    // 取り直した版（4）が次回の保存の PATCH に使われる
    mocks.queue.push(orgBody({ supporterEnabled: false, version: 5 }))
    await w.find(q('org-supporter-enabled-toggle')).setValue(false)
    await settle()
    await w.find(q('org-supporter-disable-confirm')).trigger('click')
    await settle()
    expect(mocks.updateOrganization).toHaveBeenLastCalledWith('a', { supporterEnabled: false, version: 4 })
    w.unmount()
  })
})

describe('検分 高①: 組織の取り直しの失敗はタブを往復しても編集禁止のまま', () => {
  it('failed の後に別タブへ移って基本情報へ戻っても、案内とロックが残り、古い版で再送できない。再試行の ok で解除', async () => {
    const w = mountShell()
    await settle()
    mocks.queue.push('failed')
    await w.find(q('org-supporter-enabled-toggle')).setValue(true)
    await settle()
    expect(w.find(q('org-detail-reload-failed')).exists()).toBe(true)

    goTo('members')
    await settle()
    expect(w.find(q('other-tab')).exists()).toBe(true)
    goTo('info')
    await settle()
    expect(w.find(q('org-detail-reload-failed')).exists()).toBe(true)
    expect(w.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    mocks.updateOrganization.mockClear()
    await w.find(q('org-supporter-enabled-toggle')).setValue(false)
    await settle()
    expect(mocks.updateOrganization).not.toHaveBeenCalled()

    mocks.queue.push(orgBody({ supporterEnabled: true, version: 4 }))
    await w.find(q('org-detail-reload-retry')).trigger('click')
    await settle()
    expect(w.find(q('org-detail-reload-failed')).exists()).toBe(false)
    expect(w.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
    w.unmount()
  })
})

describe('検分 中②: 保存後の再取得 A と後発 B の競合（組織）', () => {
  async function saveWithPendingReloadA() {
    const w = mountShell()
    await settle()
    const a = deferred()
    mocks.queue.push(a.promise)
    await w.find(q('org-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    return { w, a }
  }

  it('A は stale・後発 B は ok → 解除され、失敗の案内は残らない', async () => {
    const { w, a } = await saveWithPendingReloadA()
    mocks.queue.push(orgBody({ supporterEnabled: true, version: 4 }))
    await expect(ctxOut.value!.reloadDetail()).resolves.toBe('ok')
    await settle()
    // A が未完了のまま、後発 B の成功で解除される
    expect(ctxOut.value!.reloadLock.locked.value).toBe(false)
    expect(w.find(q('org-detail-reload-failed')).exists()).toBe(false)
    expect(w.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
    a.resolve(orgBody({ supporterEnabled: true, version: 9 }))
    await settle()
    expect(ctxOut.value!.reloadLock.locked.value).toBe(false)
    expect(w.find(q('org-detail-reload-failed')).exists()).toBe(false)
    expect(w.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
    w.unmount()
  })

  it('B 成功後に次の PATCH を始め、その途中で A が完了しても保存中のまま。確認の再押下で二重送信しない', async () => {
    const { w, a } = await saveWithPendingReloadA()
    mocks.queue.push(orgBody({ supporterEnabled: true, version: 4 }))
    await expect(ctxOut.value!.reloadDetail()).resolves.toBe('ok')
    await settle()
    const patch = deferred()
    mocks.updateOrganization.mockReturnValueOnce(patch.promise)
    // 公開範囲の変更（確認ダイアログは PATCH の完了まで開いたまま）
    w.findComponent<ComponentOptions>(q('org-visibility-select')).vm.$emit('update:modelValue', 'PRIVATE')
    await settle()
    await w.find(q('org-visibility-save')).trigger('click')
    await settle()
    await w.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.updateOrganization).toHaveBeenCalledTimes(2)
    // 先発 A が今ここで完了しても、次の PATCH の保存中は解けない
    a.resolve(orgBody({ supporterEnabled: true, version: 9 }))
    await flushPromises()
    await w.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.updateOrganization).toHaveBeenCalledTimes(2)
    expect(w.find(q('org-visibility-confirm')).attributes('disabled')).toBeDefined()
    patch.resolve({})
    await settle()
    w.unmount()
  })

  it('A は stale・後発 B は failed → 編集禁止のまま', async () => {
    const { w, a } = await saveWithPendingReloadA()
    mocks.queue.push('failed')
    await expect(ctxOut.value!.reloadDetail()).resolves.toBe('failed')
    await settle()
    // A が未完了のまま、後発 B の失敗で案内と再試行がすぐ出る
    expect(w.find(q('org-detail-reload-failed')).exists()).toBe(true)
    expect(w.find(q('org-detail-reload-retry')).exists()).toBe(true)
    expect(w.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    a.resolve(orgBody({ supporterEnabled: true, version: 9 }))
    await settle()
    expect(ctxOut.value!.reloadLock.locked.value).toBe(true)
    expect(w.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    expect(w.find(q('org-detail-reload-failed')).exists()).toBe(true)
    w.unmount()
  })
})

describe('AC-1127-34: 保存が 403 なら権限を取り直して編集欄が消える（組織）', () => {
  it('permissions-stale で親が権限を再取得し、スイッチが消える', async () => {
    const w = mountShell()
    await settle()
    mocks.permissionLost.value = true
    mocks.updateOrganization.mockRejectedValueOnce(Object.assign(new Error('403'), { statusCode: 403 }))
    await w.find(q('org-supporter-enabled-toggle')).setValue(true)
    await settle()
    expect(mocks.loadPermissions).toHaveBeenCalled()
    expect(w.find(q('org-supporter-enabled-toggle')).exists()).toBe(false)
    w.unmount()
  })
})
