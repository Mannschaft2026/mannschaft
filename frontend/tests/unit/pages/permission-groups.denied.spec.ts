/**
 * 陣 A4-7 T8a（CMP-261217-2355）: どの経路の GET でも 403・404 は同じに扱う。入力を捨て、操作可否を取り直す。
 * 入口は `useScopeFetch`（一覧は `usePermissionGroupList` の `loadError` と `useDialogRetention`）。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { computed, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import type { FakeRequest } from '../helpers/extendedScopeApi'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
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

/** この後の、指定した経路の GET を 403・404 にする。 */
let denied: { path: RegExp, status: number } | null = null
const GROUPS = /\/permission-groups(\?[^/]*)?$/
const CATALOG = /permissions\?|\/permissions$|\/permission-catalog/
const MEMBERS = /\/members(\?|$)/
const gets = (path: RegExp) => boundary.api.mock.calls
  .filter(call => ((call[1] as { method?: string } | undefined)?.method ?? 'GET') === 'GET' && path.test(call[0] as string))
const GRANT = /\/me\/permissions$/

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  server.assignments = { 42: [] }
  resetViewWriteLocks()
  denied = null
  boundary.api.mockReset().mockImplementation(async (url: string, o?: FakeRequest) => {
    const isGet = (o?.method ?? 'GET') === 'GET'
    if (denied && isGet && !GRANT.test(url) && denied.path.test(url)) {
      throw Object.assign(new Error('denied'), { statusCode: denied.status, status: denied.status })
    }
    return server.api(url, o)
  })
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
  useScopeNotFound().clear()
})

const PAGES = [['チーム', TeamPermissionGroupsPage], ['組織', OrgPermissionGroupsPage], ['管理', AdminPermissionGroupsPage]] as const
const STATUSES = [403, 404] as const

interface Vm { openEdit: (group: { id: number }) => void, assignUserId: number | null, duplicateGroup: (g: { id: number }) => Promise<void>, deleteGroup: (g: { id: number, name: string }) => Promise<void> }

describe.each(PAGES)('%sの画面の作成・編集: GET が 403・404', (_, page) => {
  async function mountPage() {
    const w = await mountSuspended(page, { global: { stubs } })
    await settle()
    return w
  }
  const name = (w: Awaited<ReturnType<typeof mountPage>>) => w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]')

  it.each(STATUSES)('権限カタログの %i: 閉じて入力を捨て、操作可否を取り直す', async (status) => {
    const w = await mountPage()
    denied = { path: CATALOG, status }
    boundary.api.mockClear()
    ;(w.vm as unknown as Vm).openEdit({ id: 3 })
    await settle()
    expect(gets(CATALOG).length).toBeGreaterThan(0)
    expect(name(w).exists()).toBe(false)
    expect(gets(GRANT).length).toBeGreaterThan(0)
  })

  it.each(STATUSES)('送る前の照合の %i: 送らずに閉じ、操作可否を取り直す', async (status) => {
    const w = await mountPage()
    ;(w.vm as unknown as Vm).openEdit({ id: 3 })
    await settle()
    await name(w).setValue('予定の管理')
    denied = { path: GROUPS, status }
    boundary.api.mockClear()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(0)
    expect(name(w).exists()).toBe(false)
    expect(gets(GRANT).length).toBeGreaterThan(0)
  })
})

describe('管理の画面の行の操作と割当: 照合の GET が 403・404', () => {
  async function mountPage() {
    const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
    await settle()
    return w
  }

  it.each(STATUSES)('割当の照合の %i: 入力を捨てる（取り直せても戻らない）', async (status) => {
    const w = await mountPage()
    await w.find('[data-testid="permission-group-assign-3"]').trigger('click')
    ;(w.vm as unknown as Vm).assignUserId = 42
    await settle()
    denied = { path: GROUPS, status }
    boundary.api.mockClear()
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(0)
    expect(w.find('#admin-pg-assign-submit').exists()).toBe(false)
    expect((w.vm as unknown as Vm).assignUserId).toBeNull()
    expect(gets(GRANT).length).toBeGreaterThan(0)
  })

  it.each(STATUSES.flatMap(status => [['複製', status], ['削除', status]] as const))('%sの照合の %i: 送らず、操作可否を取り直す', async (operation, status) => {
    vi.stubGlobal('confirm', () => true)
    const w = await mountPage()
    denied = { path: GROUPS, status }
    boundary.api.mockClear()
    const vm = w.vm as unknown as Vm
    if (operation === '複製') await vm.duplicateGroup({ id: 3 })
    else await vm.deleteGroup({ id: 3, name: '予定' })
    await settle()
    expect(server.writes).toHaveLength(0)
    expect(gets(GRANT).length).toBeGreaterThan(0)
  })
})

describe('割当ダイアログ: GET が 403・404', () => {
  const member = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] }
  function mountDialog(roleName = 'MEMBER') {
    return mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, scopeType: 'team' as const, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: { ...member, roleName } },
      global: { stubs: primeStubs },
    })
  }
  /** 見せていた内容と入力を捨て、取得失敗の表示にして、親を 1 回だけ取り直す。 */
  function expectDiscarded(w: Awaited<ReturnType<typeof mountDialog>>) {
    expect(w.find('[data-testid="pg-check-1"]').exists()).toBe(false)
    expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
    expect(w.emitted('reloadTarget')).toHaveLength(1)
  }

  // 親の行のロールが一覧と違うと、読み込みは対象の行（メンバー一覧）まで取る。
  it.each(STATUSES.flatMap(status => [['グループ一覧', GROUPS, 'MEMBER', status], ['対象の行', MEMBERS, 'DEPUTY_ADMIN', status]] as const))(
    '読み込みの%s: 入力を捨てて、親を取り直す', async (_, path, roleName, status) => {
      denied = { path, status }
      const w = await mountDialog(roleName)
      await settle()
      expectDiscarded(w)
    })

  it.each(STATUSES.flatMap(status => [['グループ一覧', GROUPS, status], ['対象の行', MEMBERS, status]] as const))(
    '送る前の照合の%s: 送らずに入力を捨て、親を取り直す', async (_, path, status) => {
      const w = await mountDialog()
      await settle()
      await w.find('[data-testid="pg-check-1"]').setValue(true)
      denied = { path, status }
      await w.find('[data-testid="pg-assign-submit"]').trigger('click')
      await settle()
      expect(server.writes).toHaveLength(0)
      expectDiscarded(w)
      // 取り直せた後に再試行しても、捨てた入力は戻らない。
      denied = null
      await w.find('[data-testid="pg-retry"]').trigger('click')
      await settle()
      await w.setProps({ member: { ...member } })
      await settle()
      const box = w.find('[data-testid="pg-check-1"]')
      if (box.exists()) expect((box.element as HTMLInputElement).checked).toBe(false)
    })

  it('親が行を渡し直すたびに拒否されても、知らせ直さない', async () => {
    denied = { path: GROUPS, status: 403 }
    const w = await mountDialog()
    await settle()
    for (let i = 0; i < 3; i++) {
      await w.setProps({ sourceReloading: true })
      await w.setProps({ sourceReloading: false })
      await settle()
    }
    expect(w.emitted('reloadTarget')).toHaveLength(1)
  })
})

describe('静的検査: 権限グループの画面の GET は入口を通る', () => {
  it.each([
    'app/components/team/TeamMemberPermissionGroupsDialog.vue',
    'app/components/team/TeamPermissionGroupFormDialog.vue',
    'app/pages/admin/permission-groups.vue',
    'app/pages/teams/[slug]/permission-groups.vue',
    'app/pages/organizations/[slug]/permission-groups.vue',
  ])('%s', (file) => {
    const lines = readFileSync(resolve(process.cwd(), file), 'utf8').split('\n')
    /** 一覧の取得（`usePermissionGroupList` へ渡すもの・照合で入口に渡すもの）。 */
    const LIST = /fetchGroupsWithGrant|fetch-groups=|const fetchGroups =|getPermissionGroupsWithView\(apiScope\.value\), resolveEditable|typeof |useTeamMembers\(\)|listPermissionCatalogWithView \}/
    const outside = lines.filter((line, at) => /\b(getPermissionGroupsWithView|getMembers|listPermissionCatalogWithView)\b/.test(line)
      && !LIST.test(line)
      && !lines.slice(Math.max(0, at - 2), at + 1).some(near => near.includes('scopeFetch')))
    expect(outside).toEqual([])
  })
})
