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
