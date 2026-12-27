/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 一時的な失敗で残ったロックは、次の取得の成功（一覧の取り直し・別の書き込みの完了・
 * 開閉の切り替え・メンバー一覧の取り直し）で必ず解消し、ダイアログを操作できる状態に戻す。値の変化の監視だけに頼らない。
 */
import { computed, defineComponent, h, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import { groupListScopes, resetViewWriteLocks, useViewWriteOperations, viewTargetKeys } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import type { FakeRequest } from '../helpers/extendedScopeApi'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn(), warn: vi.fn(), error: vi.fn(), confirm: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: boundary.error, warn: boundary.warn, info: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' }, query: {}, path: '/teams/team-1/permission-groups' }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useMyAffiliationLookup', () => () => ({ findMyAffiliation: async () => ({ slug: 'team-a', role: 'ADMIN' }) }))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    canViewPermissionGroups: computed(() => true),
    canManagePermissionGroups: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    displayName: computed(() => 'チームA'),
    team: computed(() => ({ numericId: 77 })),
  }),
}))
vi.mock('~/composables/useOrgShellContext', () => ({
  useOrgShellContext: () => ({
    isAdmin: computed(() => true),
    roleName: computed(() => 'ADMIN'),
    canViewPermissionGroups: computed(() => true),
    adminLens: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    org: computed(() => ({ numericId: 88 })),
  }),
}))
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})

const stubs = { ...primeStubs, NuxtLink: true, PageHeader: true }
async function settle() {
  for (let i = 0; i < 8; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
async function mountPage(page: typeof TeamPermissionGroupsPage) {
  const w = await mountSuspended(page, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
interface Vm { load: () => Promise<unknown>, openEdit: (group: { id: number }) => void, assignUserId: number | null, duplicateGroup: (group: { id: number }) => Promise<void> }
const vm = (w: Page) => w.vm as unknown as Vm
async function reload(w: Page) {
  await vm(w).load()
  await settle()
}

const serve = (url: string, o?: FakeRequest) => server.api(url, o)
beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.warn.mockReset()
  boundary.error.mockReset()
  boundary.api.mockReset().mockImplementation(serve)
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
  useScopeNotFound().clear()
})

const PAGES = [['チーム', TeamPermissionGroupsPage], ['組織', OrgPermissionGroupsPage], ['管理', AdminPermissionGroupsPage]] as const

type AdminPage = Awaited<ReturnType<typeof mountPage>>
const submit = (w: AdminPage) => w.find('#admin-pg-assign-submit')
const enabled = (w: AdminPage, selector: string) => w.find(selector).exists() && !(w.find(selector).element as HTMLButtonElement).disabled

const RECOVERIES = [
  ['一覧の再試行', async (w: AdminPage) => { await reload(w) }],
  ['開閉の切り替えによる取り直し', async () => {
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
  }],
  ['別の画面の書き込みの完了', async () => {
    await otherWrite()
    await settle()
  }],
] as const

/** 別の画面で、同じ一覧を変える書き込みをする。画面より先にマウントしておく。 */
let otherWrite: () => Promise<void>
async function mountOtherScreen() {
  const scope = { type: 'team', id: 7 } as const
  await mountSuspended(defineComponent({
    setup() {
      const writes = useViewWriteOperations({
        reloading: () => false, reloadSince: async () => 'applied', scope: () => scope,
        listScopes: () => groupListScopes('team', 7),
      })
      otherWrite = () => writes.run({
        target: viewTargetKeys.groupCreate(scope), hold: 'write', effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, sendable: () => 'target',
        write: async () => {}, onSuccess: () => {}, onFailure: () => {},
      })
      return () => h('div')
    },
  }))
}

/** 編集の保存前の照合で止まり、読み込み直さずに閉じる（グループのロックが残る）。 */
async function leaveGroupLock(w: AdminPage) {
  vm(w).openEdit({ id: 3 })
  await settle()
  server.stored[2]!.name = '別の場所で改名'
  await w.find('[data-testid="pf-submit"]').trigger('click')
  await settle()
  await w.find('[data-testid="pf-cancel"]').trigger('click')
  await settle()
}
async function openAssign(w: AdminPage) {
  await w.find('[data-testid="permission-group-assign-3"]').trigger('click')
  vm(w).assignUserId = 42
  await settle()
}

describe('管理の割当: 残ったロックの取り直しが一時的に失敗しても、次の取得の成功で解ける', () => {
  it.each(RECOVERIES)('%sで、割当の保存ボタンが操作できる', async (_, recover) => {
    await mountOtherScreen()
    const w = await mountPage(AdminPermissionGroupsPage)
    await leaveGroupLock(w)
    server.stored[2]!.name = '予定'
    server.failGroups = true
    await openAssign(w)
    expect(enabled(w, '#admin-pg-assign-submit')).toBe(false)
    server.failGroups = false
    await recover(w)
    expect(vm(w).assignUserId).toBe(42)
    expect(enabled(w, '#admin-pg-assign-submit')).toBe(true)
    await submit(w).trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
  })

  it('取り直して対象が変わっていれば閉じて知らせ、開き直せば操作できる', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    await leaveGroupLock(w)
    server.failGroups = true
    await openAssign(w)
    server.failGroups = false
    await reload(w)
    expect(submit(w).exists()).toBe(false)
    await openAssign(w)
    expect(enabled(w, '#admin-pg-assign-submit')).toBe(true)
  })
})

describe.each(PAGES)('%sの画面の作成・編集: 残ったロックの取り直しが一時的に失敗しても、次の取得の成功で解ける', (_, page) => {
  it('一覧の再試行で、保存ボタンが操作できる', async () => {
    const w = await mountPage(page)
    vm(w).openEdit({ id: 3 })
    await settle()
    server.stored[2]!.name = '別の場所で改名'
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-cancel"]').trigger('click')
    await settle()
    server.failGroups = true
    vm(w).openEdit({ id: 3 })
    await settle()
    server.failGroups = false
    await reload(w)
    expect(enabled(w, '[data-testid="pf-submit"]')).toBe(true)
  })
})

describe('メンバー割当: 残ったロックの取り直しが一時的に失敗しても、メンバー一覧の取り直しで解ける', () => {
  const member = { userId: 42, displayName: '山田', roleName: 'MEMBER', permissionGroups: [] as { id: number, name: string }[] }

  it('親の一覧の取り直しが終わったら、読み直して操作できる', async () => {
    server.assignments = { 42: [] }
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member, sourceReloading: false },
      global: { stubs },
    })
    await settle()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    // 結果の分からない書き込みでロックが残り、直後の取り直しも失敗する。
    server.rejectOnce = [503, 'COMMON_999']
    server.failMembersAfterWrite = true
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await settle()
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    server.failMembersAfterWrite = false
    server.failMembers = false
    await w.setProps({ sourceReloading: true })
    await w.setProps({ sourceReloading: false })
    await settle()
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(true)
  })
})
