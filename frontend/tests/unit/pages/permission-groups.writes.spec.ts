/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 書き込みの入口すべてについて、同一対象のロック・後始末・保存中の親の更新を固定する。
 * 行は PR 本文の「書き込みの入口の表」に対応する（W1〜W11）。
 */
import { readFileSync, readdirSync, statSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { computed, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import MemberTable from '~/components/MemberTable.vue'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import TeamPermissionGroupFormDialog from '~/components/team/TeamPermissionGroupFormDialog.vue'
import { useTeamMembers } from '~/composables/team/useTeamMembers'
import { resetViewWriteLocks, viewWriteRegistrySizes } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), warn: vi.fn(), error: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: boundary.error, warn: boundary.warn, info: vi.fn() }))
vi.mock('~/composables/useMemberProfileApi', () => ({
  useMemberProfileApi: () => ({ listPages: vi.fn().mockResolvedValue({ data: [], meta: { totalPages: 0 } }) }),
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' }, query: {}, path: '/teams/team-1/permission-groups' }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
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
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
function holdNextWrite() {
  let release!: () => void
  server.holdWrite = new Promise<void>((resolve) => { release = resolve })
  return async () => {
    release()
    await settle()
  }
}
/** 送った書き込み（保留中を含む）。 */
const sent = () => boundary.api.mock.calls
  .map(call => call as [string, { method?: string }?])
  .filter(([, options]) => (options?.method ?? 'GET') !== 'GET')
  .map(([url, options]) => `${options!.method} ${url}`)

/** failure は確定した拒否(4xx)、unknown は結果が分からない失敗(5xx)。 */
const OUTCOMES = ['success', 'rejected', 'failure', 'unknown'] as const
function arrange(outcome: typeof OUTCOMES[number]) {
  if (outcome === 'rejected') server.rejectOnce = [409, 'FEATURE_GATE_002']
  if (outcome === 'failure') server.rejectOnce = [400, 'COMMON_001']
  if (outcome === 'unknown') server.rejectOnce = [500, 'COMMON_999']
}

beforeEach(() => {
  server.reset()
  resetViewWriteLocks()
  boundary.warn.mockReset()
  boundary.error.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useTeamStore().myTeams = [{ id: 7, role: 'ADMIN' }] as never
  useScopeStore().setTeamScope(7, 'テストチーム')
  vi.stubGlobal('confirm', () => true)
})

interface AdminVm {
  saving: boolean
  showAssignDialog: boolean
  assignUserId: number | null
  openAssign: (g: { id: number }) => void
  openEdit: (g: { id: number }) => void
  assignToUser: () => Promise<void>
  duplicateGroup: (g: { id: number }) => Promise<void>
  deleteGroup: (g: { id: number, name: string }) => Promise<void>
}
async function mountPage(page: typeof TeamPermissionGroupsPage) {
  const w = await mountSuspended(page, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
const disabled = (w: Page, testid: string) => (w.find(`[data-testid="${testid}"]`).element as HTMLButtonElement).disabled
const assignDisabled = (w: Page) => (w.find('#admin-pg-assign-submit').element as HTMLButtonElement).disabled
async function closeForm(w: Page) {
  w.findComponent(TeamPermissionGroupFormDialog).vm.$emit('update:visible', false)
  await settle()
}

describe.each([
  ['W1 チーム', TeamPermissionGroupsPage],
  ['W3 組織', OrgPermissionGroupsPage],
  ['W5 管理', AdminPermissionGroupsPage],
] as const)('%s: 作成の保存中に作成を開き直す', (_, page) => {
  async function openCreate(w: Page) {
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
  }
  async function fill(w: Page) {
    await w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue('新規')
    await w.find('[data-testid="pf-perm-2"]').setValue(true)
  }

  it.each(OUTCOMES)('保存 %s: 完了と取り直しまで二重に作成できない', async (outcome) => {
    const w = await mountPage(page)
    await openCreate(w)
    await fill(w)
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    await openCreate(w)
    // 単一進行により開始できない。
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    arrange(outcome)
    const before = server.gets.groups
    await release()
    await openCreate(w)
    expect(server.gets.groups - before).toBe(1)
    expect(sent()).toHaveLength(1)
    await fill(w)
    // 結果が分からない作成の記録が残る間は、確認してからだけ作成できる。
    if (outcome === 'unknown') {
      expect(disabled(w, 'pf-submit')).toBe(true)
      await w.find('[data-testid="pf-resend-allow"]').trigger('click')
    }
    expect(disabled(w, 'pf-submit')).toBe(false)
  })
})

describe.each([
  ['W2 チーム', TeamPermissionGroupsPage],
  ['W4 組織', OrgPermissionGroupsPage],
  ['W6 管理', AdminPermissionGroupsPage],
] as const)('%s: 更新の保存中に一覧が取り直される', (label, page) => {
  it('保存が失敗したら、取り直した最新の値で開き直し、失敗を示す', async () => {
    const w = await mountPage(page)
    if (label.startsWith('W6')) (w.vm as unknown as AdminVm).openEdit({ id: 3 })
    else await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    server.view = 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    arrange('failure')
    await release()
    expect((w.find('[data-testid="pf-perm-4"]').element as HTMLInputElement).checked).toBe(true)
    expect((w.find('[data-testid="pf-perm-2"]').element as HTMLInputElement).checked).toBe(false)
    expect(w.find('[data-testid="pf-error"]').exists()).toBe(true)
  })
})

describe.each([
  ['W7 複製', (vm: AdminVm) => vm.duplicateGroup({ id: 3 }), 'permission-group-duplicate-3', 'permission-group-duplicate-1'],
  ['W8 削除', (vm: AdminVm) => vm.deleteGroup({ id: 3, name: '予定' }), 'permission-group-delete-3', 'permission-group-delete-1'],
] as const)('管理の画面 %s: 応答待ちの同じ対象', (_, run, sameButton, otherButton) => {
  it.each(OUTCOMES)('%s: 応答までは再送できず、完了後は押せる', async (outcome) => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    const release = holdNextWrite()
    void run(vm)
    await settle()
    expect(disabled(w, sameButton)).toBe(true)
    // 単一進行により、別の対象も開始できない。
    expect(disabled(w, otherButton)).toBe(true)
    void run(vm)
    await settle()
    expect(sent()).toHaveLength(1)
    arrange(outcome)
    await release()
    expect(disabled(w, sameButton)).toBe(false)
  })

  it('画面を離れて失敗しても、戻った画面で押せる', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const release = holdNextWrite()
    void run(w.vm as unknown as AdminVm)
    await settle()
    w.unmount()
    arrange('failure')
    await release()
    const back = await mountPage(AdminPermissionGroupsPage)
    expect(disabled(back, sameButton)).toBe(false)
  })
})

describe('管理の画面 W6×W8: 同じグループの更新と削除', () => {
  it('更新の応答を待つ間は、削除できない', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    ;(w.vm as unknown as AdminVm).openEdit({ id: 3 })
    await settle()
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(disabled(w, 'permission-group-delete-3')).toBe(true)
    await release()
    expect(disabled(w, 'permission-group-delete-3')).toBe(false)
  })

  it('削除の応答を待つ間は、編集を単一進行により開始できない', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    const release = holdNextWrite()
    void vm.deleteGroup({ id: 3, name: '予定' })
    await settle()
    vm.openEdit({ id: 3 })
    await settle()
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    server.rejectOnce = [500, 'COMMON_999']
    await release()
    vm.openEdit({ id: 3 })
    await settle()
    expect(disabled(w, 'pf-submit')).toBe(false)
    expect(sent()).toHaveLength(1)
  })
})

describe('管理の画面 W11 割当: 同じグループ・ユーザーの二重送信', () => {
  async function start(w: Page, userId: number) {
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = userId
    await settle()
    return vm
  }

  it.each(OUTCOMES)('%s: 応答までは単一進行により指定し直せず、完了後は送れる', async (outcome) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = await start(w, 42)
    const release = holdNextWrite()
    void vm.assignToUser()
    await settle()
    vm.showAssignDialog = false
    await settle()
    await start(w, 42)
    expect(vm.showAssignDialog).toBe(false)
    void vm.assignToUser()
    await settle()
    expect(sent()).toHaveLength(1)
    arrange(outcome)
    const before = server.gets.groups
    await release()
    expect(server.gets.groups - before).toBe(outcome === 'success' || outcome === 'unknown' ? 1 : 0)
    await start(w, 42)
    expect(assignDisabled(w)).toBe(false)
  })

  it('送る直前に照合し、成功したら一覧を 1 回取り直す（割り当て人数）', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = await start(w, 42)
    const before = server.gets.groups
    await vm.assignToUser()
    await settle()
    // 送る直前の照合と、成功後の取り直し。
    expect(server.gets.groups - before).toBe(2)
  })
})

describe.each(['team', 'organization'] as const)('%s W9/W10 メンバー割当: 保存中に親の割当が変わる', (scopeType) => {
  const member = (ids: number[]) => ({ userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: ids.map(id => ({ id, name: String(id) })) })

  it.each(OUTCOMES)('保存 %s', async (outcome) => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, scopeType, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: member([]) },
      global: { stubs: primeStubs },
    })
    await settle()
    const submit = () => w.find('[data-testid="pg-assign-submit"]')
    const checked = (id: number) => (w.find(`[data-testid="pg-check-${id}"]`).element as HTMLInputElement).checked
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const release = holdNextWrite()
    await submit().trigger('click')
    await settle()
    server.assignments = { 42: [1] }
    await w.setProps({ member: member([1]) })
    await settle()
    arrange(outcome)
    await release()
    if (outcome === 'success') {
      expect(w.emitted('assigned')).toHaveLength(1)
      return
    }
    if (outcome === 'rejected' || outcome === 'unknown') {
      // 開閉に由来する拒否と結果が分からない失敗は、取り直した最新の割当で初期化し直す。
      expect(checked(1)).toBe(true)
      expect(checked(3)).toBe(false)
      return
    }
    expect(w.find('[data-testid="pg-assign-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)
    expect((submit().element as HTMLButtonElement).disabled).toBe(true)
    await submit().trigger('click')
    await settle()
    expect(sent()).toHaveLength(1)
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    expect(checked(1)).toBe(true)
    expect(checked(3)).toBe(false)
  })
})

const memberOf = (userId: number, ids: number[]) => ({ userId, displayName: `利用者${userId}`, roleName: 'MEMBER', permissionGroups: ids.map(id => ({ id, name: String(id) })) })
async function mountMember(userId: number, ids: number[], scopeId = 7) {
  const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
    props: { visible: true, scopeType: 'team' as const, teamSlug: 'team-1', scopeId, canGrantAdminOnly: true, member: memberOf(userId, ids) },
    global: { stubs: primeStubs },
  })
  await settle()
  return w
}

describe('W9×W11: 管理画面の割当追加とメンバー画面の置き換えは、同じメンバーのキーで直列化する', () => {
  async function startAdd() {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const page = await mountPage(AdminPermissionGroupsPage)
    const vm = page.vm as unknown as AdminVm
    vm.openAssign({ id: 1 })
    vm.assignUserId = 42
    await settle()
    const release = holdNextWrite()
    void vm.assignToUser()
    await settle()
    return { page, release }
  }

  it.each(OUTCOMES)('追加 %s の前にメンバー画面を開くと、応答と取り直しまで置き換えられない', async (outcome) => {
    const { page, release } = await startAdd()
    page.unmount()
    const w = await mountMember(42, [])
    expect(w.find('[data-testid="pg-assign-submit"]').exists() && !(w.find('[data-testid="pg-assign-submit"]').element as HTMLButtonElement).disabled).toBe(false)
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    arrange(outcome)
    const before = server.gets.members
    await release()
    expect(server.gets.members - before).toBe(1)
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect((server.writes.at(-1)!.body as { groupIds: number[] }).groupIds).toEqual(outcome === 'success' ? [1, 3] : [3])
  })

  it('追加が完了した後に古い親の一覧で開いても、最新の割当を取り直してから置き換える', async () => {
    const { page, release } = await startAdd()
    page.unmount()
    await release()
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect((server.writes.at(-1)!.body as { groupIds: number[] }).groupIds).toEqual([1, 3])
  })

  it('置き換えの応答を待つ間は、同じメンバーへ追加できず、別のメンバーへは追加できる', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const release = holdNextWrite()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    w.unmount()
    const page = await mountPage(AdminPermissionGroupsPage)
    const vm = page.vm as unknown as AdminVm
    vm.openAssign({ id: 1 })
    vm.assignUserId = 42
    await settle()
    expect(assignDisabled(page)).toBe(true)
    void vm.assignToUser()
    await settle()
    expect(sent()).toHaveLength(1)
    vm.assignUserId = 43
    await settle()
    expect(assignDisabled(page)).toBe(false)
    await release()
  })
})

describe('保存中にスコープを切り替えた後の通知（全経路）', () => {
  const switchScope = async () => {
    useTeamStore().myTeams = [{ id: 7, role: 'ADMIN' }, { id: 8, role: 'ADMIN' }] as never
    useScopeStore().setTeamScope(8, '別のチーム')
    await settle()
  }

  it.each([
    ['W5 作成', async (w: Page): Promise<() => unknown> => {
      await w.find('[data-testid="permission-group-create"]').trigger('click')
      await settle()
      await w.find('[data-testid="admin-pg-name"]').setValue('新規')
      await w.find('[data-testid="pf-perm-2"]').setValue(true)
      return () => w.find('[data-testid="pf-submit"]').trigger('click')
    }],
    ['W6 更新', async (w: Page): Promise<() => unknown> => {
      ;(w.vm as unknown as AdminVm).openEdit({ id: 3 })
      await settle()
      return () => w.find('[data-testid="pf-submit"]').trigger('click')
    }],
    ['W7 複製', async (w: Page): Promise<() => unknown> => () => void (w.vm as unknown as AdminVm).duplicateGroup({ id: 3 })],
    ['W8 削除', async (w: Page): Promise<() => unknown> => () => void (w.vm as unknown as AdminVm).deleteGroup({ id: 3, name: '予定' })],
    ['W11 割当', async (w: Page): Promise<() => unknown> => {
      const vm = w.vm as unknown as AdminVm
      vm.openAssign({ id: 3 })
      vm.assignUserId = 42
      await settle()
      return () => void vm.assignToUser()
    }],
  ] as const)('管理 %s: 旧スコープの失敗は切替先に出さない', async (_, prepare) => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const send = await prepare(w)
    const release = holdNextWrite()
    await send()
    await settle()
    await switchScope()
    arrange('failure')
    await release()
    expect(sent()).toHaveLength(1)
    expect(boundary.error).not.toHaveBeenCalled()
    expect(boundary.warn).not.toHaveBeenCalled()
  })

  it('W9 メンバー割当: 旧スコープの失敗は出さない。閉じただけなら出す', async () => {
    for (const [props, errors] of [[{ teamSlug: 'team-2', scopeId: 8 }, 0], [{ visible: false }, 1]] as const) {
      server.reset()
      resetViewWriteLocks()
      boundary.error.mockReset()
      server.view = 'OPEN'
      server.assignments = { 42: [] }
      const w = await mountMember(42, [])
      await w.find('[data-testid="pg-check-3"]').setValue(true)
      const release = holdNextWrite()
      await w.find('[data-testid="pg-assign-submit"]').trigger('click')
      await settle()
      await w.setProps(props)
      await settle()
      arrange('failure')
      await release()
      expect(boundary.error).toHaveBeenCalledTimes(errors)
      w.unmount()
    }
  })
})

describe.each([
  ['チーム', TeamPermissionGroupsPage],
  ['組織', OrgPermissionGroupsPage],
  ['管理', AdminPermissionGroupsPage],
] as const)('%sの画面: グループの更新の送信直前の照合', (label, page) => {
  async function openEdit() {
    server.view = 'OPEN'
    const w = await mountPage(page)
    if (label === '管理') (w.vm as unknown as AdminVm).openEdit({ id: 3 })
    else await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    return w
  }
  async function save(w: Page) {
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
  }
  const checked = (w: Page, id: number) => (w.find(`[data-testid="pf-perm-${id}"]`).element as HTMLInputElement).checked

  it('一致すれば送る', async () => {
    const w = await openEdit()
    await save(w)
    expect(sent()).toHaveLength(1)
  })

  it('別の場所で変わっていれば送らず、読み込み直すと最新の権限になる', async () => {
    const w = await openEdit()
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    await save(w)
    expect(sent()).toHaveLength(0)
    expect(w.find('[data-testid="pf-changed"]').exists()).toBe(true)
    expect(disabled(w, 'pf-submit')).toBe(true)
    await w.find('[data-testid="pf-reload"]').trigger('click')
    await settle()
    expect(checked(w, 4)).toBe(true)
    expect(checked(w, 2)).toBe(false)
    expect(w.find('[data-testid="pf-changed"]').exists()).toBe(false)
    await save(w)
    expect(sent()).toHaveLength(1)
  })

  it('照合で取り直した表示版が違えば、送信時に表示版が戻っていても送らない', async () => {
    const w = await openEdit()
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    server.view = 'CLOSED'
    let release!: () => void
    server.holdGroups = new Promise<void>((resolve) => { release = resolve })
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    server.view = 'OPEN'
    release()
    await settle()
    expect(sent()).toHaveLength(0)
    expect(server.stored[2]!.permissions).toEqual(['MANAGE_POSTS'])
    expect(boundary.warn).toHaveBeenCalledTimes(1)
  })

  it('照合の取得に失敗したら送らず、エラーを示す', async () => {
    const w = await openEdit()
    server.failGroups = true
    await save(w)
    expect(sent()).toHaveLength(0)
    expect(w.find('[data-testid="pf-error"]').exists()).toBe(true)
  })
})

describe('別のスコープのルートへ移った後の通知', () => {
  it.each([
    ['/teams/probe-b/__probe', 0],
    ['/organizations/probe-a/__probe', 0],
    ['/teams/probe-a/__probe2', 1],
  ] as const)('チーム A で保存中に %s へ移って失敗: エラー通知 %i 回', async (to, errors) => {
    const router = useRouter()
    const empty = { render: () => null }
    router.addRoute({ path: '/teams/:slug/__probe', component: empty })
    router.addRoute({ path: '/teams/:slug/__probe2', component: empty })
    router.addRoute({ path: '/organizations/:slug/__probe', component: empty })
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    await router.push('/teams/probe-a/__probe')
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const release = holdNextWrite()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    w.unmount()
    await router.push(to)
    arrange('failure')
    await release()
    expect(sent()).toHaveLength(1)
    expect(boundary.error).toHaveBeenCalledTimes(errors)
  })
})

describe('中断された遷移の後の通知', () => {
  it('チーム A で保存中に別団体への遷移が中断されて失敗: エラー通知を出す', async () => {
    const router = useRouter()
    const empty = { render: () => null }
    router.addRoute({ path: '/teams/:slug/__abort', component: empty })
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    // マウントが '/' へ移すので、その後に団体 A のルートへ移る。
    await router.push('/teams/abort-a/__abort')
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const release = holdNextWrite()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    w.unmount()
    const remove = router.beforeEach(() => false)
    await router.push('/teams/abort-b/__abort')
    remove()
    expect(router.currentRoute.value.path).toBe('/teams/abort-a/__abort')
    arrange('failure')
    await release()
    expect(sent()).toHaveLength(1)
    expect(boundary.error).toHaveBeenCalledTimes(1)
  })
})

describe('画面の外で選択中のスコープを切り替えた後の通知', () => {
  it('チーム A で保存中にチーム B を選んで失敗: エラー通知を出さない', async () => {
    useScopeStore().setTeamScope(101, 'A')
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const release = holdNextWrite()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    w.unmount()
    useScopeStore().setTeamScope(102, 'B')
    arrange('failure')
    await release()
    expect(sent()).toHaveLength(1)
    expect(boundary.error).not.toHaveBeenCalled()
  })
})

describe.each([
  ['チーム', TeamPermissionGroupsPage],
  ['組織', OrgPermissionGroupsPage],
] as const)('%sの画面: 操作可否を一覧と一緒に取り直す', (_, page) => {
  const create = (w: Page) => w.find('[data-testid="permission-group-create"]')
  async function reload(w: Page) {
    await (w.vm as unknown as { load: () => Promise<void> }).load()
    await settle()
  }
  async function openEdit() {
    server.view = 'OPEN'
    const w = await mountPage(page)
    await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    return w
  }

  it('取り直しで ADMIN でなくなっていれば、操作とダイアログを消して理由を出す', async () => {
    const w = await openEdit()
    server.canGrant = false
    await reload(w)
    expect(create(w).exists()).toBe(false)
    expect(w.find('[data-testid="group-edit-3"]').exists()).toBe(false)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(true)
  })

  it('取り直しで操作可否の確認に失敗したら操作させず、再試行で戻る', async () => {
    const w = await openEdit()
    server.failGrant = true
    await reload(w)
    expect(create(w).exists()).toBe(false)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-groups-editable-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(false)
    server.failGrant = false
    await w.find('[data-testid="permission-groups-editable-retry"]').trigger('click')
    await settle()
    expect(create(w).exists()).toBe(true)
    expect(w.find('[data-testid="permission-groups-editable-error"]').exists()).toBe(false)
  })
})

/**
 * グループ本体の書き込みと、同じグループの割当・複製。
 *
 * | グループの更新           | ほかの入力中 | 割当・複製の開始 | そのグループの割当ダイアログ        |
 * | 応答待ち                 | 問わない     | 止める           | 読み込み中で割り当てられない        |
 * | 成功・一覧の取り直し待ち | あり（保留） | 止める           | 最新のグループに揃えてから操作できる |
 * | 成功・取り直し済み       | なし         | できる           | 最新                                |
 * | 閉じた後の失敗           | なし         | できる           | 最新に揃えてから操作できる          |
 */
describe('管理の画面: グループの更新中の割当・複製', () => {
  const rowDisabled = (w: Page, op: 'assign' | 'duplicate', id = 3) => disabled(w, `permission-group-${op}-${id}`)
  async function saveAndClose(w: Page) {
    const vm = w.vm as unknown as AdminVm
    vm.openEdit({ id: 3 })
    await settle()
    await w.find('[data-testid="admin-pg-name"]').setValue('改名後')
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    return release
  }
  async function mountAdmin() {
    server.view = 'OPEN'
    return mountPage(AdminPermissionGroupsPage)
  }
  async function openAssign(w: Page) {
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    await settle()
    vm.assignUserId = 42
    await settle()
  }
  it('応答待ちは割当・複製を開始できず、取り直した後にできる', async () => {
    const w = await mountAdmin()
    const release = await saveAndClose(w)
    for (const op of ['assign', 'duplicate'] as const) {
      expect(rowDisabled(w, op), op).toBe(true)
    }
    await (w.vm as unknown as AdminVm).duplicateGroup({ id: 3 })
    expect(sent()).toHaveLength(1)
    await release()
    for (const op of ['assign', 'duplicate'] as const) expect(rowDisabled(w, op), op).toBe(false)
    expect(w.text()).toContain('改名後')
  })

  it('応答待ちは割当ダイアログを単一進行により開けず、開き直すと最新のグループになる', async () => {
    const w = await mountAdmin()
    const release = await saveAndClose(w)
    await openAssign(w)
    expect((w.vm as unknown as AdminVm).showAssignDialog).toBe(false)
    await (w.vm as unknown as AdminVm).assignToUser()
    expect(sent()).toHaveLength(1)
    await release()
    await w.find('[data-testid="permission-group-assign-3"]').trigger('click')
    await settle()
    ;(w.vm as unknown as AdminVm).assignUserId = 42
    await settle()
    expect((w.vm as unknown as { selectedGroup: { name: string } }).selectedGroup.name).toBe('改名後')
    expect(assignDisabled(w)).toBe(false)
    // 見出し（対象のグループ名）も最新になる。
    const headers = w.findAllComponents(primeStubs.Dialog).map(d => String(d.vm.$attrs.header ?? d.props('header') ?? ''))
    expect(headers.some(header => header.includes('改名後'))).toBe(true)
  })

  it('応答待ちは作成も単一進行により開始できず、完了後は割当・複製を開始できる', async () => {
    const w = await mountAdmin()
    const release = await saveAndClose(w)
    expect(disabled(w, 'permission-group-create')).toBe(true)
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    expect(openDialogs(w)).toBe(0)
    await release()
    for (const op of ['assign', 'duplicate'] as const) expect(rowDisabled(w, op), op).toBe(false)
  })

  it('閉じた後に失敗しても止めたままにせず、割当ダイアログは最新を取り直してから操作できる', async () => {
    const w = await mountAdmin()
    const release = await saveAndClose(w)
    arrange('failure')
    await release()
    expect(rowDisabled(w, 'assign')).toBe(false)
    server.stored[2]!.name = '別の場所で改名'
    boundary.error.mockReset()
    await openAssign(w)
    // 開いた後の確認で、見ていた内容と違えば閉じて知らせる。開き直す(選び直す)と操作できる。
    expect((w.vm as unknown as AdminVm).showAssignDialog).toBe(false)
    expect(boundary.error).toHaveBeenCalledWith(useNuxtApp().$i18n.t('teamAffiliations.group_form.changed_elsewhere'))
    await openAssign(w)
    expect(assignDisabled(w)).toBe(false)
    expect((w.vm as unknown as { selectedGroup: { name: string } }).selectedGroup.name).toBe('別の場所で改名')
  })
})

describe('管理の画面: 割当ダイアログの取り直しは一覧と同じ版付きの取得', () => {
  /** 編集の保存が閉じた後に失敗し、ロックが残った状態にする。 */
  async function failAfterClose() {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openEdit({ id: 3 })
    await settle()
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    arrange('failure')
    await release()
    return w
  }
  async function openAssign(w: Page) {
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    await settle()
    vm.assignUserId = 42
    await settle()
    return vm
  }

  it('取り直したら制限対象になっていれば、一覧に反映し、理由を出して割り当てない', async () => {
    const w = await failAfterClose()
    server.stored[2]!.permissions = ['MANAGE_FILES']
    server.view = 'CLOSED'
    const vm = await openAssign(w)
    expect(vm.showAssignDialog).toBe(true)
    expect(w.find('[data-testid="admin-pg-assign-restricted"]').exists()).toBe(true)
    expect(assignDisabled(w)).toBe(true)
    expect(w.find('[data-testid="group-restricted-3"]').exists()).toBe(true)
    const before = sent().length
    await vm.assignToUser()
    await settle()
    expect(sent()).toHaveLength(before)
  })

  it('取り直して開閉が変わっていれば、今の一覧の表示版で割り当てる', async () => {
    const w = await failAfterClose()
    server.view = 'CLOSED'
    const vm = await openAssign(w)
    expect(vm.showAssignDialog).toBe(true)
    expect(w.find('[data-testid="admin-pg-assign-restricted"]').exists()).toBe(false)
    await vm.assignToUser()
    await settle()
    expect(server.writes.at(-1)!.headers).toMatchObject({ 'X-Extended-Scope-View': 'CLOSED' })
  })
})

describe.each([
  ['チーム', TeamPermissionGroupsPage, 'team', 77],
  ['組織', OrgPermissionGroupsPage, 'organization', 88],
] as const)('%s: グループの更新中のメンバー割当', (_, page, scopeType, scopeId) => {
  it('画面を離れて割当ダイアログを開くと、完了後に最新のグループを取り直してから操作できる', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const groups = await mountPage(page)
    await groups.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    await groups.find('[data-testid="pf-name"]').setValue('改名後')
    const release = holdNextWrite()
    await groups.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    groups.unmount()
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, scopeType, teamSlug: 'team-1', scopeId, canGrantAdminOnly: true, member: memberOf(42, []) },
      global: { stubs: primeStubs },
    })
    await settle()
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    expect(w.find('[data-testid="pg-assign-submit"]').exists()).toBe(false)
    await release()
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(true)
    expect(w.text()).toContain('改名後')
  })
})

describe('保存の開始時と完了時のスコープが違えば通知しない', () => {
  it.each([
    ['/admin/__from', '/organizations/other/__to', 0],
    ['/admin/__from', '/__plain', 0],
    ['/teams/from-a/__from', '/__plain', 0],
    ['/admin/__from', '/admin/__to', 1],
    ['/teams/from-a/__from', '/teams/from-a/__from', 1],
  ] as const)('%s で保存中に %s へ移って失敗: エラー通知 %i 回', async (from, to, errors) => {
    const router = useRouter()
    const empty = { render: () => null }
    for (const path of ['/admin/__from', '/admin/__to', '/organizations/:slug/__to', '/teams/:slug/__from', '/__plain']) {
      router.addRoute({ path, component: empty })
    }
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    await router.push(from)
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const release = holdNextWrite()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    w.unmount()
    await router.push(to)
    expect(router.currentRoute.value.path).toBe(to)
    arrange('failure')
    await release()
    expect(sent()).toHaveLength(1)
    expect(boundary.error).toHaveBeenCalledTimes(errors)
  })
})

describe('管理の画面: 照合の不一致で閉じた後の複製', () => {
  const duplicates = () => sent().filter(write => write.includes('duplicate'))
  async function staleAndClose() {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openEdit({ id: 3 })
    await settle()
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pf-changed"]').exists()).toBe(true)
    await closeForm(w)
    return w
  }
  async function duplicate(w: Page) {
    await w.find('[data-testid="permission-group-duplicate-3"]').trigger('click')
    await settle()
  }

  it('画面の内容が古ければ複製せずに取り直し、見直した後の操作で複製する', async () => {
    const w = await staleAndClose()
    const before = server.gets.groups
    await duplicate(w)
    expect(duplicates()).toHaveLength(0)
    expect(server.gets.groups - before).toBe(1)
    expect(boundary.error).toHaveBeenCalledTimes(1)
    await duplicate(w)
    expect(duplicates()).toHaveLength(1)
  })

  it('取り直しに失敗したら複製しない', async () => {
    const w = await staleAndClose()
    server.failGroups = true
    await duplicate(w)
    expect(duplicates()).toHaveLength(0)
  })
})

/** 利用者の操作（× ボタン・Esc・外側クリック）でダイアログを閉じようとする。 */
async function tryClose(w: Page) {
  for (const dialog of w.findAllComponents(primeStubs.Dialog)) {
    if (dialog.props('visible')) dialog.vm.$emit('update:visible', false)
  }
  await settle()
}
const openDialogs = (w: Page) => w.findAll('[data-testid="stub-dialog"]').length

describe('単一進行: 管理の画面', () => {
  const START = ['permission-group-create', 'permission-group-edit-3', 'permission-group-duplicate-3', 'permission-group-assign-3', 'permission-group-delete-3']
  const allDisabled = (w: Page, expected: boolean) => {
    for (const testid of START) expect(disabled(w, testid), testid).toBe(expected)
  }
  async function mountAdmin() {
    server.view = 'OPEN'
    return mountPage(AdminPermissionGroupsPage)
  }

  it('保存中は閉じられず、ほかの書き込みを始められない', async () => {
    const w = await mountAdmin()
    const vm = w.vm as unknown as AdminVm
    vm.openEdit({ id: 3 })
    await settle()
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(disabled(w, 'pf-cancel')).toBe(true)
    await tryClose(w)
    expect(openDialogs(w)).toBe(1)
    allDisabled(w, true)
    vm.openAssign({ id: 1 })
    await vm.duplicateGroup({ id: 3 })
    await vm.deleteGroup({ id: 1, name: '混在' })
    await settle()
    expect(vm.showAssignDialog).toBe(false)
    expect(sent()).toHaveLength(1)
    await release()
    await tryClose(w)
    expect(openDialogs(w)).toBe(0)
    allDisabled(w, false)
  })

  it('割当の保存中は閉じられない', async () => {
    const w = await mountAdmin()
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    await settle()
    vm.assignUserId = 42
    await settle()
    const release = holdNextWrite()
    void vm.assignToUser()
    await settle()
    expect(disabled(w, 'admin-pg-assign-cancel')).toBe(true)
    await tryClose(w)
    expect(vm.showAssignDialog).toBe(true)
    allDisabled(w, true)
    await release()
    expect(vm.showAssignDialog).toBe(false)
    allDisabled(w, false)
  })

  /** 照合の不一致で閉じた状態（未解消のロックが残り、複製の前に取り直す）。 */
  async function staleClose(w: Page, id: number) {
    ;(w.vm as unknown as AdminVm).openEdit({ id })
    await settle()
    server.stored[id - 1]!.name = '別の場所で改名'
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    boundary.error.mockReset()
  }

  it('複製の前の取り直し中は、ほかのグループの作成・編集を始められない', async () => {
    const w = await mountAdmin()
    const vm = w.vm as unknown as AdminVm
    await staleClose(w, 3)
    let releaseList!: () => void
    server.holdGroups = new Promise<void>((resolve) => { releaseList = resolve })
    await w.find('[data-testid="permission-group-duplicate-3"]').trigger('click')
    await settle()
    for (const testid of ['permission-group-create', 'permission-group-edit-1']) expect(disabled(w, testid), testid).toBe(true)
    vm.openEdit({ id: 1 })
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    expect(openDialogs(w)).toBe(0)
    releaseList()
    await settle()
  })

  it('複製の前の取り直しで制限対象になっていれば、送らずに理由を出す', async () => {
    const w = await mountAdmin()
    await staleClose(w, 1)
    server.view = 'CLOSED'
    const before = sent().length
    await w.find('[data-testid="permission-group-duplicate-1"]').trigger('click')
    await settle()
    expect(sent()).toHaveLength(before)
    expect(boundary.error).toHaveBeenCalledTimes(1)
    expect(boundary.error).toHaveBeenCalledWith(useNuxtApp().$i18n.t('teamAffiliations.group_form.extended_scope_restricted'))
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
  })
})

describe.each([
  ['チーム', TeamPermissionGroupsPage],
  ['組織', OrgPermissionGroupsPage],
] as const)('単一進行: %sの権限グループ画面', (_, page) => {
  it('保存中は閉じられず、ほかの作成・編集を始められない', async () => {
    server.view = 'OPEN'
    const w = await mountPage(page)
    await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(disabled(w, 'pf-cancel')).toBe(true)
    await tryClose(w)
    expect(openDialogs(w)).toBe(1)
    for (const testid of ['permission-group-create', 'group-edit-1']) expect(disabled(w, testid), testid).toBe(true)
    await release()
    await tryClose(w)
    expect(openDialogs(w)).toBe(0)
    for (const testid of ['permission-group-create', 'group-edit-1']) expect(disabled(w, testid), testid).toBe(false)
  })
})

/** 開いているフォームの入力欄（名前・対象ロール・権限）。 */
const formInputs = (w: Page) => w.findComponent(TeamPermissionGroupFormDialog).findAll('input, select')
const locked = (inputs: ReturnType<typeof formInputs>) => inputs.map(input => (input.element as HTMLInputElement).disabled)

describe.each([
  ['チーム', TeamPermissionGroupsPage],
  ['組織', OrgPermissionGroupsPage],
  ['管理', AdminPermissionGroupsPage],
] as const)('%sの画面: 保存中の入力欄', (label, page) => {
  async function save() {
    server.view = 'OPEN'
    const w = await mountPage(page)
    if (label === '管理') (w.vm as unknown as AdminVm).openEdit({ id: 3 })
    else await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    expect(locked(formInputs(w))).toContain(false)
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    return { w, release }
  }

  it('保存中は、どの入力欄も変更できない', async () => {
    const { w, release } = await save()
    expect(formInputs(w).length).toBeGreaterThan(2)
    expect(locked(formInputs(w))).not.toContain(false)
    await release()
  })

  it('保存中に監視対象が変わっても、完了までは保存状態が解除されない', async () => {
    const { w, release } = await save()
    // 利用者は変えられないが、監視が走っても閉じられるようにはしない。
    const form = w.findComponent(TeamPermissionGroupFormDialog)
    const props = form.props() as { group: { id: number } | null }
    Object.assign(form.vm.$.props, { group: { ...props.group, id: 1 } })
    await settle()
    expect(disabled(w, 'pf-cancel')).toBe(true)
    await tryClose(w)
    expect(openDialogs(w)).toBe(1)
    expect(locked(formInputs(w))).not.toContain(false)
    await release()
    expect(disabled(w, 'pf-cancel')).toBe(false)
    expect(locked(formInputs(w))).toContain(false)
  })
})

describe('管理の画面: 割当の保存中の入力欄', () => {
  const userInput = (w: Page) => w.find('#admin-pg-assign-user').element as HTMLInputElement
  async function save() {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    await settle()
    vm.assignUserId = 42
    await settle()
    expect(userInput(w).disabled).toBe(false)
    const release = holdNextWrite()
    void vm.assignToUser()
    await settle()
    return { w, vm, release }
  }

  it('保存中は、ユーザー ID を変更できない', async () => {
    const { w, release } = await save()
    expect(userInput(w).disabled).toBe(true)
    await release()
  })

  it('保存中にユーザー ID が変わっても、完了までは閉じられない', async () => {
    const { w, vm, release } = await save()
    vm.assignUserId = 43
    await settle()
    expect(vm.saving).toBe(true)
    expect(disabled(w, 'admin-pg-assign-cancel')).toBe(true)
    await tryClose(w)
    expect(vm.showAssignDialog).toBe(true)
    await release()
    expect(vm.saving).toBe(false)
    expect(disabled(w, 'admin-pg-assign-cancel')).toBe(false)
    expect(userInput(w).disabled).toBe(false)
  })
})

describe('取り直し・照合の途中で画面が破棄されたら中止する（API を呼ばない）', () => {
  function holdGroups() {
    let release!: () => void
    server.holdGroups = new Promise<void>((resolve) => { release = resolve })
    return async () => {
      release()
      await settle()
    }
  }

  it('管理: 複製の前の取り直しの途中', async () => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openEdit({ id: 3 })
    await settle()
    // 照合の不一致で、未解消のロックを残す。
    server.stored[2]!.name = '別の場所で改名'
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    // 画面の内容と取り直す内容が同じ（古い一覧のまま照合すると複製が送られる）。
    server.stored[2]!.name = '予定'
    boundary.error.mockReset()
    const release = holdGroups()
    await w.find('[data-testid="permission-group-duplicate-3"]').trigger('click')
    await settle()
    w.unmount()
    await release()
    expect(sent()).toHaveLength(0)
    expect(boundary.error).not.toHaveBeenCalled()
  })

  it.each([
    ['チーム', TeamPermissionGroupsPage],
    ['組織', OrgPermissionGroupsPage],
    ['管理', AdminPermissionGroupsPage],
  ] as const)('%s: グループの更新の保存前の照合の途中', async (label, page) => {
    server.view = 'OPEN'
    const w = await mountPage(page)
    if (label === '管理') (w.vm as unknown as AdminVm).openEdit({ id: 3 })
    else await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    const release = holdGroups()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    w.unmount()
    await release()
    expect(sent()).toHaveLength(0)
  })

  it('メンバー割当: 保存前の照合の途中', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    w.unmount()
    release()
    await settle()
    expect(sent()).toHaveLength(0)
  })
})

describe('ロックが残る対象の削除は照合が通るまで API を呼ばない', () => {
  const confirm = vi.fn(() => true)
  const deletes = () => sent().filter(write => write.startsWith('DELETE'))
  beforeEach(() => {
    confirm.mockClear()
    vi.stubGlobal('confirm', confirm)
  })

  /** 編集の保存前の照合で別の場所の変更を見つけ、読み込み直さずに閉じた状態。 */
  async function staleAndClose(id: number) {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    ;(w.vm as unknown as AdminVm).openEdit({ id })
    await settle()
    server.stored[id - 1]!.name = '別の場所で改名'
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    boundary.error.mockReset()
    return w
  }
  async function remove(w: Page, id: number) {
    await w.find(`[data-testid="permission-group-delete-${id}"]`).trigger('click')
    await settle()
  }

  it('内容が変わっていれば、削除の確認を出さずに中止し、見直した後の操作で削除する', async () => {
    const w = await staleAndClose(3)
    const before = server.gets.groups
    await remove(w, 3)
    expect(server.gets.groups - before).toBe(1)
    expect(confirm).not.toHaveBeenCalled()
    expect(deletes()).toHaveLength(0)
    expect(boundary.error).toHaveBeenCalledWith(useNuxtApp().$i18n.t('teamAffiliations.group_form.changed_elsewhere'))
    expect(w.text()).toContain('別の場所で改名')
    await remove(w, 3)
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(confirm).toHaveBeenCalledWith(expect.stringContaining('別の場所で改名'))
    expect(deletes()).toHaveLength(1)
  })

  it('取り直しが終わるまで確認を出さず、内容が同じなら確認して削除する', async () => {
    const w = await staleAndClose(3)
    server.stored[2]!.name = '予定'
    let release!: () => void
    server.holdGroups = new Promise<void>((resolve) => { release = resolve })
    await remove(w, 3)
    expect(confirm).not.toHaveBeenCalled()
    expect(deletes()).toHaveLength(0)
    release()
    await settle()
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(deletes()).toHaveLength(1)
  })

  it('閉鎖中の割当禁止のグループも、内容が同じなら削除できる', async () => {
    const w = await staleAndClose(1)
    server.stored[0]!.name = '混在'
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    await remove(w, 1)
    expect(deletes()).toHaveLength(1)
  })

  it.each(['取り直しの失敗', '取り直しの途中で画面を離れる'] as const)('%s は削除しない', async (kind) => {
    const w = await staleAndClose(3)
    server.stored[2]!.name = '予定'
    let release = () => {}
    if (kind === '取り直しの失敗') server.failGroups = true
    else server.holdGroups = new Promise<void>((resolve) => { release = resolve })
    await remove(w, 3)
    if (kind !== '取り直しの失敗') w.unmount()
    release()
    await settle()
    expect(confirm).not.toHaveBeenCalled()
    expect(deletes()).toHaveLength(0)
  })

  it.each([
    ['チーム', TeamPermissionGroupsPage],
    ['組織', OrgPermissionGroupsPage],
  ] as const)('%s: 照合の不一致で残った対象は、取り直せるまで更新を送れない', async (_, page) => {
    server.view = 'OPEN'
    const w = await mountPage(page)
    await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    server.stored[2]!.name = '別の場所で改名'
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    server.failGroups = true
    await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    expect(sent()).toHaveLength(0)
  })

  it('メンバー割当: 照合の不一致で残った対象は、取り直せるまで置き換えを送れない', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    server.assignments = { 42: [1] }
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    await w.setProps({ visible: false })
    server.failMembers = true
    await w.setProps({ visible: true })
    await settle()
    expect(w.find('[data-testid="pg-assign-submit"]').exists()).toBe(false)
    expect(sent()).toHaveLength(0)
  })

  it('グループの削除・割当の解除を呼ぶ画面は、管理の権限グループ画面だけ', () => {
    const root = resolve(process.cwd(), 'app')
    function vueFiles(dir: string): string[] {
      return readdirSync(dir).flatMap((name) => {
        const path = join(dir, name)
        if (statSync(path).isDirectory()) return vueFiles(path)
        return name.endsWith('.vue') ? [path] : []
      })
    }
    const callers = vueFiles(root)
      .filter(file => /\b(deletePermissionGroup|unassignPermissionGroup)\(/.test(readFileSync(file, 'utf8')))
      .map(file => file.slice(root.length + 1))
    expect(callers).toEqual(['pages/admin/permission-groups.vue'])
  })
})

describe('照合中に対象が無効になったら API を呼ばない: グループの更新', () => {
  it.each([
    ['チーム', TeamPermissionGroupsPage],
    ['組織', OrgPermissionGroupsPage],
    ['管理', AdminPermissionGroupsPage],
  ] as const)('%s: 保存前の照合中に、一覧から対象の行が消える', async (label, page) => {
    server.view = 'OPEN'
    const w = await mountPage(page)
    if (label === '管理') (w.vm as unknown as AdminVm).openEdit({ id: 3 })
    else await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    let release!: () => void
    server.holdGroups = new Promise<void>((resolve) => { release = resolve })
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    // 開閉が変わって一覧が取り直され、対象はもう無い。
    server.stored.splice(2, 1)
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    release()
    await settle()
    expect(sent()).toHaveLength(0)
  })
})

describe('メンバー割当のダイアログは、同じスコープの書き込みの完了を一覧に反映する', () => {
  async function adminCreate() {
    const page = await mountPage(AdminPermissionGroupsPage)
    await page.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await page.find('[data-testid="admin-pg-name"]').setValue('新規')
    await page.find('[data-testid="pf-perm-2"]').setValue(true)
    return page
  }
  const checked = (w: Awaited<ReturnType<typeof mountMember>>, id: number) =>
    (w.find(`[data-testid="pg-check-${id}"]`).element as HTMLInputElement).checked
  beforeEach(() => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
  })

  it('進行中の作成の完了後に、開いたダイアログに新しいグループが出る', async () => {
    const page = await adminCreate()
    const release = holdNextWrite()
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    page.unmount()
    const w = await mountMember(42, [])
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    await release()
    expect(w.find('[data-testid="pg-check-4"]').exists()).toBe(true)
  })

  it('開いている間に作成が完了したら一覧に加わり、選択は保たれる', async () => {
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const page = await adminCreate()
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-check-4"]').exists()).toBe(true)
    expect(checked(w, 3)).toBe(true)
    expect(w.find('[data-testid="pg-groups-removed"]').exists()).toBe(false)
  })

  it('開いている間に選択中のグループが削除されたら、選択から外して知らせる', async () => {
    vi.stubGlobal('confirm', () => true)
    server.applyDeletes = true
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    await w.find('[data-testid="pg-check-2"]').setValue(true)
    const page = await mountPage(AdminPermissionGroupsPage)
    await page.find('[data-testid="permission-group-delete-3"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    expect(checked(w, 2)).toBe(true)
    expect(w.find('[data-testid="pg-groups-removed"]').text()).toContain('予定')
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [2] })
  })
})

describe('送信可能条件: 照合中に前提が崩れたら送らない', () => {
  function hold(key: 'holdMembers' | 'holdGroups') {
    let release!: () => void
    server[key] = new Promise<void>((resolve) => { release = resolve })
    return async () => {
      release()
      await settle()
    }
  }

  it.each([
    ['操作権限を失う', [{ canGrantAdminOnly: false }]],
    ['操作権限を失って戻る', [{ canGrantAdminOnly: false }, { canGrantAdminOnly: true }]],
    ['対象の行が消える', [{ targetMissing: true }]],
    ['対象のロールが変わる', [{ member: { ...memberOf(42, []), roleName: 'DEPUTY_ADMIN' } }]],
    ['別のメンバーになる', [{ member: memberOf(43, []) }]],
  ] as const)('メンバー割当: %s', async (_, changes) => {
    server.view = 'OPEN'
    server.assignments = { 42: [], 43: [] }
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const release = hold('holdMembers')
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    for (const change of changes) {
      await w.setProps(change)
      await settle()
    }
    await release()
    expect(sent()).toHaveLength(0)
  })

  it.each([
    ['操作権限を失う', [false]],
    ['操作権限を失って戻る', [false, true]],
  ] as const)('グループの更新: %s', async (_, changes) => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    ;(w.vm as unknown as AdminVm).openEdit({ id: 3 })
    await settle()
    const release = hold('holdGroups')
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    const form = w.findComponent(TeamPermissionGroupFormDialog)
    for (const canGrantAdminOnly of changes) {
      Object.assign(form.vm.$.props, { canGrantAdminOnly })
      await settle()
    }
    await release()
    expect(sent()).toHaveLength(0)
  })

  it('管理の割当: 対象のグループが一覧から消えたらダイアログが閉じ、送らない', async () => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    await settle()
    vm.assignUserId = 42
    await settle()
    server.stored.splice(2, 1)
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    expect(vm.showAssignDialog).toBe(false)
    await vm.assignToUser()
    await settle()
    expect(sent()).toHaveLength(0)
  })
})

describe('割当ダイアログの一覧の取り直し: 重ねて取らず、後の失敗で消さない', () => {
  async function adminCreate() {
    const page = await mountPage(AdminPermissionGroupsPage)
    await page.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await page.find('[data-testid="admin-pg-name"]').setValue('新規')
    await page.find('[data-testid="pf-perm-2"]').setValue(true)
    return page
  }
  beforeEach(() => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
  })

  it('進行中の作成を待って開いたときは、一覧を 1 回だけ取る', async () => {
    const page = await adminCreate()
    const release = holdNextWrite()
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    page.unmount()
    const before = server.gets.groups
    const w = await mountMember(42, [])
    await release()
    expect(server.gets.groups - before).toBe(1)
    expect(w.find('[data-testid="pg-check-4"]').exists()).toBe(true)
  })

  it('書き込みより前に始めた取得の途中で作成が完了したら、取り直す', async () => {
    const page = await adminCreate()
    let releaseList!: () => void
    server.holdGroups = new Promise<void>((resolve) => { releaseList = resolve })
    const w = await mountMember(42, [])
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    releaseList()
    await settle()
    expect(w.find('[data-testid="pg-check-4"]').exists()).toBe(true)
  })

  it.each([403, 404])('後の取り直しが %i なら、前の一覧を残さず「見つかりません」にする', async (status) => {
    useScopeNotFound().reset()
    const w = await mountMember(42, [])
    const page = await adminCreate()
    server.failGroupsAfterWrite = true
    server.groupsFailure = status
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
    expect(useScopeNotFound().notFound.value).toBe(true)
  })

  it('後の取り直しが失敗しても一覧と選択を消さず、読み込み直すまで保存させない', async () => {
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const page = await adminCreate()
    server.failGroupsAfterWrite = true
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    const checked = () => (w.find('[data-testid="pg-check-3"]').element as HTMLInputElement).checked
    const submit = () => w.find('[data-testid="pg-assign-submit"]').element as HTMLButtonElement
    expect(checked()).toBe(true)
    expect(w.find('[data-testid="pg-list-stale"]').exists()).toBe(true)
    expect(submit().disabled).toBe(true)
    server.failGroups = false
    await w.find('[data-testid="pg-list-reload"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-check-4"]').exists()).toBe(true)
    expect(checked()).toBe(true)
    expect(w.find('[data-testid="pg-list-stale"]').exists()).toBe(false)
    expect(submit().disabled).toBe(false)
  })
})

describe('メンバー 1 人への書き込みは、画面をまたいで同じロックと印を使う', () => {
  type TableVm = { changeRole: (userId: number, roleId: number) => Promise<void> }
  beforeEach(() => {
    server.view = 'CLOSED'
    server.assignments = { 42: [], 43: [] }
    useTeamStore().myTeams = [{ id: 7, slug: 'team-1', role: 'ADMIN' }] as never
    vi.stubGlobal('confirm', vi.fn(() => true))
  })
  afterEach(() => vi.unstubAllGlobals())

  async function mountTable() {
    const w = await mountSuspended(MemberTable, {
      props: { scopeType: 'team' as const, scopeId: 'team-1', profileScopeId: 7, canChangeRole: true, canRemove: true, canAssignPermissionGroups: true, canManageAssignedMembers: true },
      global: { stubs },
    })
    await settle()
    return w
  }
  type Table = Awaited<ReturnType<typeof mountTable>>
  const off = (w: Table, testid: string) => (w.find(`[data-testid="${testid}"]`).element as HTMLButtonElement).disabled
  const changeRole = (w: Table) => { void (w.vm as unknown as TableVm).changeRole(42, 3) }
  const remove = (w: Table) => w.find('[data-testid="member-remove-42"]').trigger('click')
  const color = (w: Table) => w.findAllComponents(primeStubs.Select)
    .find(select => !select.attributes('data-testid'))!.vm.$emit('update:modelValue', '#ff0000')
  const START = { role: changeRole, remove, color } as const
  function expectRowOff(w: Table, expected: boolean) {
    for (const testid of ['member-role-select-42', 'member-remove-42', 'member-permission-groups-42']) {
      expect(off(w, testid), testid).toBe(expected)
    }
  }
  async function adminAssign() {
    const page = await mountPage(AdminPermissionGroupsPage)
    const vm = page.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    await settle()
    vm.assignUserId = 42
    await settle()
    return { page, vm }
  }

  it.each(['role', 'remove', 'color'] as const)('一覧の %s の応答待ちの間は、管理画面から同じ利用者へ割り当てない', async (kind) => {
    const table = await mountTable()
    const release = holdNextWrite()
    await START[kind](table)
    await settle()
    const { page, vm } = await adminAssign()
    expect(assignDisabled(page)).toBe(true)
    void vm.assignToUser()
    await settle()
    expect(sent()).toHaveLength(1)
    await release()
    expect(assignDisabled(page)).toBe(false)
  })

  it('管理画面の割当の応答待ちの間は、一覧から同じ利用者を書き換えない', async () => {
    const table = await mountTable()
    const { vm } = await adminAssign()
    const release = holdNextWrite()
    void vm.assignToUser()
    await settle()
    expectRowOff(table, true)
    expect(off(table, 'member-remove-43')).toBe(false)
    changeRole(table)
    await remove(table)
    await settle()
    expect(sent()).toHaveLength(1)
    await release()
    expectRowOff(table, false)
  })

  describe.each(['role', 'remove', 'color', 'assign'] as const)('%s の応答待ちに一覧を離れて戻る', (kind) => {
    async function leaveAndReturn() {
      const left = await mountTable()
      const release = holdNextWrite()
      let dialog: Awaited<ReturnType<typeof mountMember>> | undefined
      if (kind === 'assign') {
        dialog = await mountMember(42, [])
        await dialog.find('[data-testid="pg-check-3"]').setValue(true)
        await dialog.find('[data-testid="pg-assign-submit"]').trigger('click')
      }
      else await START[kind](left)
      await settle()
      expect(sent()).toHaveLength(1)
      left.unmount()
      dialog?.unmount()
      return { release, back: await mountTable() }
    }

    it.each(['success', 'unknown'] as const)('完了(%s)後に、戻った一覧が取り直して操作できる', async (outcome) => {
      const { release, back } = await leaveAndReturn()
      expectRowOff(back, true)
      const before = server.gets.members
      arrange(outcome)
      await release()
      expect(server.gets.members - before).toBe(1)
      expectRowOff(back, false)
    })

    it('完了後の取り直しが失敗したら操作させず、再試行で解除する', async () => {
      const { release, back } = await leaveAndReturn()
      server.failMembers = true
      await release()
      expectRowOff(back, true)
      expect(off(back, 'member-remove-43')).toBe(true)
      server.failMembers = false
      await back.find('[data-testid="member-list-retry"]').trigger('click')
      await settle()
      expectRowOff(back, false)
    })

    it('確定した拒否なら、取り直さずに操作できる', async () => {
      const { release, back } = await leaveAndReturn()
      const before = server.gets.members
      arrange('failure')
      await release()
      expect(server.gets.members - before).toBe(0)
      expectRowOff(back, false)
    })
  })
})

describe('書き込みの結果が分からないとき（全書き込み共通）', () => {
  async function openEditForm() {
    server.view = 'OPEN'
    const w = await mountPage(TeamPermissionGroupsPage)
    await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-name"]').setValue('改名後')
    return w
  }

  it.each([503, 0, 408])('更新が反映後に失敗(%s)したら一覧を取り直し、取り直しが済むまで再送しない', async (status) => {
    const w = await openEditForm()
    server.applyThenFail = status
    let release!: () => void
    const before = server.gets.groups
    const original = boundary.api.getMockImplementation()!
    const gate = new Promise<void>((resolve) => { release = resolve })
    let written = false
    boundary.api.mockImplementation(async (url: string, o) => {
      if ((o?.method ?? 'GET') !== 'GET') written = true
      else if (written && /\/permission-groups$/.test(url)) await gate
      return original(url, o)
    })
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    // 取り直しの間は保存の操作を出さない（出ていても送らない）。
    const again = w.find('[data-testid="pf-submit"]')
    if (again.exists()) await again.trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
    release()
    await settle()
    expect(server.gets.groups).toBeGreaterThan(before)
    expect(w.text()).toContain('改名後')
  })

  it('確定した拒否(400)では、一覧を取り直さない', async () => {
    const w = await openEditForm()
    server.rejectOnce = [400, 'COMMON_001']
    const before = server.gets.groups
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    // 送る直前の照合の 1 回だけ。
    expect(server.gets.groups - before).toBe(1)
  })

  it.each(['duplicate', 'delete'] as const)('管理画面の %s が失敗(503)したら一覧を取り直す', async (kind) => {
    server.view = 'OPEN'
    vi.stubGlobal('confirm', vi.fn(() => true))
    const w = await mountPage(AdminPermissionGroupsPage)
    server.applyThenFail = 503
    const before = server.gets.groups
    await w.find(`[data-testid="permission-group-${kind}-3"]`).trigger('click')
    await settle()
    // 照合の 1 回と、取り直しの 1 回。
    expect(server.gets.groups - before).toBe(2)
    vi.unstubAllGlobals()
  })
})

describe('更新元の画面がなくなった後: ロックは書き込みの完了で解除され、割当の一覧 GET は 1 回', () => {
  /** チームの権限グループ画面で更新を送り、応答の前に画面を離れる。 */
  async function saveAndLeave() {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const page = await mountPage(TeamPermissionGroupsPage)
    await page.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    await page.find('[data-testid="pf-name"]').setValue('改名後')
    const release = holdNextWrite()
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    page.unmount()
    return release
  }
  async function openCounted(w: Awaited<ReturnType<typeof mountMember>>) {
    await w.setProps({ visible: false })
    const before = server.gets.groups
    await w.setProps({ visible: true })
    await settle()
    return server.gets.groups - before
  }

  it.each(OUTCOMES)('保存 %s: 画面がなくても、完了でロックが解除される', async (outcome) => {
    const release = await saveAndLeave()
    arrange(outcome)
    await release()
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0, writing: 0, unsettled: 0 })
  })

  // チームの画面の teamId はシェルの numericId（77）。割当ダイアログも同じ値で開く。
  it.each(OUTCOMES)('保存 %s の完了の後に開くと GET は 1 回で、何度開き直しても 1 回ずつ', async (outcome) => {
    const release = await saveAndLeave()
    arrange(outcome)
    await release()
    const before = server.gets.groups
    const w = await mountMember(42, [], 77)
    expect(server.gets.groups - before).toBe(1)
    for (let i = 0; i < 3; i++) expect(await openCounted(w)).toBe(1)
  })

  it('完了の前に開くと、完了を待って GET は 1 回で、開き直しても 1 回ずつ', async () => {
    const release = await saveAndLeave()
    const before = server.gets.groups
    const w = await mountMember(42, [], 77)
    await release()
    expect(server.gets.groups - before).toBe(1)
    expect(w.text()).toContain('改名後')
    for (let i = 0; i < 3; i++) expect(await openCounted(w)).toBe(1)
  })

  /** 割当の一覧 GET の応答待ちの間に始まった保存が、応答の後に完了する。 */
  async function completeAfterListStarted(failRefetch: boolean) {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const page = await mountPage(AdminPermissionGroupsPage)
    await page.find('[data-testid="permission-group-edit-3"]').trigger('click')
    await settle()
    let releaseList!: () => void
    server.holdGroups = new Promise<void>((resolve) => { releaseList = resolve })
    const w = await mountMember(42, [])
    await page.find('[data-testid="admin-pg-name"]').setValue('改名後')
    const release = holdNextWrite()
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    releaseList()
    await settle()
    const before = server.gets.groups
    server.failGroups = failRefetch
    await release()
    return { w, gets: server.gets.groups - before }
  }

  it('取得を始めた後に完了した保存は、割当の一覧と管理画面の一覧を 1 回ずつ取り直す', async () => {
    const { w, gets } = await completeAfterListStarted(false)
    expect(gets).toBe(2)
    expect(w.text()).toContain('改名後')
  })

  it('取り直しだけが失敗しても、割当の一覧は消さない', async () => {
    const { w } = await completeAfterListStarted(true)
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-list-stale"]').exists()).toBe(true)
  })
})

describe('更新元の画面がなくなった後、完了前に開いた編集', () => {
  async function reopenWhileSaving() {
    server.view = 'OPEN'
    const source = await mountPage(TeamPermissionGroupsPage)
    await source.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    await source.find('[data-testid="pf-name"]').setValue('改名後')
    const release = holdNextWrite()
    await source.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    source.unmount()
    const page = await mountPage(TeamPermissionGroupsPage)
    await page.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    return { page, release }
  }
  const nameOf = (page: Page) => (page.find('[data-testid="pf-name"]').element as HTMLInputElement).value

  it('取り直した最新の値で初期化される', async () => {
    const { page, release } = await reopenWhileSaving()
    await release()
    expect(nameOf(page)).toBe('改名後')
  })

  it('取り直しに失敗したら初期化せず、読み込み直しを案内する', async () => {
    const { page, release } = await reopenWhileSaving()
    server.failGroups = true
    await release()
    expect(page.find('[data-testid="pf-name"]').exists()).toBe(false)
    expect(page.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
  })

  it('ダイアログの取り直しに失敗したら、開き直しても取り直せるまで初期化しない', async () => {
    server.view = 'OPEN'
    const source = await mountPage(TeamPermissionGroupsPage)
    await source.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    await source.find('[data-testid="pf-name"]').setValue('改名後')
    const release = holdNextWrite()
    await source.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    source.unmount()
    let result: 'failed' | 'applied' = 'failed'
    const reloadSince = vi.fn(async () => result)
    const group = { id: 3, name: '予定', targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES'] }
    const form = await mountSuspended(TeamPermissionGroupFormDialog, {
      props: { visible: true, teamSlug: 'team-1', teamId: 77, group, canGrantAdminOnly: true, reloadSince },
      global: { stubs: primeStubs },
    })
    await settle()
    await release()
    expect(form.find('[data-testid="pf-load-error"]').exists()).toBe(true)
    expect(form.find('[data-testid="pf-name"]').exists()).toBe(false)
    await form.setProps({ visible: false })
    await form.setProps({ visible: true })
    await settle()
    expect(form.find('[data-testid="pf-name"]').exists()).toBe(false)
    result = 'applied'
    await form.setProps({ visible: false, group: { ...group, name: '改名後' } })
    await form.setProps({ visible: true })
    await settle()
    expect((form.find('[data-testid="pf-name"]').element as HTMLInputElement).value).toBe('改名後')
    expect(reloadSince).toHaveBeenCalledTimes(3)
  })
})

describe('表示中の情報を取り直している間は送らない', () => {
  /** 放すまで、すべての一覧 GET の応答を保留する（内容は要求時点）。 */
  const holdList = () => {
    let release!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    boundary.api.mockImplementation(async (url: string, o) => {
      const response = server.api(url, o)
      if ((o?.method ?? 'GET') === 'GET' && /permission-groups(\?[^/]*)?$/.test(url)) await gate
      return response
    })
    return async () => {
      release()
      await settle()
    }
  }
  const holdMemberRead = () => {
    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    return async () => {
      release()
      await settle()
    }
  }
  /** 別の画面（管理画面）の作成が完了し、割当ダイアログが一覧を取り直す。 */
  async function createElsewhere(admin: Page) {
    await admin.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await admin.find('[data-testid="admin-pg-name"]').setValue('別の画面の作成')
    await admin.find('[data-testid="pf-perm-2"]').setValue(true)
    await admin.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
  }
  async function openBoth() {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const admin = await mountPage(AdminPermissionGroupsPage)
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    return { admin, w }
  }
  const submitOf = (w: Awaited<ReturnType<typeof mountMember>>) => w.find('[data-testid="pg-assign-submit"]')
  const assignSent = () => sent().filter(line => /members|assign/.test(line))

  it('割当: 表示中の一覧を取り直している間は保存できない', async () => {
    const { admin, w } = await openBoth()
    const release = holdList()
    await createElsewhere(admin)
    expect((submitOf(w).element as HTMLButtonElement).disabled).toBe(true)
    await submitOf(w).trigger('click')
    await settle()
    expect(assignSent()).toEqual([])
    await release()
    expect((submitOf(w).element as HTMLButtonElement).disabled).toBe(false)
  })

  it('割当: 照合の途中で取り直しが始まったら送らない', async () => {
    const { admin, w } = await openBoth()
    const releaseVerify = holdMemberRead()
    await submitOf(w).trigger('click')
    const releaseList = holdList()
    await createElsewhere(admin)
    await releaseVerify()
    await releaseList()
    expect(assignSent()).toEqual([])
    // 前提が崩れた操作は今の操作ではないので、失敗は通知で知らせる（`run` の既存の扱い）。
    expect(boundary.error).toHaveBeenCalledTimes(1)
  })

  it('作成編集: 照合の途中で取り直しが始まったら送らない', async () => {
    const page = await mountPage(AdminPermissionGroupsPage)
    await page.find('[data-testid="permission-group-edit-3"]').trigger('click')
    await settle()
    const release = holdList()
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    server.view = 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    await release()
    expect(sent()).toEqual([])
  })

  it('作成編集: 親が一覧を取り直している間は保存できない', async () => {
    const group = { id: 3, name: '予定', targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES'] }
    const form = await mountSuspended(TeamPermissionGroupFormDialog, {
      props: { visible: true, teamSlug: 'team-1', teamId: 7, group, canGrantAdminOnly: true },
      global: { stubs: primeStubs },
    })
    await settle()
    await form.setProps({ groupsReloading: true })
    const submit = form.find('[data-testid="pf-submit"]')
    expect((submit.element as HTMLButtonElement).disabled).toBe(true)
    await form.find('form').trigger('submit')
    await settle()
    expect(sent()).toEqual([])
  })
})

describe('失効した取り直し', () => {
  it('待つ間に閉じたダイアログは、解除されたロックを作り直さない', async () => {
    server.view = 'OPEN'
    const source = await mountPage(TeamPermissionGroupsPage)
    await source.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    const release = holdNextWrite()
    await source.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    source.unmount()
    const form = await mountSuspended(TeamPermissionGroupFormDialog, {
      props: {
        visible: true, teamSlug: 'team-1', teamId: 77, canGrantAdminOnly: true, reloadSince: async () => 'applied' as const,
        group: { id: 3, name: '予定', targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES'] },
      },
      global: { stubs: primeStubs },
    })
    await settle()
    await form.setProps({ visible: false })
    await release()
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0 })
  })
})

describe('管理の画面: 画面で見た内容が変わっていたら送らない', () => {
  async function open() {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    return { w, vm: w.vm as unknown as AdminVm }
  }
  const addPermission = () => {
    server.stored[2]!.permissions = [...server.stored[2]!.permissions, 'MANAGE_ORG_AFFILIATION']
  }

  it('割当追加', async () => {
    const { w, vm } = await open()
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    await settle()
    addPermission()
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(sent()).toEqual([])
    expect(boundary.error).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['複製', 'permission-group-duplicate-3'],
    ['削除', 'permission-group-delete-3'],
  ])('%s', async (_, testid) => {
    const { w } = await open()
    addPermission()
    await w.find(`[data-testid="${testid}"]`).trigger('click')
    await settle()
    expect(sent()).toEqual([])
    expect(boundary.error).toHaveBeenCalledTimes(1)
  })
})

describe('送信を始める前の中止は、ロックを残さない', () => {
  async function startAdd(before: () => void) {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    await settle()
    before()
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    return w
  }

  it('割当追加の照合の取得に失敗した', async () => {
    await startAdd(() => { server.failGroups = true })
    expect(sent()).toEqual([])
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0, writing: 0 })
  })

  it('割当追加の照合中に画面を離れた', async () => {
    let release!: () => void
    const w = await startAdd(() => { server.holdGroups = new Promise<void>((resolve) => { release = resolve }) })
    w.unmount()
    release()
    await settle()
    expect(sent()).toEqual([])
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0, writing: 0 })
  })

  it('開いているメンバー割当は、中止された追加の後も入力を保って保存できる', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const member = await mountMember(42, [])
    await member.find('[data-testid="pg-check-1"]').setValue(true)
    await startAdd(() => { server.failGroups = true })
    server.failGroups = false
    await member.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(sent()).toEqual(['PUT /api/v1/teams/team-1/members/42/permission-groups'])
  })

  it('送った後の失敗は、値を持つ画面が取り直すまでロックを残す', async () => {
    await startAdd(() => { server.rejectOnce = [500, 'COMMON_999'] })
    expect(sent()).toHaveLength(1)
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 1, writing: 0 })
  })
})

describe('割当ダイアログの読み込み: 取り終えた全体を確かめてから反映する', () => {
  /** ロールの不一致で選べないグループがあり、対象の行を追加で取る。 */
  const needsRow = () => {
    server.stored[2]!.targetRole = 'DEPUTY_ADMIN'
  }

  it('追加で取った行が無ければ、古い親の割当を使わず、読み込み直しを出す', async () => {
    needsRow()
    server.assignments = {}
    const w = await mountMember(42, [1])
    expect(w.find('[data-testid="pg-current-unknown"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-unknown-reload"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-check-1"]').exists()).toBe(false)
    expect(w.find('[data-testid="pg-assign-submit"]').exists()).toBe(false)
  })

  it('追加の取得の間に閉鎖へ変わったら、一覧を取り直して制限する', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    needsRow()
    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    const w = await mountMember(42, [])
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    const before = server.gets.groups
    release()
    await settle()
    expect(server.gets.groups - before).toBe(1)
    expect(w.find('[data-testid="pg-restricted-1"]').exists()).toBe(true)
    expect((w.find('[data-testid="pg-check-1"]').element as HTMLInputElement).disabled).toBe(true)
  })
})

describe('割当ダイアログの読み込み: 取り直した行は、その取得の元になった親の行にだけ使う', () => {
  /** 追加で取った行は割当あり、親の行は割当なし。 */
  async function openWithExtraRead() {
    server.stored[2]!.targetRole = 'DEPUTY_ADMIN'
    server.assignments = { 42: [1] }
    const w = await mountMember(42, [])
    expect((w.find('[data-testid="pg-check-1"]').element as HTMLInputElement).checked).toBe(true)
    // その後で割当は空に戻り、追加の取得も要らなくなる。
    server.assignments = { 42: [] }
    server.stored[2]!.targetRole = 'MEMBER'
    return w
  }
  const checkedOne = (w: Awaited<ReturnType<typeof mountMember>>) =>
    (w.find('[data-testid="pg-check-1"]').element as HTMLInputElement).checked

  it('親の行が消えてから取り直されたら、前の取得結果を戻さない', async () => {
    const w = await openWithExtraRead()
    await w.setProps({ member: null, targetMissing: true })
    await settle()
    await w.setProps({ member: memberOf(42, []), targetMissing: false })
    await settle()
    expect(checkedOne(w)).toBe(false)
  })

  it('スコープが変わったら、前の取得結果を使わない', async () => {
    const w = await openWithExtraRead()
    await w.setProps({ scopeId: 8, member: memberOf(42, []) })
    await settle()
    expect(checkedOne(w)).toBe(false)
  })

  it('開いたまま親が取り直した行を渡したら、前の取得結果より親を使う', async () => {
    const w = await openWithExtraRead()
    await w.setProps({ member: memberOf(42, []) })
    await settle()
    expect(checkedOne(w)).toBe(false)
  })

  it('ロックを解く取得が親と違っても、親へ知らせるのは 1 回', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const first = await mountMember(42, [])
    await first.find('[data-testid="pg-check-3"]').setValue(true)
    await first.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    first.unmount()
    const w = await mountMember(42, [])
    expect((w.find('[data-testid="pg-check-3"]').element as HTMLInputElement).checked).toBe(true)
    expect(w.emitted('reloadTarget')).toHaveLength(1)
  })

  it('ロックを解く取得の後で一覧に失敗したら、ロックを残して再試行で行を取り直す', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const first = await mountMember(42, [])
    await first.find('[data-testid="pg-check-3"]').setValue(true)
    await first.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    first.unmount()
    server.failGroups = true
    const w = await mountMember(42, [])
    expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 1 })
    server.failGroups = false
    await w.find('[data-testid="pg-retry"]').trigger('click')
    await settle()
    expect((w.find('[data-testid="pg-check-3"]').element as HTMLInputElement).checked).toBe(true)
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0 })
  })
})

describe('送信前の照合で開閉の違いが分かった場合の取り直し', () => {
  it('公開フラグの取り直しで始まった一覧の取り直しを共有し、重ねて GET しない', async () => {
    const page = await mountPage(TeamPermissionGroupsPage)
    await page.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    server.view = 'OPEN'
    const before = server.gets.groups
    await page.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(sent()).toEqual([])
    // 照合 1 回と、一覧の取り直し 1 回。
    expect(server.gets.groups - before).toBe(2)
  })
})

describe('同意の基準は利用者が選んだ時点の内容(取り直しで上書きしない)', () => {
  const reconfirm = '[data-testid="pg-reconfirm"]'
  const assignSent = () => sent().filter(line => /members|assign/.test(line))
  async function open(assigned: number[] = []) {
    server.view = 'OPEN'
    server.assignments = { 42: assigned }
    const admin = await mountPage(AdminPermissionGroupsPage)
    const w = await mountMember(42, assigned)
    return { admin, w }
  }
  type Member = Awaited<ReturnType<typeof mountMember>>
  const box = (w: Member, id: number) => w.find(`[data-testid="pg-check-${id}"]`)
  const isChecked = (w: Member, id: number) => (box(w, id).element as HTMLInputElement).checked
  const submit = async (w: Member) => {
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
  }
  /** 別の画面でグループの権限が足され、割当ダイアログが一覧を取り直す。 */
  async function changeElsewhere(admin: Page) {
    server.stored[2]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_POSTS']
    await admin.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await admin.find('[data-testid="admin-pg-name"]').setValue('別の画面の作成')
    await admin.find('[data-testid="pf-perm-2"]').setValue(true)
    await admin.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
  }

  it('付けようと選んだグループが変わったら、選択を外して知らせ、選び直すまで送らない', async () => {
    const { admin, w } = await open()
    await box(w, 3).setValue(true)
    await box(w, 1).setValue(true)
    await changeElsewhere(admin)
    expect(isChecked(w, 3)).toBe(false)
    expect(isChecked(w, 1)).toBe(true)
    expect(w.find(reconfirm).text()).toContain('予定')
    await submit(w)
    expect(assignSent()).toEqual([])
    await box(w, 3).setValue(true)
    expect(w.find(reconfirm).exists()).toBe(false)
    await submit(w)
    expect(assignSent()).toHaveLength(1)
  })

  it('外そうと選んだグループが変わったら、割当を残す側に戻して知らせる', async () => {
    const { admin, w } = await open([3])
    await box(w, 3).setValue(false)
    await box(w, 1).setValue(true)
    await changeElsewhere(admin)
    expect(isChecked(w, 3)).toBe(true)
    expect(w.find(reconfirm).exists()).toBe(true)
    await submit(w)
    expect(assignSent()).toEqual([])
  })

  it('付いたままのグループが変わったら、外さずに知らせ、確かめ直すまで送らない', async () => {
    const { admin, w } = await open([3])
    await box(w, 1).setValue(true)
    await changeElsewhere(admin)
    expect(isChecked(w, 3)).toBe(true)
    expect(w.find(reconfirm).exists()).toBe(true)
    await submit(w)
    expect(assignSent()).toEqual([])
    await box(w, 3).setValue(false)
    await box(w, 3).setValue(true)
    await submit(w)
    expect(assignSent()).toHaveLength(1)
  })

  it.each([
    ['対象ロール不一致', 'OPEN', () => { server.stored[2]!.targetRole = 'DEPUTY_ADMIN' }],
    ['範囲外の割当禁止', 'CLOSED', () => { server.stored[2]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_FILES'] }],
  ] as const)('選んだグループが%sになったら、選択を取り消して知らせ、ほかの変更は保存できる', async (_name, view, change) => {
    server.view = view
    server.assignments = { 42: [] }
    const admin = await mountPage(AdminPermissionGroupsPage)
    const w = await mountMember(42, [])
    await box(w, 3).setValue(true)
    const other = view === 'OPEN' ? 1 : undefined
    if (other) await box(w, other).setValue(true)
    change()
    await admin.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await admin.find('[data-testid="admin-pg-name"]').setValue('別の画面の作成')
    await admin.find('[data-testid="pf-perm-2"]').setValue(true)
    await admin.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(isChecked(w, 3)).toBe(false)
    expect((box(w, 3).element as HTMLInputElement).disabled).toBe(true)
    expect(w.find('[data-testid="pg-unassignable"]').text()).toContain('予定')
    expect(w.find(reconfirm).exists()).toBe(false)
    // 閉鎖中は「混在」も付けられないので、作成されたグループ(4)を選ぶ。
    if (!other) await box(w, 4).setValue(true)
    await submit(w)
    expect(assignSent()).toHaveLength(1)
    expect((server.writes.at(-1)!.body as { groupIds: number[] }).groupIds).toEqual([other ?? 4])
  })

  it('管理の割当ダイアログ: 開いた後の確認で内容が変わっていたら、閉じて知らせる', async () => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    // 編集の保存が閉じた後に失敗し、ロックが残る。
    vm.openEdit({ id: 3 })
    await settle()
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    server.rejectOnce = [400, 'COMMON_001']
    await release()
    server.stored[2]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_POSTS']
    boundary.error.mockReset()
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    await settle()
    expect(vm.showAssignDialog).toBe(false)
    expect(boundary.error).toHaveBeenCalledWith(useNuxtApp().$i18n.t('teamAffiliations.group_form.changed_elsewhere'))
    await vm.assignToUser()
    expect(sent()).toHaveLength(1)
  })
})

describe.each([
  ['チーム', TeamPermissionGroupsPage],
  ['組織', OrgPermissionGroupsPage],
] as const)('%sの権限グループ画面: 一覧の 403/404 は「見つかりません」に寄せる', (_, page) => {
  const failWith = (status: number, pattern: RegExp) => {
    boundary.api.mockImplementation(async (url: string, o) => {
      if (pattern.test(url)) throw Object.assign(new Error(String(status)), { statusCode: status, status })
      return server.api(url, o)
    })
  }
  const list = /\/permission-groups(\?[^/]*)?$/
  beforeEach(() => useScopeNotFound().reset())

  it.each([403, 404])('%i は notFound を立てる', async (status) => {
    failWith(status, list)
    await mountPage(page)
    expect(useScopeNotFound().notFound.value).toBe(true)
  })

  it.each([
    ['一覧の 500', 500, list],
    ['操作可否の 403', 403, /\/me\/permissions$/],
  ] as const)('%s は立てない', async (_name, status, pattern) => {
    failWith(status, pattern)
    await mountPage(page)
    expect(useScopeNotFound().notFound.value).toBe(false)
  })
})

describe('管理の権限グループ画面の一覧の 403', () => {
  it('「見つかりません」にせず、取得失敗として扱う', async () => {
    useScopeNotFound().reset()
    boundary.api.mockImplementation(async (url: string, o) => {
      if (/\/permission-groups(\?[^/]*)?$/.test(url)) throw Object.assign(new Error('403'), { statusCode: 403, status: 403 })
      return server.api(url, o)
    })
    const w = await mountPage(AdminPermissionGroupsPage)
    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
  })
})

describe('画面を離れる時期にかかわらず、持ち主がいないロックは残らない', () => {
  const operations = {
    更新: async (w: Page) => {
      ;(w.vm as unknown as AdminVm).openEdit({ id: 3 })
      await settle()
      await w.find('[data-testid="pf-submit"]').trigger('click')
    },
    削除: async (w: Page) => { void (w.vm as unknown as AdminVm).deleteGroup({ id: 3, name: '予定' }) },
    複製: async (w: Page) => { void (w.vm as unknown as AdminVm).duplicateGroup({ id: 3 }) },
    割当: async (w: Page) => {
      const vm = w.vm as unknown as AdminVm
      vm.openAssign({ id: 3 })
      vm.assignUserId = 42
      await settle()
      await w.find('#admin-pg-assign-submit').trigger('click')
    },
  }
  const gate = () => {
    let release!: () => void
    const promise = new Promise<void>((resolve) => { release = resolve })
    return { promise, release }
  }
  /** 各段階で画面を離れる。 */
  const stages = {
    送信前: async (w: Page, start: () => Promise<void>) => {
      const list = gate()
      server.holdGroups = list.promise
      await start()
      await settle()
      w.unmount()
      list.release()
    },
    '送信前(照合が不一致)': async (w: Page, start: () => Promise<void>) => {
      const list = gate()
      server.stored[2]!.name = '別の場所で改名'
      server.holdGroups = list.promise
      await start()
      await settle()
      w.unmount()
      list.release()
    },
    送信中: async (w: Page, start: () => Promise<void>) => {
      const release = holdNextWrite()
      await start()
      await settle()
      w.unmount()
      await release()
    },
    応答後の再取得中: async (w: Page, start: () => Promise<void>) => {
      const release = holdNextWrite()
      await start()
      await settle()
      const list = gate()
      server.holdGroups = list.promise
      await release()
      w.unmount()
      list.release()
    },
    再取得の失敗後: async (w: Page, start: () => Promise<void>) => {
      const release = holdNextWrite()
      await start()
      await settle()
      server.failGroups = true
      await release()
      w.unmount()
    },
    '送信の失敗後(閉じた後)': async (w: Page, start: () => Promise<void>) => {
      const release = holdNextWrite()
      await start()
      await settle()
      await closeForm(w)
      arrange('failure')
      await release()
      w.unmount()
    },
  }
  const cases = Object.keys(stages).flatMap(stage => Object.keys(operations).map(op => [stage, op] as const))

  it.each(cases)('%s × %s', async (stage, op) => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountPage(AdminPermissionGroupsPage)
    await stages[stage as keyof typeof stages](w, () => operations[op as keyof typeof operations](w))
    await settle()
    // 割当を送った後の印は、値を持つ側(メンバーの割当を開く画面)への引き継ぎなので残し、開いた時点で解ける。
    // 確定した拒否は何も変えていないので、引き継がない。
    const handedOver = op === '割当' && !stage.startsWith('送信前') && stage !== '送信の失敗後(閉じた後)'
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: handedOver ? 1 : 0, writing: 0, unsettled: 0 })
    if (!handedOver) return
    server.failGroups = false
    await mountMember(42, [])
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0 })
  })
})

describe('非同期の結果は、開始時の親の行と操作が今も有効なときだけ反映する', () => {
  const holdMemberRead = () => {
    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    return async () => {
      release()
      await settle()
    }
  }

  it.each([
    ['親が取り直して操作が失効した', true],
    ['操作は有効なまま親が行を渡し直した', false],
  ] as const)('保存前の照合の途中で%s: 古い照合の行を反映しない', async (_name, reloading) => {
    const w = await mountMember(42, [])
    server.assignments = { 42: [] }
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    server.roles = { 42: 'DEPUTY_ADMIN' }
    const release = holdMemberRead()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    if (reloading) await w.setProps({ sourceReloading: true })
    await w.setProps({ member: memberOf(42, []) })
    if (reloading) await w.setProps({ sourceReloading: false })
    await release()
    expect(sent()).toEqual([])
    expect(w.find('[data-testid="pg-role-mismatch-3"]').exists()).toBe(false)
    expect(w.emitted('reloadTarget')).toBeUndefined()
  })

  it('読み込みの途中で親が行を渡し直したら、先に始めた行の取得を使わない', async () => {
    server.stored[2]!.targetRole = 'DEPUTY_ADMIN'
    server.assignments = { 42: [1] }
    const release = holdMemberRead()
    const w = await mountMember(42, [])
    server.assignments = { 42: [] }
    await w.setProps({ member: memberOf(42, []) })
    await release()
    expect((w.find('[data-testid="pg-check-1"]').element as HTMLInputElement).checked).toBe(false)
  })
})

describe('復旧の導線がある状態は、ほかの表示に隠されない', () => {
  const expectUnknown = (w: Awaited<ReturnType<typeof mountMember>>) => {
    expect(w.find('[data-testid="pg-current-unknown"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-unknown-reload"]').exists()).toBe(true)
  }

  it('未解消の割当ロックがあり、対象の行が無く、グループが空でも、読み込み直しを出す', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const first = await mountMember(42, [])
    await first.find('[data-testid="pg-check-3"]').setValue(true)
    await first.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    first.unmount()
    server.stored = []
    server.assignments = {}
    expectUnknown(await mountMember(42, []))
  })

  it('親の割当が分からず、グループが空でも、読み込み直しを出す', async () => {
    server.stored = []
    const w = await mountMember(42, [])
    await w.setProps({ member: { userId: 42, displayName: '利用者42', roleName: 'MEMBER' } })
    await settle()
    expectUnknown(w)
  })
})

describe('開いているダイアログの対象が取り直しで消えた・変わったら、黙って閉じずに理由を知らせる', () => {
  const message = (key: string) => useNuxtApp().$i18n.t(`teamAffiliations.group_form.${key}`)
  /** 公開フラグの変更で一覧を取り直す。 */
  async function relist() {
    server.view = server.view === 'OPEN' ? 'CLOSED' : 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
  }
  async function openEdit3(page: typeof TeamPermissionGroupsPage) {
    server.view = 'OPEN'
    const w = await mountPage(page)
    if (page === AdminPermissionGroupsPage) (w.vm as unknown as AdminVm).openEdit({ id: 3 })
    else await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    boundary.error.mockReset()
    boundary.warn.mockReset()
    return w
  }
  const formOpen = (w: Page) => w.find('[data-testid="pf-submit"]').exists()

  describe.each([
    ['チーム', TeamPermissionGroupsPage],
    ['組織', OrgPermissionGroupsPage],
    ['管理', AdminPermissionGroupsPage],
  ] as const)('%sの編集ダイアログ', (_, page) => {
    it('対象が削除されたら、削除を知らせて閉じる', async () => {
      const w = await openEdit3(page)
      server.stored = server.stored.filter(g => g.id !== 3)
      await relist()
      expect(formOpen(w)).toBe(false)
      expect(boundary.error.mock.calls).toEqual([[message('closed_deleted')]])
    })

    it('対象が変わったら、入力を破棄した理由を知らせて最新の内容を出す', async () => {
      const w = await openEdit3(page)
      server.stored[2]!.name = '別の場所で改名'
      await relist()
      expect(formOpen(w)).toBe(true)
      expect(boundary.warn).toHaveBeenCalledWith(message('refreshed_changed'))
    })

    it('操作できなくなったら、理由を知らせて閉じる', async () => {
      const w = await openEdit3(page)
      server.canGrant = false
      await relist()
      expect(formOpen(w)).toBe(false)
      expect(boundary.warn.mock.calls).toEqual([[message('closed_not_editable')]])
    })

    it('一覧の取得失敗は、削除や権限の通知にしない', async () => {
      const w = await openEdit3(page)
      server.failGroups = true
      await relist()
      expect(formOpen(w)).toBe(false)
      expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
      expect(boundary.error).not.toHaveBeenCalled()
      expect(boundary.warn).not.toHaveBeenCalled()
    })
  })

  async function openAssign3() {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    await settle()
    boundary.error.mockReset()
    boundary.warn.mockReset()
    return { w, vm }
  }

  it('管理の割当ダイアログ: 対象が変わっていなければ、取り直しても開いたまま入力を残す', async () => {
    const { w, vm } = await openAssign3()
    await relist()
    expect(vm.showAssignDialog).toBe(true)
    expect(vm.assignUserId).toBe(42)
    expect(boundary.warn).not.toHaveBeenCalled()
    expect(boundary.error).not.toHaveBeenCalled()
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(sent()).toHaveLength(1)
  })

  it('管理の割当ダイアログ: 取り直しで対象が削除されていたら、削除を知らせて閉じる', async () => {
    const { vm } = await openAssign3()
    server.stored = server.stored.filter(g => g.id !== 3)
    await relist()
    expect(vm.showAssignDialog).toBe(false)
    expect(boundary.error.mock.calls).toEqual([[message('closed_deleted')]])
  })

  it('管理の割当ダイアログ: 未入力のまま取り直しで閉じるときは理由を知らせる', async () => {
    const { vm } = await openAssign3()
    vm.assignUserId = null
    await relist()
    expect(vm.showAssignDialog).toBe(false)
    expect(boundary.warn.mock.calls).toEqual([[message('closed_reloaded')]])
  })

  it('管理の割当ダイアログ: 照合の不一致では、理由を 1 回だけ知らせる', async () => {
    const { w, vm } = await openAssign3()
    server.stored[2]!.name = '別の場所で改名'
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(vm.showAssignDialog).toBe(false)
    expect(boundary.error.mock.calls).toEqual([[message('changed_elsewhere')]])
    expect(boundary.warn).not.toHaveBeenCalled()
  })

  it('管理の割当ダイアログ: 開いた後の確認で対象が消えていたら、削除を知らせて閉じる', async () => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openEdit({ id: 3 })
    await settle()
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await closeForm(w)
    server.rejectOnce = [400, 'COMMON_001']
    await release()
    server.stored = server.stored.filter(g => g.id !== 3)
    boundary.error.mockReset()
    vm.openAssign({ id: 3 })
    await settle()
    expect(vm.showAssignDialog).toBe(false)
    expect(boundary.error.mock.calls).toEqual([[message('closed_deleted')]])
  })
})

describe('未保存の入力・選択は、利用者の操作以外で黙って捨てない', () => {
  const message = (key: string) => useNuxtApp().$i18n.t(`teamAffiliations.group_form.${key}`)
  async function relist() {
    server.view = server.view === 'OPEN' ? 'CLOSED' : 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
  }
  const box = (w: { find: Page['find'] }, testid: string) => w.find(`[data-testid="${testid}"]`).element as HTMLInputElement
  const noNotice = () => {
    expect(boundary.warn).not.toHaveBeenCalled()
    expect(boundary.error).not.toHaveBeenCalled()
  }

  describe.each([
    ['チーム', TeamPermissionGroupsPage],
    ['組織', OrgPermissionGroupsPage],
    ['管理', AdminPermissionGroupsPage],
  ] as const)('%sの作成・編集ダイアログ', (_, page) => {
    async function open(id: number | null) {
      server.view = 'OPEN'
      const w = await mountPage(page)
      if (id === null) await w.find('[data-testid="permission-group-create"]').trigger('click')
      else if (page === AdminPermissionGroupsPage) (w.vm as unknown as AdminVm).openEdit({ id })
      else await w.find(`[data-testid="group-edit-${id}"]`).trigger('click')
      await settle()
      boundary.warn.mockReset()
      boundary.error.mockReset()
      return w
    }
    const nameInput = '[data-testid="pf-name"], [data-testid="admin-pg-name"]'
    const nameOf = (w: Page) => (w.find(nameInput).element as HTMLInputElement).value

    it('作成中に開閉が変わっても、入力と選択を残す', async () => {
      const w = await open(null)
      await w.find(nameInput).setValue('入力中')
      await w.find('[data-testid="pf-perm-2"]').setValue(true)
      await relist()
      expect(nameOf(w)).toBe('入力中')
      expect(box(w, 'pf-perm-2').checked).toBe(true)
      noNotice()
    })

    it('内容が変わらないグループの編集中に開閉が変わっても、入力と選択を残す', async () => {
      const w = await open(3)
      await w.find(nameInput).setValue('改名中')
      await w.find('[data-testid="pf-perm-4"]').setValue(true)
      await relist()
      expect(nameOf(w)).toBe('改名中')
      expect(box(w, 'pf-perm-4').checked).toBe(true)
      noNotice()
    })

    it('選べなくなった権限だけを外し、1 回だけ知らせる', async () => {
      const w = await open(null)
      await w.find(nameInput).setValue('入力中')
      await w.find('[data-testid="pf-perm-2"]').setValue(true)
      await w.find('[data-testid="pf-perm-5"]').setValue(true)
      await relist()
      expect(nameOf(w)).toBe('入力中')
      expect(box(w, 'pf-perm-2').checked).toBe(true)
      expect(w.find('[data-testid="pf-perm-5"]').exists()).toBe(false)
      expect(boundary.warn.mock.calls).toEqual([[message('pruned_selection')]])
      await w.find('[data-testid="pf-submit"]').trigger('click')
      await settle()
      expect((server.writes.at(-1)!.body as { permissionIds: number[] }).permissionIds).toEqual([2])
    })

    it('保存に失敗した後に入れ直した内容も、開閉の変化で残す', async () => {
      const w = await open(null)
      await w.find(nameInput).setValue('入力中')
      await w.find('[data-testid="pf-perm-2"]').setValue(true)
      server.rejectOnce = [500, 'COMMON_999']
      await w.find('[data-testid="pf-submit"]').trigger('click')
      await settle()
      await w.find(nameInput).setValue('入れ直し')
      await w.find('[data-testid="pf-perm-4"]').setValue(true)
      boundary.warn.mockReset()
      boundary.error.mockReset()
      await relist()
      expect(nameOf(w)).toBe('入れ直し')
      expect(box(w, 'pf-perm-4').checked).toBe(true)
      noNotice()
    })

    it('未入力なら、取り直しても知らせない', async () => {
      await open(null)
      await relist()
      noNotice()
    })
  })

  async function openMember() {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    boundary.warn.mockReset()
    boundary.error.mockReset()
    return w
  }

  it('割当の選択中に開閉が変わっても、選べるままの選択は残す', async () => {
    const w = await openMember()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    await relist()
    expect(box(w, 'pg-check-3').checked).toBe(true)
    noNotice()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect((server.writes.at(-1)!.body as { groupIds: number[] }).groupIds).toEqual([3])
  })

  it('割当の選択中に選べなくなったグループだけを外し、1 回だけ知らせる', async () => {
    const w = await openMember()
    await w.find('[data-testid="pg-check-2"]').setValue(true)
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    await relist()
    expect(box(w, 'pg-check-2').checked).toBe(false)
    expect(box(w, 'pg-check-3').checked).toBe(true)
    expect(boundary.warn.mock.calls).toEqual([[message('pruned_selection')]])
    expect(w.find('[data-testid="pg-unassignable"]').exists()).toBe(true)
  })

  it('取り直しが続けて 2 回起きても、割当の選択は残る', async () => {
    const w = await openMember()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    let release!: () => void
    server.holdGroups = new Promise<void>(resolve => { release = resolve })
    await relist()
    await relist()
    release()
    await settle()
    expect(box(w, 'pg-check-3').checked).toBe(true)
    noNotice()
  })

  it.each(['開閉の変化', '読み込み直しの失敗と再試行'])('%sの後も、割当済みグループの変更は再確認するまで保存させない', async (path) => {
    server.view = 'OPEN'
    server.assignments = { 42: [1] }
    const w = await mountMember(42, [1])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    // 別の管理者が、割当済みのグループの権限を変えた。
    server.stored = server.stored.map(g => g.id === 1 ? { ...g, permissions: ['MANAGE_POSTS'] } : g)
    if (path === '開閉の変化') {
      await relist()
    }
    else {
      server.failGroups = true
      await relist()
      server.failGroups = false
      await w.find('[data-testid="pg-retry"]').trigger('click')
      await settle()
    }
    const submit = () => w.find('[data-testid="pg-assign-submit"]')
    expect(box(w, 'pg-check-3').checked).toBe(true)
    expect(w.find('[data-testid="pg-reconfirm"]').exists()).toBe(true)
    expect((submit().element as HTMLButtonElement).disabled).toBe(true)
    await submit().trigger('click')
    await settle()
    expect(sent()).toHaveLength(0)
    // 続けて取り直しても、基準は最新の内容に置き換わらない。
    await relist()
    expect((submit().element as HTMLButtonElement).disabled).toBe(true)
  })

  it.each([1, 2])('取り直しが %i 回失敗しても、再試行で割当の選択が残る', async (times) => {
    const w = await openMember()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    server.failGroups = true
    await relist()
    for (let i = 1; i < times; i++) {
      await w.find('[data-testid="pg-retry"]').trigger('click')
      await settle()
    }
    server.failGroups = false
    await w.find('[data-testid="pg-retry"]').trigger('click')
    await settle()
    expect(box(w, 'pg-check-3').checked).toBe(true)
    noNotice()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect((server.writes.at(-1)!.body as { groupIds: number[] }).groupIds).toEqual([3])
  })

  it('対象の行がいったん消えて戻っても、割当の選択は残る', async () => {
    const w = await openMember()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const member = w.props('member')
    await w.setProps({ member: null, targetMissing: true })
    await settle()
    await w.setProps({ member, targetMissing: false })
    await settle()
    expect(box(w, 'pg-check-3').checked).toBe(true)
  })

  it('閉じて開き直したら、選択は引き継がない', async () => {
    const w = await openMember()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    await w.setProps({ visible: false })
    await settle()
    await w.setProps({ visible: true })
    await settle()
    expect(box(w, 'pg-check-3').checked).toBe(false)
  })

  it('編集ダイアログの取り直しが失敗しても、次の取り直しで入力が残る', async () => {
    server.view = 'OPEN'
    const w = await mountPage(TeamPermissionGroupsPage)
    await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-name"]').setValue('改名中')
    await w.find('[data-testid="pf-perm-4"]').setValue(true)
    server.failCatalog = true
    await relist()
    server.failCatalog = false
    await retry(w)
    expect((w.find('[data-testid="pf-name"]').element as HTMLInputElement).value).toBe('改名中')
    expect(box(w, 'pf-perm-4').checked).toBe(true)
  })

  it.each([1, 2])('作成ダイアログの取り直しが %i 回失敗しても、次の取り直しで入力が残る', async (times) => {
    server.view = 'OPEN'
    const w = await mountPage(TeamPermissionGroupsPage)
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-name"]').setValue('入力中')
    await w.find('[data-testid="pf-perm-2"]').setValue(true)
    server.failCatalog = true
    await relist()
    for (let i = 1; i < times; i++) await retry(w)
    expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(true)
    server.failCatalog = false
    await retry(w)
    expect((w.find('[data-testid="pf-name"]').element as HTMLInputElement).value).toBe('入力中')
    expect(box(w, 'pf-perm-2').checked).toBe(true)
  })

  async function retry(w: { find: Page['find'] }) {
    await w.find('[data-testid="pf-retry"]').trigger('click')
    await settle()
  }
  /** 保存を押し、送る直前の照合（一覧の取得）を保留させる。 */
  async function pressWithHeldVerify(w: Page | Awaited<ReturnType<typeof mountMember>>, submit: string) {
    let release!: () => void
    server.holdGroups = new Promise<void>(resolve => { release = resolve })
    await w.find(submit).trigger('click')
    await settle()
    return async () => {
      release()
      await settle()
    }
  }

  async function typedForm(id: number | null) {
    server.view = 'OPEN'
    const w = await mountPage(TeamPermissionGroupsPage)
    await w.find(id === null ? '[data-testid="permission-group-create"]' : `[data-testid="group-edit-${id}"]`).trigger('click')
    await settle()
    await w.find('[data-testid="pf-name"]').setValue('入力中')
    await w.find('[data-testid="pf-perm-4"]').setValue(true)
    boundary.warn.mockReset()
    boundary.error.mockReset()
    return w
  }
  const formName = (w: Page) => (w.find('[data-testid="pf-name"]').element as HTMLInputElement).value

  it('編集の照合中に開閉が変わり一覧の応答が先に届いても、入力は残り、再照合して保存できる', async () => {
    const w = await typedForm(3)
    const release = await pressWithHeldVerify(w, '[data-testid="pf-submit"]')
    await relist()
    await release()
    expect(sent()).toHaveLength(0)
    expect(formName(w)).toBe('入力中')
    expect(box(w, 'pf-perm-4').checked).toBe(true)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect((server.writes.at(-1)!.body as { name: string }).name).toBe('入力中')
  })

  it('編集の照合中の取り直しで内容が変わっていたら、理由を知らせて最新を出す', async () => {
    const w = await typedForm(3)
    const release = await pressWithHeldVerify(w, '[data-testid="pf-submit"]')
    server.stored = server.stored.map(g => g.id === 3 ? { ...g, name: '別の名前' } : g)
    await relist()
    await release()
    expect(sent()).toHaveLength(0)
    expect(formName(w)).toBe('別の名前')
    expect(boundary.warn.mock.calls.filter(c => c[0] === message('refreshed_changed'))).toHaveLength(1)
  })

  it('割当の照合中に開閉が変わり一覧の応答が先に届いても、選択は残る', async () => {
    const w = await openMember()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    const release = await pressWithHeldVerify(w, '[data-testid="pg-assign-submit"]')
    await relist()
    await release()
    expect(sent()).toHaveLength(0)
    expect(box(w, 'pg-check-3').checked).toBe(true)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect((server.writes.at(-1)!.body as { groupIds: number[] }).groupIds).toEqual([3])
  })

  it('管理の割当の照合中に開閉が変わっても、入力は残る', async () => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    await settle()
    const release = await pressWithHeldVerify(w, '#admin-pg-assign-submit')
    await relist()
    await release()
    expect(sent()).toHaveLength(0)
    expect(vm.showAssignDialog).toBe(true)
    expect(vm.assignUserId).toBe(42)
  })

  it('保存の応答待ちの間に開閉が変わり、開閉に由来しない失敗になっても、入力は残る', async () => {
    const w = await typedForm(3)
    const release = holdNextWrite()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await relist()
    server.rejectOnce = [500, 'COMMON_999']
    await release()
    expect(formName(w)).toBe('入力中')
    expect(box(w, 'pf-perm-4').checked).toBe(true)
  })

  it('カタログの取得に失敗したら、画面内の再試行で入力を残したまま復旧する', async () => {
    const w = await typedForm(null)
    server.failCatalog = true
    await relist()
    await retry(w)
    expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(true)
    server.failCatalog = false
    await retry(w)
    expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(false)
    expect(formName(w)).toBe('入力中')
    expect(box(w, 'pf-perm-4').checked).toBe(true)
  })

  it('最初のカタログ取得に失敗しても、画面内の再試行で入力を始められる', async () => {
    server.view = 'OPEN'
    server.failCatalog = true
    const w = await mountPage(TeamPermissionGroupsPage)
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    server.failCatalog = false
    await retry(w)
    expect(w.find('[data-testid="pf-perm-4"]').exists()).toBe(true)
  })

  it('割当の保存が開閉で拒否されたときの取り直しは、通知を 1 回だけにする', async () => {
    const w = await openMember()
    await w.find('[data-testid="pg-check-2"]').setValue(true)
    server.view = 'CLOSED'
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(boundary.warn).toHaveBeenCalledTimes(1)
    expect(box(w, 'pg-check-2').checked).toBe(false)
  })
})

describe('自動で戻した入力は、画面の操作で保存できる状態になる（対象ロールと権限の整合）', () => {
  const message = (key: string) => useNuxtApp().$i18n.t(`teamAffiliations.group_form.${key}`)
  const el = (w: Page, id: string) => w.find(`[data-testid="${id}"]`).element as HTMLInputElement & HTMLSelectElement
  async function flagsUnknown() {
    server.failFlags = true
    await expect(useFeatureFlagStore().refreshClosureState()).rejects.toThrow()
    await settle()
  }
  async function flags(view: 'OPEN' | 'CLOSED') {
    server.failFlags = false
    server.view = view
    await useFeatureFlagStore().refreshClosureState()
    await settle()
  }
  const warned = (key: string) => boundary.warn.mock.calls.filter(c => c[0] === message(key))

  describe.each([
    ['チーム', TeamPermissionGroupsPage],
    ['組織', OrgPermissionGroupsPage],
    ['管理', AdminPermissionGroupsPage],
  ] as const)('%sの編集ダイアログ', (_, page) => {
    /** 課金権限を持つ副管理者向けグループを開放中に開き、対象ロールをメンバーへ変える。 */
    async function openBilling() {
      server.view = 'OPEN'
      server.extraCatalog = [{ id: 8, name: 'MANAGE_TEAM_BILLING', displayName: '課金', scope: 'TEAM', adminOnlyGrantable: false, assignableTargetRoles: ['DEPUTY_ADMIN'] }]
      server.stored = [...server.stored, { id: 9, name: '課金係', targetRole: 'DEPUTY_ADMIN', permissions: ['MANAGE_SCHEDULES', 'MANAGE_TEAM_BILLING'] }]
      const w = await mountPage(page)
      if (page === AdminPermissionGroupsPage) (w.vm as unknown as AdminVm).openEdit({ id: 9 })
      else await w.find('[data-testid="group-edit-9"]').trigger('click')
      await settle()
      await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
      await settle()
      expect(el(w, 'pf-perm-8').checked).toBe(false)
      boundary.warn.mockReset()
      boundary.error.mockReset()
      return w
    }
    function expectSaveable(w: Page) {
      expect(el(w, 'pf-target-role').value).toBe('DEPUTY_ADMIN')
      expect(el(w, 'pf-perm-8').checked).toBe(true)
      expect(w.find('[data-testid="pf-role-conflict"]').exists()).toBe(false)
      expect(el(w, 'pf-submit').disabled).toBe(false)
    }

    it('開閉が分からなくなったら、対象ロールも一緒に戻して知らせる', async () => {
      const w = await openBilling()
      await flagsUnknown()
      expectSaveable(w)
      expect(warned('role_reverted')).toHaveLength(1)
    })

    it('閉鎖へ変わっても、保存できる整合した状態になる', async () => {
      const w = await openBilling()
      await flags('CLOSED')
      expectSaveable(w)
    })

    it('開放を確認できたら、利用者の入力に戻す', async () => {
      const w = await openBilling()
      await flagsUnknown()
      await flags('OPEN')
      expect(el(w, 'pf-target-role').value).toBe('MEMBER')
      expect(el(w, 'pf-perm-8').checked).toBe(false)
      expect(el(w, 'pf-perm-2').checked).toBe(true)
      expect(el(w, 'pf-target-role').disabled).toBe(false)
      expect(warned('input_restored')).toHaveLength(1)
    })

    it('開放を確認できた後は、対象ロールを変えて保存できる', async () => {
      const w = await openBilling()
      await flagsUnknown()
      await flags('OPEN')
      await w.find('[data-testid="pf-target-role"]').setValue('DEPUTY_ADMIN')
      await w.find('[data-testid="pf-perm-4"]').setValue(true)
      await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
      await settle()
      await w.find('[data-testid="pf-submit"]').trigger('click')
      await settle()
      expect(server.writes.at(-1)!.body).toEqual({ name: '課金係', targetRole: 'MEMBER', permissionIds: [2, 4] })
    })
  })
})

describe('送る入力は、画面に表示している選択肢にすべて含まれる', () => {
  const box = (w: { find: Page['find'] }, id: string) => w.find(`[data-testid="${id}"]`).element as HTMLInputElement
  async function relist() {
    server.view = server.view === 'OPEN' ? 'CLOSED' : 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
  }

  describe.each([
    ['チーム', TeamPermissionGroupsPage],
    ['組織', OrgPermissionGroupsPage],
    ['管理', AdminPermissionGroupsPage],
  ] as const)('%sの作成ダイアログ', (_, page) => {
    async function typed() {
      server.view = 'OPEN'
      const w = await mountPage(page)
      await w.find('[data-testid="permission-group-create"]').trigger('click')
      await settle()
      const name = '[data-testid="pf-name"], [data-testid="admin-pg-name"]'
      await w.find(name).setValue('入力中')
      await w.find('[data-testid="pf-perm-2"]').setValue(true)
      return { w, name }
    }

    it('取り直しのカタログが 0 件なら、取得の失敗にして保存させない', async () => {
      const { w } = await typed()
      server.emptyCatalog = true
      await relist()
      expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(true)
      expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
      await w.find('form').trigger('submit')
      await settle()
      expect(sent()).toHaveLength(0)
    })

    it('0 件の後に再試行すると、入力が戻る', async () => {
      const { w, name } = await typed()
      server.emptyCatalog = true
      await relist()
      server.emptyCatalog = false
      await w.find('[data-testid="pf-retry"]').trigger('click')
      await settle()
      expect((w.find(name).element as HTMLInputElement).value).toBe('入力中')
      expect(box(w, 'pf-perm-2').checked).toBe(true)
    })
  })

  it('照合中に選択した権限が表示されなくなったら、送らない', async () => {
    // ページの取り直しを介さず、ダイアログ自身の送信直前の判定を確かめる。
    server.view = 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    const listed = await useTeamMembers().getPermissionGroupsWithView('team-1')
    const group = listed.data.data.find(g => g.id === 3)!
    const w = await mountSuspended(TeamPermissionGroupFormDialog, {
      props: { visible: true, teamSlug: 'team-1', scopeType: 'team', teamId: 7, group, canGrantAdminOnly: true, groupsView: 'OPEN' },
      global: { stubs: primeStubs },
    })
    await settle()
    await w.find('[data-testid="pf-perm-6"]').setValue(true)
    let release!: () => void
    server.holdGroups = new Promise<void>(resolve => { release = resolve })
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    // 開閉の確認に失敗し、範囲外の権限は表示されなくなる。
    server.failFlags = true
    await expect(useFeatureFlagStore().refreshClosureState()).rejects.toThrow()
    release()
    await settle()
    expect(sent()).toHaveLength(0)
    expect(w.find('[data-testid="pf-perm-6"]').exists()).toBe(false)
  })

  it('メンバー割当: 取り直したグループが 0 件なら、選んでいたグループは送らない', async () => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    server.stored = []
    await relist()
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    const submit = w.find('[data-testid="pg-assign-submit"]')
    if (submit.exists()) await submit.trigger('click')
    await settle()
    expect(sent()).toHaveLength(0)
  })

  it('管理の割当: 取り直した一覧が 0 件なら、知らせて閉じる', async () => {
    server.view = 'OPEN'
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    await settle()
    server.stored = []
    await relist()
    expect(vm.showAssignDialog).toBe(false)
    expect(sent()).toHaveLength(0)
  })
})

describe('照合の前提が分からない間は判定せず、未保存の入力を持ち続ける', () => {
  const box = (w: { find: Page['find'] }, id: string) => w.find(`[data-testid="${id}"]`).element as HTMLInputElement
  async function relist() {
    server.view = server.view === 'OPEN' ? 'CLOSED' : 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
  }
  const noNotice = () => {
    expect(boundary.warn).not.toHaveBeenCalled()
    expect(boundary.error).not.toHaveBeenCalled()
  }
  async function selected() {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    // 対象と違うロールのグループがあると、取り直しで対象の行も取り直す。
    server.stored = [...server.stored, { id: 10, name: '副', targetRole: 'DEPUTY_ADMIN', permissions: ['MANAGE_POSTS'] }]
    const w = await mountMember(42, [])
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    boundary.warn.mockReset()
    boundary.error.mockReset()
    return w
  }
  const submitted = () => (server.writes.at(-1)!.body as { groupIds: number[] }).groupIds

  it.each([
    ['対象の行が取得ページにいない', () => { server.assignments = {} }],
    ['対象の行の割当が null', () => { server.unknownAssignments = [42] }],
  ])('%s: 保存させず、再試行で割当を取れたら選択が戻る', async (_, lose) => {
    const w = await selected()
    lose()
    await relist()
    expect(w.find('[data-testid="pg-current-unknown"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-assign-submit"]').exists()).toBe(false)
    // 分からないまま再試行しても、入力は捨てない。
    await w.find('[data-testid="pg-unknown-reload"]').trigger('click')
    await settle()
    server.assignments = { 42: [] }
    server.unknownAssignments = []
    await w.find('[data-testid="pg-unknown-reload"]').trigger('click')
    await settle()
    expect(box(w, 'pg-check-3').checked).toBe(true)
    noNotice()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(submitted()).toEqual([3])
  })

  it('親が渡す割当が一時的に分からなくなっても、戻れば選択が残る', async () => {
    const w = await selected()
    const member = w.props('member')!
    // 親の値も、取り直した対象の行も、割当が分からない。
    server.unknownAssignments = [42]
    await w.setProps({ member: { ...member, permissionGroups: null } })
    await settle()
    expect(w.find('[data-testid="pg-assign-submit"]').exists()).toBe(false)
    server.unknownAssignments = []
    await w.setProps({ member: { ...member, permissionGroups: [] } })
    await settle()
    expect(box(w, 'pg-check-3').checked).toBe(true)
    noNotice()
  })

  it.each([
    ['対象の行が取得ページにいない', () => { server.assignments = {} }],
    ['対象の行の割当が null', () => { server.unknownAssignments = [42] }],
  ])('送る直前の照合で%s: 送らず、読み込み直して割当を取れたら選択が戻る', async (_, lose) => {
    const w = await selected()
    lose()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(sent()).toHaveLength(0)
    expect(box(w, 'pg-check-3').checked).toBe(true)
    // 分からないうちの読み込み直しでは、入力を捨てない。
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-current-unknown"]').exists()).toBe(true)
    server.assignments = { 42: [] }
    server.unknownAssignments = []
    await w.find('[data-testid="pg-unknown-reload"]').trigger('click')
    await settle()
    expect(box(w, 'pg-check-3').checked).toBe(true)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(submitted()).toEqual([3])
  })

  it.each([
    ['選び直した', [1], [1]],
    ['全部外した', [], []],
  ])('照合の後に選択を%sら、読み込み直しても最新の選択が残る', async (_, after, expected) => {
    const w = await selected()
    server.assignments = {}
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    await w.find('[data-testid="pg-check-3"]').setValue(false)
    for (const id of after) await w.find(`[data-testid="pg-check-${id}"]`).setValue(true)
    server.assignments = { 42: [] }
    // 分からないうちの読み込み直しを挟んでも、最新の選択を持つ。
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    for (const id of [1, 3]) expect(box(w, `pg-check-${id}`).checked).toBe((expected as number[]).includes(id))
  })

  // チーム・組織の一覧は権限の欠けを表示できない（型で必須）。欠けが型で許される管理画面と、共通のダイアログで確かめる。
  describe('管理の編集ダイアログ', () => {
    const name = '[data-testid="pf-name"], [data-testid="admin-pg-name"]'
    async function openEdit() {
      server.view = 'OPEN'
      const w = await mountPage(AdminPermissionGroupsPage)
      ;(w.vm as unknown as AdminVm).openEdit({ id: 3 })
      await settle()
      await w.find(name).setValue('改名中')
      await w.find('[data-testid="pf-perm-4"]').setValue(true)
      boundary.warn.mockReset()
      boundary.error.mockReset()
      return w
    }

    it('対象の権限が分からない間は空とみなさず、保存させず、再試行で入力が戻る', async () => {
      const w = await openEdit()
      server.omitPermissions = true
      await relist()
      expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(true)
      expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
      noNotice()
      server.omitPermissions = false
      await w.find('[data-testid="pf-retry"]').trigger('click')
      await settle()
      expect((w.find(name).element as HTMLInputElement).value).toBe('改名中')
      expect(box(w, 'pf-perm-4').checked).toBe(true)
      expect(box(w, 'pf-perm-2').checked).toBe(true)
    })
  })

  it('開いた時点で対象の権限が分からなければ、空とみなして保存させない', async () => {
    server.view = 'OPEN'
    const w = await mountSuspended(TeamPermissionGroupFormDialog, {
      props: { visible: true, teamSlug: 'team-1', scopeType: 'team', teamId: 7, group: { id: 3, name: '予定', targetRole: 'MEMBER' }, canGrantAdminOnly: true, groupsView: 'OPEN' },
      global: { stubs: primeStubs },
    })
    await settle()
    expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    // 再試行は親の一覧の取り直しを頼む。
    await w.find('[data-testid="pf-retry"]').trigger('click')
    expect(w.emitted('reload')).toHaveLength(1)
  })
})

describe('対象キーの番人', () => {
  it('対象キーは viewTargetKeys だけで組み立てる（文字列の手組みと型の偽装が無い）', () => {
    const root = resolve(process.cwd(), 'app')
    function sources(dir: string): string[] {
      return readdirSync(dir).flatMap((name) => {
        const path = join(dir, name)
        if (statSync(path).isDirectory()) return sources(path)
        return /\.(vue|ts)$/.test(name) && !/\.spec\.ts$/.test(name) && name !== 'useViewWriteOperations.ts' ? [path] : []
      })
    }
    const handmade = sources(root).filter((file) => {
      const source = readFileSync(file, 'utf8')
      if (/as ViewTargetKey\b/.test(source)) return true
      return source.includes('useViewWriteOperations') && /:(group|create|duplicate|member|assign)\b[^`'\n]*[`']/.test(source)
    })
    expect(handmade).toEqual([])
  })
})

describe('書き込みの入口の番人', () => {
  const WRITE_CALL = /\b(createPermissionGroup|updatePermissionGroup|deletePermissionGroup|duplicatePermissionGroup|assignPermissionGroups?|unassignPermissionGroup)\(/g
  function vueFiles(dir: string): string[] {
    return readdirSync(dir).flatMap((name) => {
      const path = join(dir, name)
      if (statSync(path).isDirectory()) return vueFiles(path)
      return name.endsWith('.vue') ? [path] : []
    })
  }
  /** `marker` の直後の括弧の対応する範囲を取り除く。 */
  function strip(source: string, marker: string): string {
    let rest = source
    for (let at = rest.indexOf(marker); at >= 0; at = rest.indexOf(marker)) {
      let depth = 0
      let end = at + marker.length - 1
      do {
        if ('({'.includes(rest[end]!)) depth++
        if (')}'.includes(rest[end]!)) depth--
        end++
      } while (depth > 0 && end < rest.length)
      rest = rest.slice(0, at) + rest.slice(end)
    }
    return rest
  }

  it('画面の書き込み API の呼び出しは、すべて writes.run の中にある', () => {
    const root = resolve(process.cwd(), 'app')
    const outside: string[] = []
    let inside = 0
    for (const file of vueFiles(root)) {
      const source = readFileSync(file, 'utf8')
      const total = source.match(WRITE_CALL)?.length ?? 0
      if (total === 0) continue
      // 管理画面の submitForm は、作成・編集ダイアログの writes.run の中から呼ばれる。
      const rest = strip(strip(source, 'writes.run('), 'function submitForm(groupId: number | null, body: AdminPermissionGroupBody, formView: ExtendedScopeView | null) {')
      const left = rest.match(WRITE_CALL)?.length ?? 0
      if (left > 0) outside.push(`${file}: ${left}`)
      inside += total - left
    }
    expect(outside).toEqual([])
    expect(inside).toBeGreaterThanOrEqual(8)
  })
})
