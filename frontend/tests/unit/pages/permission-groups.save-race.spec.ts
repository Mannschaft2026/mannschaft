/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 保存の応答が遅れて届くときの状態遷移。操作（保存中のキャンセル・対象切替）×
 * 応答（成功・失敗・拒否、開閉変化あり／なし、公開フラグや一覧の取り直し失敗）で、一覧 GET の回数とフォームの状態を固定する。
 */
import { computed, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import TeamPermissionGroupFormDialog from '~/components/team/TeamPermissionGroupFormDialog.vue'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), warn: vi.fn(), error: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: boundary.error, warn: boundary.warn, info: vi.fn() }))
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

const stubs = { ...primeStubs, NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' }, PageHeader: true }

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
/** 次の書き込みの応答を保留し、解放する関数を返す。 */
function holdNextWrite() {
  let release!: () => void
  server.holdWrite = new Promise<void>((resolve) => { release = resolve })
  return async () => {
    release()
    await settle()
  }
}

async function mountPage(page: typeof TeamPermissionGroupsPage) {
  const w = await mountSuspended(page, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
const form = (w: Page) => w.findComponent(TeamPermissionGroupFormDialog)
/** 親（権限の喪失・対象の切替）による強制の終了。利用者の操作では保存中は閉じられない。 */
async function closeForm(w: Page) {
  form(w).vm.$emit('update:visible', false)
  await settle()
}
async function openEdit(w: Page, id: number) {
  await w.find(`[data-testid="group-edit-${id}"]`).trigger('click')
  await settle()
}
const nameValue = (w: Page) => (w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').element as HTMLInputElement).value
const submitDisabled = (w: Page) => (w.find('[data-testid="pf-submit"]').element as HTMLButtonElement).disabled
async function submit(w: Page) {
  await w.find('[data-testid="pf-submit"]').trigger('click')
  await settle()
}

const formShown = (w: Page) => w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').exists()
/** 単一進行で次の操作を始められなかった行の、応答の後の一覧 GET と失敗の通知の回数。 */
const BLOCKED: Record<Outcome, { gets: number, errors: number }> = {
  success: { gets: 1, errors: 0 },
  failure: { gets: 0, errors: 1 },
  unknown: { gets: 1, errors: 1 },
  rejected: { gets: 0, errors: 1 },
  flagsFailed: { gets: 0, errors: 1 },
  closureChanged: { gets: 1, errors: 1 },
}

/** 保存中の利用者の操作。 */
type Interrupt = 'none' | 'cancel' | 'switch'
/** 応答の起こし方。 */
/** failure は確定した拒否(4xx)、unknown は結果が分からない失敗(5xx)。 */
type Outcome = 'success' | 'failure' | 'unknown' | 'rejected' | 'closureChanged' | 'flagsFailed'
function arrange(outcome: Outcome) {
  if (outcome === 'failure') server.rejectOnce = [400, 'COMMON_001']
  if (outcome === 'unknown') server.rejectOnce = [500, 'COMMON_999']
  if (outcome === 'rejected') server.rejectOnce = [409, 'FEATURE_GATE_002']
  if (outcome === 'closureChanged') server.view = 'OPEN'
  if (outcome === 'flagsFailed') {
    server.rejectOnce = [409, 'FEATURE_GATE_002']
    server.failFlags = true
  }
}

interface Row {
  interrupt: Interrupt
  outcome: Outcome
  /** 応答の後に増える一覧 GET の回数。 */
  gets: number
  /** 切り替えた先の入力が残るか（switch の行だけ）。 */
  keepsInput?: boolean
  warns: number
  errors: number
}
const TABLE: Row[] = [
  { interrupt: 'none', outcome: 'success', gets: 1, warns: 0, errors: 0 },
  { interrupt: 'none', outcome: 'rejected', gets: 1, warns: 1, errors: 0 },
  { interrupt: 'none', outcome: 'closureChanged', gets: 1, warns: 1, errors: 0 },
  { interrupt: 'none', outcome: 'flagsFailed', gets: 1, warns: 1, errors: 0 },
  // 閉じた後は一覧の更新だけ（成功は取り直す。拒否は開閉が変わらなければ取り直さず、失敗だけを知らせる）。
  { interrupt: 'cancel', outcome: 'success', gets: 1, warns: 0, errors: 0 },
  { interrupt: 'cancel', outcome: 'failure', gets: 0, warns: 0, errors: 1 },
  { interrupt: 'cancel', outcome: 'rejected', gets: 0, warns: 0, errors: 1 },
  { interrupt: 'cancel', outcome: 'unknown', gets: 1, warns: 0, errors: 1 },
  { interrupt: 'cancel', outcome: 'closureChanged', gets: 1, warns: 0, errors: 1 },
  // 別の対象を開いた後は、そのフォームを書き換えない（開閉が実際に変わったときだけ監視が取り直して初期化する）。
  { interrupt: 'switch', outcome: 'success', gets: 0, keepsInput: true, warns: 0, errors: 0 },
  { interrupt: 'switch', outcome: 'failure', gets: 0, keepsInput: true, warns: 0, errors: 1 },
  { interrupt: 'switch', outcome: 'unknown', gets: 1, keepsInput: true, warns: 0, errors: 1 },
  { interrupt: 'switch', outcome: 'rejected', gets: 0, keepsInput: true, warns: 0, errors: 1 },
  { interrupt: 'switch', outcome: 'flagsFailed', gets: 0, keepsInput: true, warns: 0, errors: 1 },
  { interrupt: 'switch', outcome: 'closureChanged', gets: 1, keepsInput: false, warns: 0, errors: 1 },
]

beforeAll(async () => {
  server.reset()
  boundary.api.mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockImplementation(async () => server.flags())
  ;(await mountSuspended(TeamPermissionGroupsPage, { global: { stubs } })).unmount()
})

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
})

describe.each([
  ['チーム', TeamPermissionGroupsPage],
  ['組織', OrgPermissionGroupsPage],
  ['管理', AdminPermissionGroupsPage],
] as const)('%sの画面: 作成・編集の保存の応答が遅れて届く', (label, page) => {
  async function open(w: Page, id: number) {
    if (label !== '管理') return openEdit(w, id)
    ;(w.vm as unknown as { openEdit: (g: { id: number }) => void }).openEdit({ id })
    await settle()
  }

  it.each(TABLE.filter(row => row.interrupt === 'switch'))('$interrupt × $outcome: 単一進行により開始できない', async (row) => {
    const w = await mountPage(page)
    await open(w, 3)
    const release = holdNextWrite()
    await submit(w)
    await closeForm(w)
    await open(w, 1)
    expect(formShown(w)).toBe(false)
    const before = server.gets.groups
    arrange(row.outcome)
    await release()
    expect(server.gets.groups - before).toBe(BLOCKED[row.outcome].gets)
    expect(boundary.error).toHaveBeenCalledTimes(BLOCKED[row.outcome].errors)
    expect(formShown(w)).toBe(false)
  })

  it.each(TABLE.filter(row => row.interrupt !== 'switch'))('$interrupt × $outcome', async (row) => {
    const w = await mountPage(page)
    await open(w, 3)
    const release = holdNextWrite()
    await submit(w)
    if (row.interrupt !== 'none') {
      // 利用者は閉じられない（ここは親による強制の終了）。
      expect((w.find('[data-testid="pf-cancel"]').element as HTMLButtonElement).disabled).toBe(true)
      await closeForm(w)
    }
    const before = server.gets.groups
    arrange(row.outcome)
    await release()

    expect(server.gets.groups - before).toBe(row.gets)
    expect(boundary.warn).toHaveBeenCalledTimes(row.warns)
    expect(boundary.error).toHaveBeenCalledTimes(row.errors)
    if (row.interrupt === 'cancel') expect(w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').exists()).toBe(false)
  })

  it('切り替えた先は単一進行により開始できず、遅れて成功した保存の分は一覧に反映する', async () => {
    const w = await mountPage(page)
    await open(w, 3)
    const release = holdNextWrite()
    await submit(w)
    await closeForm(w)
    await open(w, 1)
    expect(formShown(w)).toBe(false)
    const before = server.gets.groups
    await release()
    expect(server.gets.groups - before).toBe(1)
  })

  it('切り替えた先の保存は単一進行により開始できず、先の応答の後に始められる', async () => {
    const w = await mountPage(page)
    await open(w, 3)
    const release = holdNextWrite()
    await submit(w)
    await closeForm(w)
    await open(w, 1)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    await release()
    await open(w, 1)
    await submit(w)
    expect(server.writes).toHaveLength(2)
    expect(w.find('[data-testid="pf-saved"]').exists()).toBe(true)
  })

  it('拒否後の一覧の取り直しに失敗したら、GET は 1 回でフォームを閉じる', async () => {
    const w = await mountPage(page)
    await open(w, 3)
    const release = holdNextWrite()
    await submit(w)
    const before = server.gets.groups
    server.failGroups = true
    arrange('closureChanged')
    await release()
    expect(server.gets.groups - before).toBe(1)
    expect(w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').exists()).toBe(false)
  })
})

/** 同じ対象を開き直したときの、先の保存の結果と取り直しの成否。 */
const REOPEN = (['success', 'rejected', 'failure', 'unknown'] as const)
  .flatMap(outcome => (['ok', 'fail'] as const).map(refresh => ({ outcome, refresh })))

describe.each([
  ['チーム', TeamPermissionGroupsPage],
  ['組織', OrgPermissionGroupsPage],
  ['管理', AdminPermissionGroupsPage],
] as const)('%sの画面: 保存中に同じグループを開き直す', (label, page) => {
  async function open(w: Page, id: number) {
    if (label !== '管理') return openEdit(w, id)
    ;(w.vm as unknown as { openEdit: (g: { id: number }) => void }).openEdit({ id })
    await settle()
  }
  const permission = (w: Page, id: number) => w.find(`[data-testid="pf-perm-${id}"]`)
  /** 一覧のエラー区画の再試行。 */
  function retryButton(w: Page) {
    const button = w.find('[data-testid="permission-groups-retry"]')
    if (button.exists()) return button
    if (label === '管理') return w.find('[data-testid="permission-groups-load-error"] button')
    return w.findAll('button').find(b => b.text() === useNuxtApp().$i18n.t('loadErrorState.retry'))!
  }

  it.each(REOPEN)('保存 $outcome × 取り直し $refresh', async ({ outcome, refresh }) => {
    const w = await mountPage(page)
    await open(w, 3)
    await permission(w, 4).setValue(true)
    const release = holdNextWrite()
    await submit(w)
    await closeForm(w)
    await open(w, 3)
    // 単一進行により、先の保存が終わって取り直すまで開き直せない。
    expect(formShown(w)).toBe(false)

    const before = server.gets.groups
    if (outcome !== 'success') arrange(outcome)
    server.failGroups = refresh === 'fail'
    await release()
    // 成功は応答で取り直す。拒否・失敗は次に開いたときに取り直す。
    // 結果が分からない失敗も、成功と同じく自分で取り直す。
    if (refresh === 'ok' || (outcome !== 'success' && outcome !== 'unknown')) await open(w, 3)
    expect(server.gets.groups - before).toBe(1)

    if (refresh === 'fail') {
      // 一覧のエラー区画から再試行すれば、最新値で編集できる。
      expect(w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').exists()).toBe(false)
      server.failGroups = false
      await retryButton(w).trigger('click')
      await settle()
      await open(w, 3)
    }
    expect((permission(w, 4).element as HTMLInputElement).checked).toBe(outcome === 'success')
    await w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue('改名')
    expect(submitDisabled(w)).toBe(false)
    await submit(w)
    expect(server.writes.at(-1)!.body).toMatchObject({ name: '改名', permissionIds: outcome === 'success' ? [2, 4] : [2] })
  })

  it('保存中は、別のグループの編集を単一進行により開始できない', async () => {
    const w = await mountPage(page)
    await open(w, 3)
    const release = holdNextWrite()
    await submit(w)
    await closeForm(w)
    await open(w, 1)
    expect(formShown(w)).toBe(false)
    await release()
    await open(w, 1)
    expect(submitDisabled(w)).toBe(false)
  })
})

describe('メンバーの権限グループ割当: 保存中に同じメンバーを開き直す', () => {
  const member = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] }

  it.each((['team', 'organization'] as const).flatMap(scopeType => REOPEN.map(row => ({ ...row, scopeType }))))(
    '$scopeType: 保存 $outcome × 取り直し $refresh', async ({ scopeType, outcome, refresh }) => {
      // グループ 1（範囲外の権限を含む）を付けられるよう、開放中で確かめる。
      server.view = 'OPEN'
      server.assignments = { 42: [] }
      const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
        props: { visible: true, scopeType, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member },
        global: { stubs: primeStubs },
      })
      await settle()
      const submitButton = () => w.find('[data-testid="pg-assign-submit"]')
      await w.find('[data-testid="pg-check-1"]').setValue(true)
      const release = holdNextWrite()
      await submitButton().trigger('click')
      await settle()
      await w.setProps({ visible: false })
      // 親のメンバー一覧はまだ古い（割当なし）。
      await w.setProps({ visible: true, member: { ...member } })
      await settle()
      expect(submitButton().exists()).toBe(false)
      expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)

      if (outcome !== 'success') arrange(outcome)
      server.failGroups = refresh === 'fail'
      await release()

      if (refresh === 'fail') {
        expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
        expect(submitButton().exists()).toBe(false)
        server.failGroups = false
        await w.find('[data-testid="pg-retry"]').trigger('click')
        await settle()
      }
      expect((w.find('[data-testid="pg-check-1"]').element as HTMLInputElement).checked).toBe(outcome === 'success')
      await w.find('[data-testid="pg-check-3"]').setValue(true)
      expect((submitButton().element as HTMLButtonElement).disabled).toBe(false)
      await submitButton().trigger('click')
      await settle()
      expect(server.writes.at(-1)!.body).toEqual({ groupIds: outcome === 'success' ? [1, 3] : [3] })
    })
})

/**
 * 保存中ロックの寿命。作成（保存の開始）→ 保存の完了 → 最新の値の取り直しが成功したら解除する。
 *
 * | 出来事                           | ロック               | 次に開いたときの取り直し |
 * | 成功・古い操作の失敗             | 残る                 | 1 回                     |
 * | 今の操作の失敗                   | 残らない             | なし                     |
 * | 取り直しの失敗                   | 残る（再試行できる） | 再試行で 1 回            |
 * | 取り直しの成功                   | 解除                 | なし                     |
 * | 取り直し中に後続の書き込みが開始 | 解除しない           | 後続の完了を待って再取得 |
 * | 画面離脱                         | 残る                 | 戻った画面で 1 回        |
 */
describe.each(['team', 'organization'] as const)('%s: 割当の保存中ロックの寿命', (scopeType) => {
  const member = () => ({ userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] as { id: number, name: string }[] })
  beforeEach(() => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
  })
  async function mountDialog(target = member()) {
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, scopeType, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: target },
      global: { stubs: primeStubs },
    })
    await settle()
    return w
  }
  type Dialog = Awaited<ReturnType<typeof mountDialog>>
  const submitButton = (w: Dialog) => w.find('[data-testid="pg-assign-submit"]')
  const checked = (w: Dialog, id: number) => (w.find(`[data-testid="pg-check-${id}"]`).element as HTMLInputElement).checked
  async function save(w: Dialog, id: number) {
    await w.find(`[data-testid="pg-check-${id}"]`).setValue(true)
    await submitButton(w).trigger('click')
    await settle()
  }
  /** 閉じて開き直し、増えた GET の回数を返す。 */
  async function reopen(w: Dialog, target = w.props().member) {
    await w.setProps({ visible: false })
    const before = { ...server.gets }
    await w.setProps({ visible: true, member: target })
    await settle()
    return { members: server.gets.members - before.members, groups: server.gets.groups - before.groups }
  }

  it('成功 → 取り直し成功で解除し、以後の開き直しは取り直さない（親の一覧が古いままでも保存した割当を保つ）', async () => {
    const stale = member()
    const w = await mountDialog(stale)
    await save(w, 1)
    expect(await reopen(w)).toEqual({ members: 1, groups: 1 })
    for (let i = 0; i < 2; i++) expect(await reopen(w)).toEqual({ members: 0, groups: 1 })
    expect(checked(w, 1)).toBe(true)
    await save(w, 3)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [1, 3] })
  })

  it('解除後に親が更新した一覧を渡したら、その値を使う', async () => {
    const w = await mountDialog()
    await save(w, 1)
    await reopen(w)
    expect(await reopen(w, { ...member(), permissionGroups: [{ id: 3, name: '3' }] })).toEqual({ members: 0, groups: 1 })
    expect(checked(w, 3)).toBe(true)
    expect(checked(w, 1)).toBe(false)
  })

  it('取り直しに失敗したらロックを残して再試行でき、成功したら解除する', async () => {
    const w = await mountDialog()
    await save(w, 1)
    server.failMembers = true
    expect((await reopen(w)).members).toBe(1)
    expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
    expect(submitButton(w).exists()).toBe(false)
    server.failMembers = false
    const before = server.gets.members
    await w.find('[data-testid="pg-retry"]').trigger('click')
    await settle()
    expect(server.gets.members - before).toBe(1)
    expect(checked(w, 1)).toBe(true)
    expect((await reopen(w)).members).toBe(0)
  })

  it('取り直しで相手が見つからなければ解除せず、次に開いたときも取り直す', async () => {
    const w = await mountDialog()
    await save(w, 1)
    server.assignments = {}
    expect((await reopen(w)).members).toBe(1)
    expect(w.find('[data-testid="pg-current-unknown"]').exists()).toBe(true)
    expect((await reopen(w)).members).toBe(1)
  })

  it('今の操作の失敗はロックを残さない', async () => {
    const w = await mountDialog()
    server.rejectOnce = [500, 'COMMON_999']
    await save(w, 1)
    expect((await reopen(w)).members).toBe(0)
  })

  it('閉じた後に届いた失敗は、次に開いたときに 1 回だけ取り直す', async () => {
    const w = await mountDialog()
    const release = holdNextWrite()
    await save(w, 1)
    await w.setProps({ visible: false })
    server.rejectOnce = [500, 'COMMON_999']
    await release()
    expect((await reopen(w)).members).toBe(1)
    expect((await reopen(w)).members).toBe(0)
  })

  it('取り直し中に後続の書き込みが始まったら解除せず、完了を待って取り直す', async () => {
    const first = await mountDialog()
    const second = await mountDialog()
    await save(first, 1)
    let releaseMembers!: () => void
    server.holdMembers = new Promise<void>((resolve) => { releaseMembers = resolve })
    await reopen(first)
    // 2 つ目の画面も親の一覧の取り直しを受ける（古い割当のままなら、送る直前の照合で止まる）。
    await second.setProps({ member: { ...member(), permissionGroups: [{ id: 1, name: '1' }] } })
    await settle()
    const releaseWrite = holdNextWrite()
    await save(second, 3)
    const before = server.gets.members
    releaseMembers()
    await settle()
    // 後続の保存が終わるまでは、古い割当で保存させない。
    expect(submitButton(first).exists()).toBe(false)
    await releaseWrite()
    expect(server.gets.members - before).toBe(1)
    expect(checked(first, 3)).toBe(true)
    expect((await reopen(first)).members).toBe(0)
  })

  it('保存中に画面を離れても、戻った画面で 1 回取り直して解除する', async () => {
    const left = await mountDialog()
    const release = holdNextWrite()
    await save(left, 1)
    left.unmount()
    await release()
    const before = server.gets.members
    const back = await mountDialog()
    expect(server.gets.members - before).toBe(1)
    expect(checked(back, 1)).toBe(true)
    expect((await reopen(back)).members).toBe(0)
  })
})

describe('グループ編集の保存中ロックの寿命', () => {
  /** 開き直して、増えた一覧 GET の回数を返す。 */
  async function reopen(w: Page, id: number) {
    await closeForm(w)
    const before = server.gets.groups
    await openEdit(w, id)
    return server.gets.groups - before
  }

  it.each(['success', 'rejected'] as const)('%s の後は解除され、開き直しても取り直さない', async (outcome) => {
    const w = await mountPage(TeamPermissionGroupsPage)
    await openEdit(w, 3)
    arrange(outcome)
    await submit(w)
    for (let i = 0; i < 2; i++) expect(await reopen(w, 3)).toBe(0)
  })

  it.each(['failure', 'rejected'] as const)('閉じた後に届いた %s は、次に開いたときに 1 回だけ取り直して解除する', async (outcome) => {
    const w = await mountPage(TeamPermissionGroupsPage)
    await openEdit(w, 3)
    const release = holdNextWrite()
    await submit(w)
    await closeForm(w)
    arrange(outcome)
    await release()
    expect(await reopen(w, 3)).toBe(1)
    expect(await reopen(w, 3)).toBe(0)
  })

  it('保存中に画面を離れても、戻った画面の取得で足り、開いても取り直さない', async () => {
    const left = await mountPage(TeamPermissionGroupsPage)
    await openEdit(left, 3)
    const release = holdNextWrite()
    await submit(left)
    left.unmount()
    await release()
    const back = await mountPage(TeamPermissionGroupsPage)
    expect(await reopen(back, 3)).toBe(0)
    expect((back.find('[data-testid="pf-submit"]').element as HTMLButtonElement).disabled).toBe(false)
  })
})

/** 送ったメンバー一覧 GET の URL。 */
const memberGets = () => boundary.api.mock.calls
  .map(call => call as [string, { method?: string }?])
  .filter(([url, options]) => (options?.method ?? 'GET') === 'GET' && /\/members(\/all)?(\?|$)/.test(url))
  .map(([url]) => url.split('?')[0])

/*
 * 保存待ち中のスコープ切替。取り直しは開始時の文脈（スコープ・対象）だけで行い、切り替わった後は現在の画面を
 * 書き換えず、旧スコープのロックも別スコープの値で解除しない。
 */
describe.each([
  ['team', '/api/v1/teams'],
  ['organization', '/api/v1/organizations'],
] as const)('%s: 割当の保存待ち中にスコープを切り替える', (scopeType, base) => {
  const member = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] }
  const path = (slug: string) => `${base}/${slug}/members`

  it.each(['保存の完了待ち', '割当の取り直し中'] as const)('%s に切り替える', async (phase) => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, scopeType, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: { ...member } },
      global: { stubs: primeStubs },
    })
    await settle()
    const show = async (props: Record<string, unknown>) => {
      await w.setProps(props)
      await settle()
    }
    const checked = (id: number) => (w.find(`[data-testid="pg-check-${id}"]`).element as HTMLInputElement).checked
    await w.find('[data-testid="pg-check-1"]').setValue(true)
    const releaseWrite = holdNextWrite()
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    await show({ visible: false })
    let releaseMembers = () => {}
    if (phase === '割当の取り直し中') server.holdMembers = new Promise<void>((resolve) => { releaseMembers = resolve })
    await show({ visible: true })
    if (phase === '割当の取り直し中') await releaseWrite()
    boundary.api.mockClear()
    await show({ teamSlug: 'team-2', scopeId: 8 })
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    if (phase === '割当の取り直し中') releaseMembers()
    else await releaseWrite()
    await settle()
    // 旧スコープの操作は、切替後のスコープで取り直さず、今の選択も書き換えない。
    expect(memberGets()).toEqual([])
    expect(checked(3)).toBe(true)
    expect(checked(1)).toBe(false)
    // 旧スコープのロックは残っていて、旧スコープの値で 1 回だけ取り直して解除する。
    await show({ visible: false })
    await show({ visible: true, teamSlug: 'team-1', scopeId: 7 })
    expect(memberGets()).toEqual([path('team-1')])
    expect(checked(1)).toBe(true)
    boundary.api.mockClear()
    await show({ visible: false })
    await show({ visible: true })
    expect(memberGets()).toEqual([])
    expect(checked(1)).toBe(true)
  })
})

describe('管理の画面: 保存待ち中のスコープ切替と、他のダイアログの入力', () => {
  type Vm = AdminVm & { deleteGroup: (g: { id: number, name: string }) => Promise<void> }
  async function mountAdmin() {
    useTeamStore().myTeams = [{ id: 7, role: 'ADMIN' }, { id: 8, role: 'ADMIN' }] as never
    const w = await mountPage(AdminPermissionGroupsPage)
    return { w, vm: w.vm as unknown as Vm }
  }
  async function edit(vm: Vm, id: number) {
    vm.openEdit({ id })
    await settle()
  }
  async function switchScope(teamId: number) {
    useScopeStore().setTeamScope(teamId, `チーム${teamId}`)
    await settle()
  }

  it.each(['success', 'failure', 'rejected'] as const)(
    '保存待ち中のスコープ切替 × %s: 切替先を取り直さず、戻った後は余計な GET を出さない', async (outcome) => {
      const { w, vm } = await mountAdmin()
      await edit(vm, 3)
      const release = holdNextWrite()
      await submit(w)
      await switchScope(8)
      // 切替先でも、単一進行により開始できない。
      await edit(vm, 1)
      expect(formShown(w)).toBe(false)
      const before = server.gets.groups
      if (outcome !== 'success') arrange(outcome)
      await release()
      // 旧スコープの応答で、切替先の一覧は取り直さない。
      expect(server.gets.groups - before).toBe(0)
      await switchScope(7)
      const back = server.gets.groups
      await edit(vm, 3)
      await closeForm(w)
      await edit(vm, 3)
      // 成功・拒否・失敗のどれも、戻った画面の取得（保存の完了より後）で足りる。
      expect(server.gets.groups - back).toBe(0)
      expect((w.find('[data-testid="pf-submit"]').element as HTMLButtonElement).disabled).toBe(false)
    })

  it.each(['編集の保存', '複製', '削除'] as const)(
    '%s の応答待ちは、割当を単一進行により開始できず、応答の後に始められる', async (operation) => {
      vi.stubGlobal('confirm', () => true)
      const { w, vm } = await mountAdmin()
      const release = holdNextWrite()
      if (operation === '編集の保存') {
        await edit(vm, 3)
        await submit(w)
        await closeForm(w)
      }
      else if (operation === '複製') void vm.duplicateGroup({ id: 3 })
      else void vm.deleteGroup({ id: 3, name: '予定' })
      await settle()
      vm.openAssign({ id: 1 })
      await settle()
      expect(vm.showAssignDialog).toBe(false)
      const before = server.gets.groups
      await release()
      expect(server.gets.groups - before).toBe(1)
      vm.openAssign({ id: 1 })
      await settle()
      expect(vm.showAssignDialog).toBe(true)
    })
})

/*
 * 割当の取り直しは、親の一覧で対象が載っていたページだけを 1 回取る（全ページを順に取らない。
 * BE はページごとに所属を全件走査するため）。
 */
describe.each([
  ['team', '/api/v1/teams/team-1/members'],
  ['organization', '/api/v1/organizations/team-1/members'],
] as const)('%s: 割当の取り直しは対象が載っていたページだけ', (scopeType, path) => {
  /** メンバー一覧 GET の URL（ページ指定つき）。 */
  const urls = () => boundary.api.mock.calls
    .map(call => call[0] as string)
    .filter(url => /\/members(\/all)?(\?|$)/.test(url))

  it.each([['対象がある', true], ['対象がもう無い', false]] as const)('%s', async (_, found) => {
    server.view = 'OPEN'
    server.assignments = { 42: [] }
    server.memberTotalPages = 5
    const member = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [], listPage: { page: 2, size: 10 } }
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, scopeType, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member },
      global: { stubs: primeStubs },
    })
    await settle()
    await w.find('[data-testid="pg-check-1"]').setValue(true)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    await w.setProps({ visible: false })
    if (!found) server.assignments = {}
    boundary.api.mockClear()
    await w.setProps({ visible: true })
    await settle()
    expect(urls()).toEqual([`${path}?page=2&size=10`])
    expect(w.find('[data-testid="pg-current-unknown"]').exists()).toBe(!found)
  })
})

/*
 * 画面を離れて保存の完了前に戻る。古い画面は取り直せないので、同じスコープの一覧へ書き込みの完了を知らせる。
 */
describe.each([
  ['チーム', TeamPermissionGroupsPage],
  ['組織', OrgPermissionGroupsPage],
  ['管理', AdminPermissionGroupsPage],
] as const)('%sの画面: 離脱 → 完了前に再訪 → 完了', (label, page) => {
  async function open(w: Page, id: number) {
    if (label !== '管理') return openEdit(w, id)
    ;(w.vm as unknown as { openEdit: (g: { id: number }) => void }).openEdit({ id })
    await settle()
  }
  /** 保存を保留して画面を離れる。 */
  async function saveAndLeave(operation: 'create' | 'update') {
    const w = await mountPage(page)
    if (operation === 'update') await open(w, 3)
    else {
      await w.find('[data-testid="permission-group-create"]').trigger('click')
      await settle()
      await w.find('[data-testid="pf-perm-2"]').setValue(true)
    }
    await w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue('離脱後に反映')
    const release = holdNextWrite()
    await submit(w)
    w.unmount()
    return release
  }

  it.each(['create', 'update'] as const)('%s: 戻った画面は 1 回だけ取り直して表示する', async (operation) => {
    const release = await saveAndLeave(operation)
    const back = await mountPage(page)
    expect(back.text()).not.toContain('離脱後に反映')
    const before = server.gets.groups
    await release()
    expect(server.gets.groups - before).toBe(1)
    expect(back.text()).toContain('離脱後に反映')
  })

  it.each(['create', 'update'] as const)('%s: 戻った画面の初回 GET が完了前の応答を後から返しても、古い一覧にしない', async (operation) => {
    const release = await saveAndLeave(operation)
    let releaseList!: () => void
    server.holdGroups = new Promise<void>((resolve) => { releaseList = resolve })
    const back = await mountPage(page)
    const before = server.gets.groups
    await release()
    releaseList()
    await settle()
    expect(server.gets.groups - before).toBe(1)
    expect(back.text()).toContain('離脱後に反映')
  })

  it('戻った画面で入力中なら、閉じた後に取り直す', async () => {
    const release = await saveAndLeave('create')
    const back = await mountPage(page)
    await open(back, 1)
    await back.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue('入力中')
    const before = server.gets.groups
    await release()
    expect(server.gets.groups - before).toBe(0)
    expect(nameValue(back)).toBe('入力中')
    await closeForm(back)
    expect(server.gets.groups - before).toBe(1)
    expect(back.text()).toContain('離脱後に反映')
  })

  it('完了した後に戻れば、初回の取得で足りる', async () => {
    const release = await saveAndLeave('create')
    await release()
    const before = server.gets.groups
    const back = await mountPage(page)
    expect(server.gets.groups - before).toBe(1)
    expect(back.text()).toContain('離脱後に反映')
  })
})

describe('メンバーの権限グループ割当: 保存の応答が遅れて届く', () => {
  const member = (userId: number) => ({ userId, displayName: `利用者${userId}`, roleName: 'MEMBER', permissionGroups: [] })
  async function mountDialog() {
    server.assignments = { 42: [] }
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: member(42) },
      global: { stubs: primeStubs },
    })
    await settle()
    return w
  }
  type Dialog = Awaited<ReturnType<typeof mountDialog>>
  const checkbox = (w: Dialog) => w.find('[data-testid="pg-check-3"]')
  const isChecked = (w: Dialog) => (checkbox(w).element as HTMLInputElement).checked
  async function save(w: Dialog) {
    await checkbox(w).setValue(true)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
  }

  it.each(TABLE)('$interrupt × $outcome', async (row) => {
    const w = await mountDialog()
    const release = holdNextWrite()
    await save(w)
    if (row.interrupt !== 'none') await w.setProps({ visible: false })
    if (row.interrupt === 'switch') {
      await w.setProps({ visible: true, member: member(43) })
      await settle()
      await checkbox(w).setValue(true)
    }
    const before = server.gets.groups
    arrange(row.outcome)
    await release()

    // 割当の成功は一覧を取り直さない。閉じた後は開閉が変わっても取り直すものが無い。
    // 結果が分からない失敗を別の相手へ切り替えた後に受けても、今の入力は取り直さない（元の相手は次に開くときに取り直す）。
    const gets = row.outcome === 'success' || row.outcome === 'unknown' || row.interrupt === 'cancel' ? 0 : row.gets
    expect(server.gets.groups - before).toBe(gets)
    expect(boundary.warn).toHaveBeenCalledTimes(row.warns)
    expect(boundary.error).toHaveBeenCalledTimes(row.errors)
    expect(w.emitted('assigned')?.length ?? 0).toBe(row.outcome === 'success' ? 1 : 0)
    if (row.interrupt === 'switch') {
      expect(isChecked(w)).toBe(row.keepsInput)
      expect(w.find('[data-testid="pg-assign-error"]').exists()).toBe(false)
      expect(w.emitted('update:visible')).toBeUndefined()
    }
  })
})

interface AdminVm {
  showAssignDialog: boolean
  showForm: boolean
  assignUserId: number | null
  saving: boolean
  openAssign: (g: { id: number }) => void
  openEdit: (g: { id: number }) => void
  assignToUser: () => Promise<void>
  duplicateGroup: (g: { id: number }) => Promise<void>
}

describe('管理の画面: 割当と複製の応答が遅れて届く', () => {
  it.each(TABLE.filter(row => row.interrupt === 'switch'))('割当: $interrupt × $outcome: 単一進行により開始できない', async (row) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    const release = holdNextWrite()
    void vm.assignToUser()
    await settle()
    vm.showAssignDialog = false
    await settle()
    vm.openAssign({ id: 1 })
    await settle()
    expect(vm.showAssignDialog).toBe(false)
    const before = server.gets.groups
    arrange(row.outcome)
    await release()
    expect(server.gets.groups - before).toBe(['success', 'closureChanged', 'unknown'].includes(row.outcome) ? 1 : 0)
    expect(boundary.error).toHaveBeenCalledTimes(1 - Number(row.outcome === 'success'))
    expect(boundary.api.mock.calls.filter(call => ((call[1] as { method?: string } | undefined)?.method ?? 'GET') !== 'GET')).toHaveLength(1)
  })

  it.each(TABLE.filter(row => row.interrupt === 'cancel'))('割当: $interrupt × $outcome', async (row) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    const release = holdNextWrite()
    void vm.assignToUser()
    await settle()
    vm.showAssignDialog = false
    await settle()
    const before = server.gets.groups
    arrange(row.outcome)
    await release()

    // 閉じた後の成功は、割り当て人数を反映するために 1 回取り直す（別のグループを開いている間は閉じた後）。
    const gets = row.outcome === 'closureChanged' || row.outcome === 'unknown' || (row.outcome === 'success' && row.interrupt === 'cancel') ? 1 : 0
    expect(server.gets.groups - before).toBe(gets)
    expect(boundary.warn).not.toHaveBeenCalled()
    expect(boundary.error).toHaveBeenCalledTimes(row.errors)
    expect(vm.saving).toBe(false)
  })

  it.each([
    ['success', 1, 0],
    ['rejected', 1, 1],
  ] as const)('複製の応答待ちは編集を単一進行により開始できない（%s）', async (outcome, gets, warns) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    const release = holdNextWrite()
    void vm.duplicateGroup({ id: 3 })
    await settle()
    vm.openEdit({ id: 1 })
    await settle()
    expect(formShown(w)).toBe(false)
    const before = server.gets.groups
    arrange(outcome)
    await release()
    expect(server.gets.groups - before).toBe(gets)
    // 入力を開いていないので、拒否は「開閉が変わった」の案内になる。
    expect(boundary.warn).toHaveBeenCalledTimes(warns)
    expect(boundary.error).not.toHaveBeenCalled()
  })

  it.each([
    ['rejected', 1],
    ['closureChanged', 1],
    ['flagsFailed', 1],
  ] as const)('割当を開いたまま %s: 一覧 GET は %i 回で割当を閉じる', async (outcome, gets) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const vm = w.vm as unknown as AdminVm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    const release = holdNextWrite()
    void vm.assignToUser()
    await settle()
    const before = server.gets.groups
    arrange(outcome)
    await release()
    expect(server.gets.groups - before).toBe(gets)
    expect(boundary.warn).toHaveBeenCalledTimes(1)
    expect(vm.showAssignDialog).toBe(false)
  })
})
