/**
 * 陣 A4-7 T8a（CMP-261217-2355）:
 * - 書き込みの完了・結果不明の通知は、BE がその書き込みで変えるデータを表示しているすべての一覧に届ける。
 *   対応表は `composables/writeResync.ts`（削除・更新はスコープのメンバー行すべて。BE は削除で割当も消し、
 *   メンバー行はグループ名を表示する）。
 * - 「入力があるか」は、利用者が打ち込んだ途中の値まで含めて判定する（値は代入せず、入力欄に打ち込む）。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { computed, defineComponent, effectScope, h, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import MemberTable from '~/components/MemberTable.vue'
import { resetViewWriteLocks, useViewWriteOperations, viewTargetKeys } from '~/composables/useViewWriteOperations'
import { memberRowsWrittenSince, registerMemberList } from '~/composables/useMemberRowWrites'
import { WRITE_RESYNC, type PermissionWrite } from '~/composables/writeResync'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'
import { apiError } from '../helpers/extendedScopeApi'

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
  for (let i = 0; i < 8; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  server.applyDeletes = true
  server.assignments = { 42: [3], 43: [] }
  resetViewWriteLocks()
  boundary.warn.mockReset()
  boundary.error.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useTeamStore().myTeams = [{ id: 7, slug: 'team-1', role: 'ADMIN' }] as never
  useScopeStore().setTeamScope(7, 'テストチーム')
  vi.stubGlobal('confirm', () => true)
})
afterEach(() => vi.unstubAllGlobals())

const row = { scopeType: 'team' as const, scopeIds: [7, 'team-1'], userId: 42 }
const members = { scopeType: 'team' as const, scopeIds: [7, 'team-1'] }
/** 書き込みの種類ごとに、BE が変えるメンバー行（`PermissionGroupService`）。 */
const EFFECTS: [PermissionWrite, 'none' | 'row' | 'all'][] = [
  [{ kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, 'none'],
  [{ kind: 'groupDuplicate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, 'none'],
  [{ kind: 'groupUpdate', members }, 'all'],
  [{ kind: 'groupDelete', members }, 'all'],
  [{ kind: 'assignmentReplace', row }, 'row'],
  [{ kind: 'assignmentAdd', row }, 'row'],
]
const OUTCOMES = [['成功', null, true], ['結果不明', 500, true], ['拒否', 400, false]] as const

describe('書き込みの種類 → 再同期する一覧', () => {
  it('対応表は全種類を持つ', () => {
    expect(Object.keys(WRITE_RESYNC).sort()).toEqual(EFFECTS.map(([e]) => e.kind).sort())
  })

  describe.each(EFFECTS)('%o', (effect, rows) => {
    it.each(OUTCOMES)('%sのメンバー行の印', async (_, status, changed) => {
      let run!: () => Promise<void>
      await mountSuspended(defineComponent({
        setup() {
          const writes = useViewWriteOperations({ reloading: () => false, reloadSince: async () => 'applied', scope: () => ({ type: 'team', id: 7 }) })
          run = () => writes.run({
            target: viewTargetKeys.groupCreate({ type: 'team', id: 7 }), hold: 'write', effect, sendable: () => 'target',
            write: async () => { if (status) throw apiError(status, 'COMMON_999') }, onSuccess: () => {}, onFailure: () => {},
          })
          return () => h('div')
        },
      }))
      const list = effectScope()
      list.run(() => registerMemberList(() => members, () => 0))
      await run()
      const written = memberRowsWrittenSince('team', ['team-1'], 0)
      expect({ all: written.all, rows: [...written.userIds] }).toEqual({
        all: changed && rows === 'all',
        rows: changed && rows === 'row' ? [42] : [],
      })
      list.stop()
    })
  })
})

interface AdminVm {
  load: () => Promise<unknown>
  assignUserId: number | null
  openEdit: (g: { id: number }) => void
  deleteGroup: (g: { id: number, name: string }) => Promise<void>
}
async function mountAdmin() {
  const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
  await settle()
  return w
}
const adminVm = (w: Awaited<ReturnType<typeof mountAdmin>>) => w.vm as unknown as AdminVm
async function mountTable() {
  const w = await mountSuspended(MemberTable, {
    props: { scopeType: 'team' as const, scopeId: 'team-1', profileScopeId: 7, canChangeRole: true, canRemove: true, canAssignPermissionGroups: true, canManageAssignedMembers: true },
    global: { stubs },
  })
  await settle()
  return w
}
type Table = Awaited<ReturnType<typeof mountTable>>
const assigned = (w: Table) => (w.vm as unknown as { permissionGroupTargetOf: (id: number) => { permissionGroups: { id: number, name: string }[] } | null })
  .permissionGroupTargetOf(42)?.permissionGroups
const removeDisabled = (w: Table) => (w.find('[data-testid="member-remove-42"]').element as HTMLButtonElement).disabled
function holdNextWrite() {
  let release!: () => void
  server.holdWrite = new Promise<void>((resolve) => { release = resolve })
  return async () => {
    release()
    await settle()
  }
}

const GROUP_WRITES = [
  ['削除', async (w: Awaited<ReturnType<typeof mountAdmin>>) => { void adminVm(w).deleteGroup({ id: 3, name: '予定' }) }, [] as unknown[]],
  ['更新', async (w: Awaited<ReturnType<typeof mountAdmin>>) => {
    adminVm(w).openEdit({ id: 3 })
    await settle()
    await w.find('[data-testid="admin-pg-name"]').setValue('改名')
    await w.find('[data-testid="pf-submit"]').trigger('click')
  }, [{ id: 3, name: '改名' }] as unknown[]],
] as const

describe.each(GROUP_WRITES)('グループの%s', (kind, write, after) => {
  // 偽の BE はメンバー行のグループ名に ID を返すので、更新は取り直したこと（GET の増加）で確かめる。
  const expectResynced = (table: Table, before: number) => {
    expect(server.gets.members).toBeGreaterThan(before)
    if (kind === '削除') expect(assigned(table)).toEqual(after)
  }

  it.each([['成功', null], ['結果不明', 500]] as const)('%s: メンバー一覧を取り直す', async (_, status) => {
    const table = await mountTable()
    const admin = await mountAdmin()
    if (status) server.applyThenFail = status
    const before = server.gets.members
    await write(admin)
    await settle()
    expectResynced(table, before)
  })

  it('応答待ちの間は行を操作させず、完了前に始めた取得は採用後に取り直す', async () => {
    const table = await mountTable()
    const admin = await mountAdmin()
    const release = holdNextWrite()
    await write(admin)
    await settle()
    expect(removeDisabled(table)).toBe(true)
    let releaseMembers!: () => void
    server.holdMembers = new Promise<void>((resolve) => { releaseMembers = resolve })
    void (table.vm as unknown as { refresh: () => Promise<void> }).refresh()
    await settle()
    const before = server.gets.members
    await release()
    releaseMembers()
    await settle()
    expectResynced(table, before)
    expect(removeDisabled(table)).toBe(false)
  })
})

const RELOADS = [
  ['一覧の取り直し', async (w: Awaited<ReturnType<typeof mountAdmin>>) => { void adminVm(w).load() }],
  ['開閉の切り替わり', async () => { server.view = 'CLOSED'; useFeatureFlagStore().closureState = 'closed' }],
] as const

describe('管理の割当ダイアログの打ち込み途中の値', () => {
  async function type(text: string) {
    const w = await mountAdmin()
    await w.find('[data-testid="permission-group-assign-3"]').trigger('click')
    await settle()
    const input = w.find('#admin-pg-assign-user')
    // blur も Enter もしない。
    await input.setValue(text)
    await settle()
    return w
  }
  const value = (w: Awaited<ReturnType<typeof mountAdmin>>) => (w.find('#admin-pg-assign-user').element as HTMLInputElement).value

  describe.each(['42', '４２', '4a'])('「%s」', (text) => {
    it.each(RELOADS)('%sでも閉じず、打ちかけの値が残る', async (_, reload) => {
      const w = await type(text)
      await reload(w)
      await settle()
      expect(w.find('#admin-pg-assign-user').exists()).toBe(true)
      expect(value(w)).toBe(text)
      expect(boundary.warn).not.toHaveBeenCalledWith(expect.stringContaining('閉じ'))
    })
  })

  it('打ち込んだだけで、その利用者へ割り当てられる', async () => {
    const w = await type('42')
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(server.writes.map(write => write.url)).toEqual(['/api/v1/admin/permission-groups/3/assign/42'])
  })

  it('数字でない入力は送らせない', async () => {
    const w = await type('4a')
    expect((w.find('#admin-pg-assign-submit').element as HTMLButtonElement).disabled).toBe(true)
  })
})

describe('確定が遅れる入力部品', () => {
  it.each([
    'app/pages/admin/permission-groups.vue',
    'app/pages/teams/[slug]/permission-groups.vue',
    'app/pages/organizations/[slug]/permission-groups.vue',
    'app/components/team/TeamPermissionGroupFormDialog.vue',
    'app/components/team/TeamMemberPermissionGroupsDialog.vue',
  ])('%s は使わない（打ち込み途中の値が判定に届かない）', (file) => {
    const source = readFileSync(resolve(process.cwd(), file), 'utf8')
    expect(source).not.toMatch(/<(InputNumber|AutoComplete|DatePicker|InputMask)\b/)
  })
})
