/**
 * 陣 A4-7 T8a（CMP-261217-2355）:
 * - 開いているダイアログの入力を捨ててよいのは、対象が変わった・操作権限を失ったことが確定したときだけ。
 *   一時的な失敗の間は入力を残して送らせず、取り直せたら照合して続ける。
 * - 照合の根拠（権限・対象ロール）が読めなければ、欠落同士が一致していても送らない。
 */
import { computed, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import type { FakeRequest } from '../helpers/extendedScopeApi'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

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
const name = (w: Page) => w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]')
const nameValue = (w: Page) => (name(w).element as HTMLInputElement).value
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
const FAILURES = [
  ['一覧の取得が失敗', () => { server.failGroups = true }, () => { server.failGroups = false }],
  ['操作可否の確認が失敗', () => { server.failGrant = true }, () => { server.failGrant = false }],
] as const

describe.each(PAGES)('%sの画面の作成・編集', (_, page) => {
  async function openForm() {
    const w = await mountPage(page)
    vm(w).openEdit({ id: 3 })
    await settle()
    await name(w).setValue('予定の管理')
    return w
  }

  it.each(FAILURES)('%sしても入力を残して送らせず、取り直せたら続きから保存できる', async (_, fail, recover) => {
    const w = await openForm()
    fail()
    await reload(w)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    expect(boundary.warn).not.toHaveBeenCalled()
    recover()
    await reload(w)
    expect(nameValue(w)).toBe('予定の管理')
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(server.writes.map(write => (write.body as { name: string }).name)).toEqual(['予定の管理'])
  })

  it('取り直せたときに対象が変わっていれば、知らせて今の内容で初期化する', async () => {
    const w = await openForm()
    server.failGroups = true
    await reload(w)
    server.failGroups = false
    server.stored[2]!.name = '別の場所で改名'
    await reload(w)
    expect(nameValue(w)).toBe('別の場所で改名')
    expect(boundary.warn).toHaveBeenCalledTimes(1)
  })

  it('取り直せたときに操作権限を失っていれば、閉じる', async () => {
    const w = await openForm()
    server.failGroups = true
    await reload(w)
    server.failGroups = false
    server.canGrant = false
    await reload(w)
    expect(name(w).exists()).toBe(false)
    server.canGrant = true
    await reload(w)
    expect(name(w).exists()).toBe(false)
  })
})

// 権限喪失と対象消失（403・404）は、どの画面でも判別して入力を捨てる。一時的な失敗だけ保つ。
describe.each(PAGES)('%sの画面: 一覧の取り直しの失敗の種類', (_, page) => {
  it.each([[403, false], [404, false], [500, true], [0, true]] as const)('%i の後に取り直せたら、入力が残る: %s', async (status, kept) => {
    const w = await mountPage(page)
    vm(w).openEdit({ id: 3 })
    await settle()
    await name(w).setValue('予定の管理')
    server.groupsFailure = status
    server.failGroups = true
    await reload(w)
    server.failGroups = false
    useScopeNotFound().clear()
    await reload(w)
    expect(name(w).exists()).toBe(kept)
    if (kept) expect(nameValue(w)).toBe('予定の管理')
  })
})

describe('管理の割当ダイアログ', () => {
  const submit = (w: Page) => w.find('#admin-pg-assign-submit')
  async function openAssign() {
    const w = await mountPage(AdminPermissionGroupsPage)
    await w.find('[data-testid="permission-group-assign-3"]').trigger('click')
    vm(w).assignUserId = 42
    await settle()
    return w
  }

  it.each(FAILURES)('%sしても入力を残し、取り直せたら続きから割り当てられる', async (_, fail, recover) => {
    const w = await openAssign()
    fail()
    await reload(w)
    expect(submit(w).exists()).toBe(false)
    recover()
    await reload(w)
    expect(vm(w).assignUserId).toBe(42)
    await submit(w).trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
  })

  it.each([403, 404])('%i の後に取り直せても、割当の入力は戻さない', async (status) => {
    const w = await openAssign()
    server.groupsFailure = status
    server.failGroups = true
    await reload(w)
    server.failGroups = false
    await reload(w)
    expect(submit(w).exists()).toBe(false)
  })

  it('判定できずに止めた後、再読み込みが失敗しても入力は残る', async () => {
    const w = await openAssign()
    server.omitPermissions = true
    await submit(w).trigger('click')
    await settle()
    server.omitPermissions = false
    server.failGroups = true
    await w.find('[data-testid="admin-pg-assign-reload"]').trigger('click')
    await settle()
    server.failGroups = false
    await reload(w)
    expect(vm(w).assignUserId).toBe(42)
    expect(w.find('[data-testid="admin-pg-assign-unverified"]').exists()).toBe(false)
  })

  it('開いた時点から権限が読めなければ送らせず、読めてから送れる', async () => {
    server.omitPermissions = true
    const w = await openAssign()
    expect((submit(w).element as HTMLButtonElement).disabled).toBe(true)
    server.omitPermissions = false
    await w.find('[data-testid="admin-pg-assign-reload"]').trigger('click')
    await settle()
    await submit(w).trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
  })

  it('権限が読めない行は、欠落同士が一致しても複製しない', async () => {
    server.omitPermissions = true
    const w = await mountPage(AdminPermissionGroupsPage)
    await vm(w).duplicateGroup({ id: 3 })
    await settle()
    expect(server.writes).toHaveLength(0)
    expect(boundary.error).toHaveBeenCalledWith(useNuxtApp().$i18n.t('teamAffiliations.group_form.unverified_reload'))
  })
})

/**
 * 陣 A4-7 T3b＋T11（Codex 検分 P2）: 3 画面とも同じダイアログの同じ判定（`utils/autoHiddenSelection`）を通る。
 * 表示版の絞り込みで自動で外れた既存の範囲外の権限は、閉鎖中に編集しても再開放で選択へ戻り、開放版の保存で消えない。
 * 遷移の組合せの表は `teams/permission-groups.view-retention.spec.ts`。
 */
describe.each(PAGES)('%sの画面: 表示版の切替えで自動で外れた権限', (_, page) => {
  async function switchTo(w: Page, view: 'OPEN' | 'CLOSED') {
    server.view = view
    useFeatureFlagStore().closureState = view === 'OPEN' ? 'open' : 'closed'
    await reload(w)
  }

  it('OPEN→CLOSED（範囲内を足す）→OPEN: 既存の範囲外 5・6 が選択に戻り、開放版の保存で消えない', async () => {
    server.namesHidden = true
    server.closedPermissions = ['MANAGE_FILES', 'MANAGE_SHIFTS']
    server.stored[0]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_FILES', 'MANAGE_SHIFTS']
    useFeatureFlagStore().closureState = 'open'
    const w = await mountPage(page)
    vm(w).openEdit({ id: 1 })
    await settle()
    await switchTo(w, 'CLOSED')
    expect(w.find('[data-testid="pf-perm-6"]').exists()).toBe(false)
    await w.find('[data-testid="pf-perm-4"]').setValue(true)
    await settle()
    await switchTo(w, 'OPEN')
    for (const id of [5, 6]) {
      expect((w.find(`[data-testid="pf-perm-${id}"]`).element as HTMLInputElement).checked, `pf-perm-${id}`).toBe(true)
    }
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
    expect(server.writes[0]!.headers).toEqual({ 'X-Extended-Scope-View': 'OPEN' })
    expect((server.writes[0]!.body as { permissionIds: number[] }).permissionIds).toEqual([2, 4, 5, 6])
    expect(server.stored[0]!.permissions.slice().sort()).toEqual(['MANAGE_FILES', 'MANAGE_POSTS', 'MANAGE_SCHEDULES', 'MANAGE_SHIFTS'])
  })
})
