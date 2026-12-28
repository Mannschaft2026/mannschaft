/**
 * 陣 A4-7 T3b＋T11（CMP-261217-2355。Codex 検分 P2）: 表示版の絞り込みで自動的に選択から外れた権限は、閉鎖中に何を編集しても、
 * 再開放したときに選択へ戻る。利用者が自分で外した権限だけが、保存で消えてよい。
 *
 * BE（T3b＋T11 後）は閉鎖中に範囲外の名前を GET・カタログから除き、閉鎖の版の更新では保存済みの範囲外を合成して残す。
 * 開放の版の更新は合成しない（送ったとおりに保存する）ので、FE が自動で外した ID を戻し忘れると、開放後の保存で消える。
 * 本試験は遷移の組合せを表で並べ、送る ID と保存後の紐付け（偽の BE の保存内容）を確かめる。
 */
import { computed } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import { primeStubs } from '../../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), warn: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: boundary.warn, info: vi.fn() }))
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

const stubs = { ...primeStubs, NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' }, PageHeader: true }

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
async function mountPage() {
  const w = await mountSuspended(TeamPermissionGroupsPage, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
const checkbox = (w: Page, id: number) => w.find(`[data-testid="pf-perm-${id}"]`)
const checked = (w: Page, id: number) => checkbox(w, id).exists() ? (checkbox(w, id).element as HTMLInputElement).checked : null

type View = 'OPEN' | 'CLOSED'
type Step = { to: View } | { check: number, value: boolean }

async function switchTo(view: View) {
  server.view = view
  useFeatureFlagStore().closureState = view === 'OPEN' ? 'open' : 'closed'
  await settle()
}
async function run(w: Page, steps: readonly Step[]) {
  for (const step of steps) {
    if ('to' in step) await switchTo(step.to)
    else {
      expect(checkbox(w, step.check).exists(), `pf-perm-${step.check} が出ている`).toBe(true)
      await checkbox(w, step.check).setValue(step.value)
      await settle()
    }
  }
}
async function save(w: Page) {
  await w.find('[data-testid="pf-submit"]').trigger('click')
  await settle()
  expect(server.writes).toHaveLength(1)
  return server.writes[0]!
}

// 2 MANAGE_SCHEDULES・4 MANAGE_POSTS は範囲内。5 MANAGE_FILES・6 MANAGE_SHIFTS・7 MANAGE_RESERVATIONS は範囲外。
// 編集対象のグループ 1 は 2・5・6 を保存している。
const ID = { 2: 'MANAGE_SCHEDULES', 4: 'MANAGE_POSTS', 5: 'MANAGE_FILES', 6: 'MANAGE_SHIFTS', 7: 'MANAGE_RESERVATIONS' } as const
const names = (ids: number[]) => ids.map(id => ID[id as keyof typeof ID]).sort()

beforeAll(async () => {
  server.reset()
  boundary.api.mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockImplementation(async () => server.flags())
  ;(await mountSuspended(TeamPermissionGroupsPage, { global: { stubs } })).unmount()
})

beforeEach(() => {
  server.reset()
  server.namesHidden = true
  server.closedPermissions = ['MANAGE_FILES', 'MANAGE_SHIFTS', 'MANAGE_RESERVATIONS']
  server.stored[0]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_FILES', 'MANAGE_SHIFTS']
  boundary.warn.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

interface Case {
  readonly label: string
  readonly start: View
  readonly steps: readonly Step[]
  /** 保存直前の見え方（null は出ていない）。 */
  readonly shown: Partial<Record<2 | 4 | 5 | 6 | 7, boolean | null>>
  /** 送る ID（昇順）。 */
  readonly sent: number[]
  /** 保存後の紐付け（偽の BE。閉鎖の版では BE と同じく保存済みの範囲外を合成する）。 */
  readonly stored: number[]
}

const EDIT_CASES: Case[] = [
  {
    label: 'OPEN→CLOSED→OPEN（閉鎖中の編集なし）: 自動で外れた 5・6 が戻る',
    start: 'OPEN', steps: [{ to: 'CLOSED' }, { to: 'OPEN' }],
    shown: { 2: true, 5: true, 6: true, 7: false }, sent: [2, 5, 6], stored: [2, 5, 6],
  },
  {
    label: 'OPEN→CLOSED→OPEN（閉鎖中に範囲内を足す）: 自動で外れた 5・6 が戻り、開放版の保存で消えない',
    start: 'OPEN', steps: [{ to: 'CLOSED' }, { check: 4, value: true }, { to: 'OPEN' }],
    shown: { 2: true, 4: true, 5: true, 6: true }, sent: [2, 4, 5, 6], stored: [2, 4, 5, 6],
  },
  {
    label: 'OPEN→CLOSED→OPEN（閉鎖中に範囲内を外す）: 範囲内は利用者の選択どおり、5・6 は戻る',
    start: 'OPEN', steps: [{ check: 4, value: true }, { to: 'CLOSED' }, { check: 2, value: false }, { to: 'OPEN' }],
    shown: { 2: false, 4: true, 5: true, 6: true }, sent: [4, 5, 6], stored: [4, 5, 6],
  },
  {
    label: '開放中に利用者が 5 を外す → CLOSED で編集 → OPEN: 外した 5 は戻らず、自動で外れた 6 だけが戻る',
    start: 'OPEN', steps: [{ check: 5, value: false }, { to: 'CLOSED' }, { check: 4, value: true }, { to: 'OPEN' }],
    shown: { 2: true, 4: true, 5: false, 6: true }, sent: [2, 4, 6], stored: [2, 4, 6],
  },
  {
    label: '開放中に利用者が持っていない 7 を足す → CLOSED で編集 → OPEN: 7 も利用者の選択として戻る',
    start: 'OPEN', steps: [{ check: 7, value: true }, { to: 'CLOSED' }, { check: 4, value: true }, { to: 'OPEN' }],
    shown: { 2: true, 4: true, 5: true, 6: true, 7: true }, sent: [2, 4, 5, 6, 7], stored: [2, 4, 5, 6, 7],
  },
  {
    label: 'OPEN→CLOSED（編集）→OPEN→CLOSED（編集）→OPEN: 開閉を繰り返しても 5・6 が戻る',
    start: 'OPEN',
    steps: [{ to: 'CLOSED' }, { check: 4, value: true }, { to: 'OPEN' }, { to: 'CLOSED' }, { check: 4, value: false }, { to: 'OPEN' }],
    shown: { 2: true, 4: false, 5: true, 6: true }, sent: [2, 5, 6], stored: [2, 5, 6],
  },
  {
    label: '再開放後に利用者が 6 を外す: 戻った後の利用者の操作が勝つ',
    start: 'OPEN', steps: [{ to: 'CLOSED' }, { check: 4, value: true }, { to: 'OPEN' }, { check: 6, value: false }],
    shown: { 2: true, 4: true, 5: true, 6: false }, sent: [2, 4, 5], stored: [2, 4, 5],
  },
  {
    label: 'CLOSED→OPEN→CLOSED（閉鎖中に保存）: 範囲外は送らず、BE の合成で 5・6 が残る',
    start: 'CLOSED', steps: [{ to: 'OPEN' }, { check: 4, value: true }, { to: 'CLOSED' }],
    shown: { 2: true, 4: true, 5: null, 6: null }, sent: [2, 4], stored: [2, 4, 5, 6],
  },
  {
    label: 'CLOSED→OPEN→CLOSED→OPEN（閉鎖中に編集）: 5・6 が戻る',
    start: 'CLOSED', steps: [{ to: 'OPEN' }, { to: 'CLOSED' }, { check: 4, value: true }, { to: 'OPEN' }],
    shown: { 2: true, 4: true, 5: true, 6: true }, sent: [2, 4, 5, 6], stored: [2, 4, 5, 6],
  },
  {
    label: 'CLOSED で開いて編集 → OPEN: 隠れていた持ち分 5・6 が初めて出て選択に加わる',
    start: 'CLOSED', steps: [{ check: 4, value: true }, { to: 'OPEN' }],
    shown: { 2: true, 4: true, 5: true, 6: true }, sent: [2, 4, 5, 6], stored: [2, 4, 5, 6],
  },
]

describe('表示版の切替えで自動で外れた権限の扱い（編集。T3b＋T11 後の名前が隠れる応答）', () => {
  it.each(EDIT_CASES)('$label', async ({ start, steps, shown, sent, stored }) => {
    server.view = start
    const w = await mountPage()
    await w.find('[data-testid="group-edit-1"]').trigger('click')
    await settle()
    await run(w, steps)
    for (const [id, expected] of Object.entries(shown)) {
      expect(checked(w, Number(id)), `pf-perm-${id}`).toBe(expected)
    }
    const write = await save(w)
    expect(write.headers).toEqual({ 'X-Extended-Scope-View': server.view })
    expect((write.body as { permissionIds: number[] }).permissionIds).toEqual(sent)
    expect(server.stored[0]!.permissions.slice().sort()).toEqual(names(stored))
  })
})

describe('表示版の切替えで自動で外れた権限の扱い（作成）', () => {
  it.each([
    ['閉鎖中の編集なし', [] as Step[], [2, 6]],
    ['閉鎖中に範囲内を足す', [{ check: 4, value: true }] as Step[], [2, 4, 6]],
  ] as const)('OPEN で範囲外 6 を選んで作成中 → CLOSED（%s）→ OPEN: 6 が選択に戻る', async (_, closedSteps, sent) => {
    server.view = 'OPEN'
    const w = await mountPage()
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-name"]').setValue('新規')
    await run(w, [{ check: 2, value: true }, { check: 6, value: true }, { to: 'CLOSED' }, ...closedSteps, { to: 'OPEN' }])
    expect(checked(w, 6)).toBe(true)
    const write = await save(w)
    expect(write.method).toBe('POST')
    expect((write.body as { permissionIds: number[] }).permissionIds).toEqual(sent)
  })
})

/**
 * Codex 検分 3 回目 P2: 選べるかどうかを左右する入力（表示版・対象ロール・カタログ）のどれで自動で外れた権限も、どの理由で
 * 選べるようになっても、その時点で選択へ戻す。対象ロールの変更で外れた課金権限（`MANAGE_TEAM_BILLING`。副管理者向けだけ）も
 * 「自動で外れた」と記録し、利用者が自分で外したものとは区別する。
 */
describe('対象ロールの変更で自動で外れた権限の扱い', () => {
  type RoleStep = Step | { role: 'MEMBER' | 'DEPUTY_ADMIN' }
  const BILLING = { id: 8, name: 'MANAGE_TEAM_BILLING', displayName: '課金', scope: 'TEAM', adminOnlyGrantable: false, assignableTargetRoles: ['DEPUTY_ADMIN'] }
  beforeEach(() => {
    server.extraCatalog = [BILLING]
    server.stored = [...server.stored, { id: 9, name: '課金係', targetRole: 'DEPUTY_ADMIN', permissions: ['MANAGE_SCHEDULES', 'MANAGE_TEAM_BILLING'] }]
  })
  async function runRole(w: Page, steps: readonly RoleStep[]) {
    for (const step of steps) {
      if ('role' in step) {
        await w.find('[data-testid="pf-target-role"]').setValue(step.role)
        await settle()
      }
      else await run(w, [step])
    }
  }
  const role = (value: 'MEMBER' | 'DEPUTY_ADMIN') => ({ role: value }) as const

  /** [場合, 開始の表示版, 手順, 8 の選択, 6 の選択（null は確かめない）, 送る ID] */
  const CREATE: ReadonlyArray<readonly [string, View, readonly RoleStep[], boolean, boolean | null, number[]]> = [
    ['開放中に MEMBER → DEPUTY_ADMIN', 'OPEN', [role('MEMBER'), role('DEPUTY_ADMIN')], true, null, [2, 8]],
    ['閉鎖中に MEMBER → 再開放 → DEPUTY_ADMIN（指摘の手順）', 'OPEN', [{ to: 'CLOSED' }, role('MEMBER'), { to: 'OPEN' }, role('DEPUTY_ADMIN')], true, null, [2, 8]],
    ['MEMBER → 閉鎖 → 閉鎖中に DEPUTY_ADMIN → 再開放', 'OPEN', [role('MEMBER'), { to: 'CLOSED' }, role('DEPUTY_ADMIN'), { to: 'OPEN' }], true, null, [2, 8]],
    ['閉鎖中に MEMBER → DEPUTY_ADMIN → 再開放', 'OPEN', [{ to: 'CLOSED' }, role('MEMBER'), role('DEPUTY_ADMIN'), { to: 'OPEN' }], true, null, [2, 8]],
    ['再開放の後に MEMBER → DEPUTY_ADMIN', 'OPEN', [{ to: 'CLOSED' }, { to: 'OPEN' }, role('MEMBER'), role('DEPUTY_ADMIN')], true, null, [2, 8]],
    ['範囲外 6 と課金 8: 閉鎖 → MEMBER → 再開放 → DEPUTY_ADMIN で両方戻る', 'OPEN',
      [{ check: 6, value: true }, { to: 'CLOSED' }, role('MEMBER'), { to: 'OPEN' }, role('DEPUTY_ADMIN')], true, true, [2, 6, 8]],
    ['範囲外 6 と課金 8: MEMBER のまま再開放すると 6 だけ戻る', 'OPEN',
      [{ check: 6, value: true }, { to: 'CLOSED' }, role('MEMBER'), { to: 'OPEN' }], false, true, [2, 6]],
    ['利用者が 8 を外してから MEMBER → DEPUTY_ADMIN: 戻らない', 'OPEN', [{ check: 8, value: false }, role('MEMBER'), role('DEPUTY_ADMIN')], false, null, [2]],
    ['MEMBER の間に利用者が付け外しした範囲内 4 は利用者の選択どおり', 'OPEN', [role('MEMBER'), { check: 4, value: true }, role('DEPUTY_ADMIN')], true, null, [2, 4, 8]],
  ]

  it.each(CREATE)('作成: %s', async (_, start, steps, billing, shifts, sent) => {
    server.view = start
    useFeatureFlagStore().closureState = start === 'OPEN' ? 'open' : 'closed'
    const w = await mountPage()
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-name"]').setValue('新規')
    await runRole(w, [role('DEPUTY_ADMIN'), { check: 2, value: true }, { check: 8, value: true }, ...steps])
    expect(checked(w, 8), 'pf-perm-8').toBe(billing)
    if (shifts !== null) expect(checked(w, 6), 'pf-perm-6').toBe(shifts)
    const write = await save(w)
    expect(write.method).toBe('POST')
    expect((write.body as { permissionIds: number[] }).permissionIds).toEqual(sent)
  })

  /** [場合, 開始の表示版, 手順, 8 の選択, 送る ID, 保存後の権限] */
  const EDIT: ReadonlyArray<readonly [string, View, readonly RoleStep[], boolean, number[], string[]]> = [
    ['開放中に MEMBER → DEPUTY_ADMIN', 'OPEN', [role('MEMBER'), role('DEPUTY_ADMIN')], true, [2, 8], ['MANAGE_SCHEDULES', 'MANAGE_TEAM_BILLING']],
    ['開放中に MEMBER → 閉鎖 → 再開放 → DEPUTY_ADMIN', 'OPEN', [role('MEMBER'), { to: 'CLOSED' }, { to: 'OPEN' }, role('DEPUTY_ADMIN')], true, [2, 8], ['MANAGE_SCHEDULES', 'MANAGE_TEAM_BILLING']],
    ['閉鎖中に MEMBER → DEPUTY_ADMIN', 'CLOSED', [role('MEMBER'), role('DEPUTY_ADMIN')], true, [2, 8], ['MANAGE_SCHEDULES', 'MANAGE_TEAM_BILLING']],
    ['閉鎖中に MEMBER → 再開放 → DEPUTY_ADMIN', 'CLOSED', [role('MEMBER'), { to: 'OPEN' }, role('DEPUTY_ADMIN')], true, [2, 8], ['MANAGE_SCHEDULES', 'MANAGE_TEAM_BILLING']],
    ['利用者が 8 を外してから MEMBER → DEPUTY_ADMIN: 戻らない', 'OPEN', [{ check: 8, value: false }, role('MEMBER'), role('DEPUTY_ADMIN')], false, [2], ['MANAGE_SCHEDULES']],
  ]

  it.each(EDIT)('編集: %s', async (_, start, steps, billing, sent, stored) => {
    server.view = start
    useFeatureFlagStore().closureState = start === 'OPEN' ? 'open' : 'closed'
    const w = await mountPage()
    await w.find('[data-testid="group-edit-9"]').trigger('click')
    await settle()
    await runRole(w, steps)
    expect(checked(w, 8), 'pf-perm-8').toBe(billing)
    const write = await save(w)
    expect((write.body as { permissionIds: number[] }).permissionIds).toEqual(sent)
    expect(server.stored.find(group => group.id === 9)!.permissions.slice().sort()).toEqual(stored)
  })
})
