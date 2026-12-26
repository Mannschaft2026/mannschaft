/**
 * 陣 A4-7 T8a（CMP-261217-2355）:
 * - 同じスコープの排他は、どちらを先に始めても対称にする（行と全行は互いに待たせ、拒否は理由を知らせる）。
 * - 表示は判定できた事実だけを言い切る。隠れている・判定できない権限があるときは「無い」「N 件」と断定しない。
 */
import { computed, defineComponent, h, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import MemberTable from '~/components/MemberTable.vue'
import OrgPermissionGroupList from '~/components/organization/OrgPermissionGroupList.vue'
import PermissionGroupContent from '~/components/team/PermissionGroupContent.vue'
import { resetViewWriteLocks, useViewWriteOperations, viewTargetKeys } from '~/composables/useViewWriteOperations'
import type { PermissionWrite } from '~/composables/writeResync'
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
  server.assignments = { 42: [], 43: [] }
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

const t = (key: string, values?: Record<string, unknown>) => useNuxtApp().$i18n.t(key, values ?? {}) as string
const BUSY = 'teamAffiliations.member_write_busy'
const scope = { type: 'team' as const, id: 7 }
const members = { scopeType: 'team' as const, scopeIds: [7, 'team-1'] }
const rowOf = (userId: number) => ({ ...members, userId })
const HOLDERS = {
  行42: { kind: 'assignmentAdd', row: rowOf(42) },
  行43: { kind: 'assignmentReplace', row: rowOf(43) },
  全行: { kind: 'groupDelete', members },
  別スコープの全行: { kind: 'groupUpdate', members: { scopeType: 'team', scopeIds: [8, 'team-2'] } },
} satisfies Record<string, PermissionWrite>
/** [先に始めた書き込み, 後の書き込み, 後を拒否する理由（送れるなら null）]。 */
const PAIRS: [keyof typeof HOLDERS, keyof typeof HOLDERS, string | null][] = [
  ['行42', '行42', 'same_member'],
  ['行42', '行43', null],
  ['行42', '全行', 'member_writing'],
  ['全行', '行42', 'group_writing'],
  ['全行', '全行', null],
  ['行42', '別スコープの全行', null],
  ['別スコープの全行', '行42', null],
]

async function mountWrites() {
  let writes!: ReturnType<typeof useViewWriteOperations>[]
  await mountSuspended(defineComponent({
    setup() {
      // 別々の画面（単一進行も対象キーも共有しない）。
      writes = [0, 1].map(() => useViewWriteOperations({
        flight: { busy: false, start: () => () => {} }, reloading: () => false, reloadSince: async () => 'applied', scope: () => scope,
      }))
      return () => h('div')
    },
  }))
  return (index: number, effect: PermissionWrite, write: () => Promise<unknown>) => writes[index]!.run({
    target: viewTargetKeys.group(scope, index), hold: 'write', effect, sendable: () => 'target',
    write, onSuccess: () => {}, onFailure: () => {},
  })
}

describe('メンバー行の排他の組み合わせ', () => {
  it.each(PAIRS)('%s の送信中の %s', async (first, second, reason) => {
    const run = await mountWrites()
    let release!: () => void
    const held = run(0, HOLDERS[first], () => new Promise<void>((resolve) => { release = resolve }))
    await settle()
    const sent = vi.fn(async () => {})
    await run(1, HOLDERS[second], sent)
    expect(sent).toHaveBeenCalledTimes(reason ? 0 : 1)
    expect(boundary.warn.mock.calls).toEqual(reason ? [[t(`${BUSY}.${reason}`)]] : [])
    release()
    await held
    // 完了すれば送れる。
    const again = vi.fn(async () => {})
    await run(1, HOLDERS[second], again)
    expect(again).toHaveBeenCalledTimes(1)
  })

  it.each([['行42', '全行'], ['全行', '行42']] as const)('%s の結果が分からなくても %s は送れる（古い行は取り直しが止める）', async (first, second) => {
    const run = await mountWrites()
    await run(0, HOLDERS[first], async () => { throw apiError(500, 'COMMON_999') })
    const sent = vi.fn(async () => {})
    await run(1, HOLDERS[second], sent)
    expect(sent).toHaveBeenCalledTimes(1)
  })
})

interface AdminVm { deleteGroup: (g: { id: number, name: string }) => Promise<void> }
async function mountBoth() {
  const table = await mountSuspended(MemberTable, {
    props: { scopeType: 'team' as const, scopeId: 'team-1', profileScopeId: 7, canChangeRole: true, canRemove: true, canAssignPermissionGroups: true, canManageAssignedMembers: true },
    global: { stubs },
  })
  const admin = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
  await settle()
  return {
    table,
    remove: () => void (admin.vm as unknown as AdminVm).deleteGroup({ id: 3, name: '予定' }),
    changeRole: () => void (table.vm as unknown as { changeRole: (userId: number, roleId: number) => Promise<void> }).changeRole(42, 3),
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
const sentMethods = () => boundary.api.mock.calls
  .map(call => (call[1] as { method?: string } | undefined)?.method ?? 'GET')
  .filter(method => method !== 'GET')

describe('メンバー一覧と管理画面の排他', () => {
  it('ロール変更の送信中は、グループを削除せず理由を知らせる', async () => {
    const { remove, changeRole } = await mountBoth()
    const release = holdNextWrite()
    changeRole()
    await settle()
    remove()
    await settle()
    expect(sentMethods()).toEqual(['PATCH'])
    expect(boundary.warn).toHaveBeenCalledWith(t(`${BUSY}.member_writing`))
    await release()
    remove()
    await settle()
    expect(sentMethods()).toEqual(['PATCH', 'DELETE'])
  })

  it('グループの削除中は、行の操作を止めて理由を出す', async () => {
    const { table, remove, changeRole } = await mountBoth()
    const release = holdNextWrite()
    remove()
    await settle()
    changeRole()
    await settle()
    expect(sentMethods()).toEqual(['DELETE'])
    expect(boundary.warn).toHaveBeenCalledWith(t(`${BUSY}.group_writing`))
    expect((table.find('[data-testid="member-remove-42"]').element as HTMLButtonElement).disabled).toBe(true)
    expect(table.find('[data-testid="member-write-busy"]').text()).toBe(t(`${BUSY}.group_writing`))
    await release()
    expect(table.find('[data-testid="member-write-busy"]').exists()).toBe(false)
  })
})

/** 一覧の応答のグループ。 */
const group = (permissions: string[] | undefined, extra: Record<string, unknown> = {}) =>
  ({ id: 1, name: 'G', targetRole: 'MEMBER', permissions, restrictedByExtendedScope: false, retainedByExtendedScope: [], ...extra })
const CASES = [
  ['権限なし', group([]), [], 'none', 'count', 0],
  ['権限あり', group(['MANAGE_POSTS']), [], 'current', 'count', 1],
  ['権限が取得できない', group(undefined), [], 'unknown', 'count_unknown', 0],
  ['名前が隠れた権限だけ', group([], { restrictedByExtendedScope: true }), [], 'hidden', 'count_hidden', 0],
  ['名前が隠れた権限を含む', group(['MANAGE_POSTS'], { restrictedByExtendedScope: true }), [], 'current+hidden', 'count_partial', 1],
  ['画面で出さない権限だけ', group(['MANAGE_FILES']), ['MANAGE_FILES'], 'hidden', 'count', 1],
] as const

describe.each(['closed', 'unknown'] as const)('隠れている権限の表示（開閉 %s）', (closureState) => {
  beforeEach(() => {
    useFeatureFlagStore().closureState = closureState
  })

  it.each(CASES)('%s: 内容は分かることだけを言う', async (_, value, hideNames, shown) => {
    const w = await mountSuspended(PermissionGroupContent, { props: { group: value, hideNames } })
    const has = (id: string) => w.find(`[data-testid="pg-content-${id}-1"]`).exists()
    expect(has('unknown')).toBe(shown === 'unknown')
    expect(has('hidden')).toBe(shown.includes('hidden'))
    expect(has('current')).toBe(shown === 'none' || shown.startsWith('current'))
    expect(w.text().includes(t('teamAffiliations.group_content.none'))).toBe(shown === 'none')
    if (shown.includes('hidden')) {
      // 開閉が分からないときは「提供していない機能」と断定しない。
      const key = closureState === 'closed' ? 'hidden' : 'hidden_unconfirmed'
      expect(w.find('[data-testid="pg-content-hidden-1"]').text()).toBe(t(`teamAffiliations.group_content.${key}`))
    }
  })

  it.each(CASES)('%s: 一覧の件数は分かることだけを言う', async (_, value, _hide, _shown, key, count) => {
    const w = await mountSuspended(OrgPermissionGroupList, { props: { groups: [value as never] }, global: { stubs } })
    expect(w.find('[data-testid="group-count-1"]').text()).toBe(t(`teamAffiliations.permission_group_list.${key}`, { count }))
  })
})

describe('管理画面の一覧の件数', () => {
  it.each([
    ['権限が取得できない', () => { server.omitPermissions = true }, 3, 'count_unknown'],
    ['名前が隠れた権限だけ', () => { server.view = 'CLOSED'; server.namesHidden = true }, 2, 'count_hidden'],
  ] as const)('%s ときは 0 件と言わない', async (_, arrange, id, key) => {
    arrange()
    const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
    await settle()
    expect(w.find(`[data-testid="group-count-${id}"]`).text()).toBe(t(`teamAffiliations.permission_group_list.${key}`))
  })
})
