/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 編集中に開閉が切り替わっても、保存内容が変わっていなければ入力を持ち越す。
 * 範囲外の権限は複数（ファイル以外も）閉鎖の対象にし、名前が隠れる応答（T3b＋T11 後）と隠れない応答の両方で確かめる。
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
/** 出ていなければ null。 */
const checked = (w: Page, id: number) => checkbox(w, id).exists() ? (checkbox(w, id).element as HTMLInputElement).checked : null
const nameValue = (w: Page) => (w.find('[data-testid="pf-name"]').element as HTMLInputElement).value
async function openEdit(w: Page) {
  await w.find('[data-testid="group-edit-1"]').trigger('click')
  await settle()
}
async function switchTo(view: 'OPEN' | 'CLOSED') {
  server.view = view
  useFeatureFlagStore().closureState = view === 'OPEN' ? 'open' : 'closed'
  await settle()
}
async function savedIds(w: Page) {
  await w.find('[data-testid="pf-submit"]').trigger('click')
  await settle()
  expect(server.writes).toHaveLength(1)
  const body = server.writes[0]!.body as { name: string, permissionIds: number[] }
  return [body.name, body.permissionIds]
}
const i18nText = (key: string) => useNuxtApp().$i18n.t(`teamAffiliations.group_form.${key}`)
const warnings = () => boundary.warn.mock.calls.map(call => call[0])

// 2 MANAGE_SCHEDULES・4 MANAGE_POSTS は範囲内。5 MANAGE_FILES・6 MANAGE_SHIFTS・7 MANAGE_RESERVATIONS は範囲外。
beforeAll(async () => {
  server.reset()
  boundary.api.mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockImplementation(async () => server.flags())
  ;(await mountSuspended(TeamPermissionGroupsPage, { global: { stubs } })).unmount()
})

beforeEach(() => {
  server.reset()
  server.closedPermissions = ['MANAGE_FILES', 'MANAGE_SHIFTS', 'MANAGE_RESERVATIONS']
  server.stored[0]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_FILES', 'MANAGE_SHIFTS']
  boundary.warn.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

describe.each([
  ['名前が隠れる', true],
  ['名前が隠れない', false],
])('%s応答: 編集中の開閉の切り替え', (_, namesHidden) => {
  beforeEach(() => {
    server.namesHidden = namesHidden
  })

  /** 名前を変え、範囲内の 4 を足し、範囲外は保持の 5 を外して、持っていない 7 を足す。 */
  async function editOpen(w: Page) {
    await openEdit(w)
    await w.find('[data-testid="pf-name"]').setValue('入力中')
    await checkbox(w, 4).setValue(true)
    await checkbox(w, 5).setValue(false)
    await checkbox(w, 7).setValue(true)
  }

  it('OPEN→CLOSED: 名前と範囲内は残り、範囲外は調整して知らせる', async () => {
    server.view = 'OPEN'
    const w = await mountPage()
    await editOpen(w)
    await switchTo('CLOSED')
    expect(nameValue(w)).toBe('入力中')
    expect([checked(w, 2), checked(w, 4)]).toEqual([true, true])
    // 保持している範囲外は、名前が出るなら外せない状態に戻り、隠れるなら出ない。持っていない範囲外は出ない。
    expect([checked(w, 5), checked(w, 6), checked(w, 7)]).toEqual(namesHidden ? [null, null, null] : [true, true, null])
    expect(warnings()).toEqual([i18nText('pruned_selection')])
    expect(await savedIds(w)).toEqual(['入力中', namesHidden ? [2, 4] : [2, 4, 5, 6]])
  })

  it('OPEN→CLOSED→OPEN: 利用者の範囲外の選択に戻して知らせる', async () => {
    server.view = 'OPEN'
    const w = await mountPage()
    await editOpen(w)
    await switchTo('CLOSED')
    boundary.warn.mockReset()
    await switchTo('OPEN')
    expect(nameValue(w)).toBe('入力中')
    expect([checked(w, 2), checked(w, 4), checked(w, 5), checked(w, 6), checked(w, 7)]).toEqual([true, true, false, true, true])
    expect(warnings()).toEqual([i18nText('input_restored')])
    expect(await savedIds(w)).toEqual(['入力中', [2, 4, 6, 7]])
  })

  it('CLOSED→OPEN: 名前と範囲内は残り、持っている範囲外は選ばれた状態になる', async () => {
    const w = await mountPage()
    await openEdit(w)
    await w.find('[data-testid="pf-name"]').setValue('入力中')
    await checkbox(w, 4).setValue(true)
    await switchTo('OPEN')
    expect(nameValue(w)).toBe('入力中')
    expect([checked(w, 2), checked(w, 4), checked(w, 5), checked(w, 6), checked(w, 7)]).toEqual([true, true, true, true, false])
    // 隠れていた持ち分を選択に加えたときだけ知らせる（見えていたなら選択は変わらない）。
    expect(warnings()).toEqual(namesHidden ? [i18nText('held_shown')] : [])
    expect(await savedIds(w)).toEqual(['入力中', [2, 4, 5, 6]])
  })

  it.each([
    ['名前', () => { server.stored[0]!.name = '別の場所で改名' }],
    ['範囲内の権限', () => { server.stored[0]!.permissions = ['MANAGE_POSTS', 'MANAGE_FILES', 'MANAGE_SHIFTS'] }],
  ])('切り替えと同時に%sが保存し直されていれば、初期化して知らせる', async (_, change) => {
    server.view = 'OPEN'
    const w = await mountPage()
    await editOpen(w)
    change()
    await switchTo('CLOSED')
    expect(nameValue(w)).toBe(server.stored[0]!.name)
    expect(warnings()).toContain(i18nText('refreshed_changed'))
  })

  it.each(['OPEN', 'CLOSED'] as const)('%sで始めて見えた範囲外の権限が、後で別の場所で外されたら初期化して知らせる', async (start) => {
    server.view = start
    const w = await mountPage()
    await openEdit(w)
    await w.find('[data-testid="pf-name"]').setValue('入力中')
    await switchTo('OPEN')
    await switchTo('CLOSED')
    boundary.warn.mockReset()
    server.stored[0]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_SHIFTS']
    await switchTo('OPEN')
    expect(warnings()).toContain(i18nText('refreshed_changed'))
    expect([nameValue(w), checked(w, 5)]).toEqual(['混在', false])
  })
})
