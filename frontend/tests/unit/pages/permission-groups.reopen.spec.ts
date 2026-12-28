/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 実際の親（メンバー一覧・権限グループ画面）と子ダイアログを一緒にマウントし、
 * 一覧を取り直した後に開き直すと新しい値で保存することを確かめる（props の更新順は Vue に任せる）。
 *
 * 開いている間に親が渡すメンバーの割当が変わったときの扱い:
 * | 利用者の操作 | 割当の中身 | 扱い                                     |
 * | 未操作       | 変わった   | 新しい割当で初期化し直す                 |
 * | 操作済み     | 変わった   | 入力は残して保存を止め、読み込み直しを促す |
 * | どちらでも   | 同じ       | 何もしない                               |
 */
import { computed, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamMembersPage from '~/pages/teams/[slug]/members.vue'
import OrgMembersPage from '~/pages/organizations/[slug]/members.vue'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import MemberTable from '~/components/MemberTable.vue'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import TeamPermissionGroupFormDialog from '~/components/team/TeamPermissionGroupFormDialog.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import Paginator from 'primevue/paginator'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
/** シェルが権限を取り直している間。 */
const permissionsLoading = ref(false)
/** シェルの権限グループの操作可否。 */
const canManage = ref(true)
/** 通知(警告)。 */
const warned = vi.hoisted(() => vi.fn())
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: warned, info: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' }, query: {}, path: '/teams/team-1/members' }))
vi.mock('~/composables/useMemberProfileApi', () => ({
  useMemberProfileApi: () => ({ listPages: vi.fn().mockResolvedValue({ data: [], meta: { totalPages: 0 } }) }),
}))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    team: computed(() => ({ numericId: 77 })),
    isAdmin: computed(() => false),
    isAdminOrDeputy: computed(() => true),
    displayName: computed(() => 'チームA'),
    refresh: vi.fn(),
    canViewPermissionGroups: computed(() => true),
    canManagePermissionGroups: computed(() => canManage.value),
    canGrantAdminOnlyPermissions: computed(() => true),
    permissionsLoading: computed(() => permissionsLoading.value),
  }),
}))
vi.mock('~/composables/useOrgShellContext', () => ({
  useOrgShellContext: () => ({
    org: computed(() => ({ numericId: 88 })),
    isAdmin: computed(() => canManage.value),
    isAdminOrDeputy: computed(() => true),
    displayName: computed(() => '組織A'),
    refresh: vi.fn(),
    canViewPermissionGroups: computed(() => true),
    adminLens: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    permissionsLoading: computed(() => permissionsLoading.value),
  }),
}))

const { Dialog, Checkbox, Button, Message, InputText, Select } = primeStubs
const stubs = { Dialog, Checkbox, Button, Message, InputText, Select, TransferOwnershipPanel: true, NuxtPage: true, PageHeader: true }

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}

beforeEach(() => {
  server.reset()
  resetViewWriteLocks()
  permissionsLoading.value = false
  canManage.value = true
  warned.mockReset()
  useScopeNotFound().reset()
  server.view = 'OPEN'
  server.assignments = { 42: [] }
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

describe.each([
  ['チーム', TeamMembersPage],
  ['組織', OrgMembersPage],
] as const)('%sのメンバー一覧とその権限グループダイアログ', (_, page) => {
  async function mountPage() {
    const w = await mountSuspended(page, { global: { stubs } })
    await settle()
    return w
  }
  type Page = Awaited<ReturnType<typeof mountPage>>
  const dialog = (w: Page) => w.findComponent(TeamMemberPermissionGroupsDialog)
  async function open(w: Page) {
    await w.find('[data-testid="member-permission-groups-42"]').trigger('click')
    await settle()
  }
  async function close(w: Page) {
    dialog(w).vm.$emit('update:visible', false)
    await settle()
  }
  async function refreshTable(w: Page) {
    await (w.findComponent(MemberTable).vm as unknown as { refresh: () => Promise<void> }).refresh()
    await settle()
  }
  const checkbox = (w: Page, id: number) => w.find(`[data-testid="pg-check-${id}"]`)
  const checked = (w: Page, id: number) => (checkbox(w, id).element as HTMLInputElement).checked
  const submit = (w: Page) => w.find('[data-testid="pg-assign-submit"]')
  async function save(w: Page) {
    await submit(w).trigger('click')
    await settle()
  }


  it.each([true, false])('開いている間に閉鎖へ切り替わったら、付けようとしていた範囲外を含むグループの選択は外す(名前が隠れる: %s)', async (namesHidden) => {
    server.namesHidden = namesHidden
    server.assignments = { 42: [2] }
    const w = await mountPage()
    await open(w)
    await checkbox(w, 1).setValue(true)
    await checkbox(w, 3).setValue(true)
    server.view = 'CLOSED'
    useFeatureFlagStore().closureState = 'closed'
    await settle()
    // 付いている分(2)と範囲内だけのグループ(3)の選択は残る。
    expect([checked(w, 1), checked(w, 2), checked(w, 3)]).toEqual([false, true, true])
    await save(w)
    expect(server.writes.map(write => write.body)).toEqual([{ groupIds: [2, 3] }])
  })

  const rowButton = (w: Page) => w.find('[data-testid="member-permission-groups-42"]')
  const paginator = (w: Page) => w.findComponent(Paginator)
  async function changePage(w: Page, pageNumber: number, rows: number) {
    paginator(w).vm.$emit('page', { page: pageNumber, rows, first: pageNumber * rows })
    await settle()
  }
  async function retryList(w: Page) {
    await w.find('[data-testid="member-list-retry"]').trigger('click')
    await settle()
  }
  const lastMembersUrl = () => boundary.api.mock.calls.map(call => String(call[0])).filter(url => /\/members\?/.test(url)).at(-1)

  it.each([403, 404])('取り直しが %i なら、前の行と操作ボタンを出さず「見つかりません」にする', async (status) => {
    const w = await mountPage()
    expect(rowButton(w).exists()).toBe(true)
    server.failMembers = true
    server.membersFailure = status
    await refreshTable(w)
    expect(rowButton(w).exists()).toBe(false)
    expect(w.text()).not.toContain('利用者42')
    expect(useScopeNotFound().notFound.value).toBe(true)
  })

  it.each([403, 404])('ページ移動が %i でも、前の行を残さない', async (status) => {
    server.memberTotal = 60
    const w = await mountPage()
    server.failMembers = true
    server.membersFailure = status
    await changePage(w, 1, 20)
    expect(rowButton(w).exists()).toBe(false)
    expect(useScopeNotFound().notFound.value).toBe(true)
  })

  it.each([0, 500, 503])('ページ移動の失敗(%i)は、表示条件を行を取ったページへ戻し、再試行で移動する', async (status) => {
    server.memberTotal = 60
    const w = await mountPage()
    server.failMembers = true
    server.membersFailure = status
    await changePage(w, 1, 20)
    expect(lastMembersUrl()).toContain('page=1&size=20')
    expect(paginator(w).props('first')).toBe(0)
    expect(paginator(w).find('.p-paginator-page-selected').text()).toBe('1')
    expect(rowButton(w).exists()).toBe(true)
    expect(w.find('[data-testid="member-list-load-error"]').exists()).toBe(true)
    expect(useScopeNotFound().notFound.value).toBe(false)
    server.failMembers = false
    await retryList(w)
    expect(lastMembersUrl()).toContain('page=1&size=20')
    expect(paginator(w).props('first')).toBe(20)
    expect(paginator(w).find('.p-paginator-page-selected').text()).toBe('2')
    expect(rowButton(w).exists()).toBe(true)
    expect(w.find('[data-testid="member-list-load-error"]').exists()).toBe(false)
  })

  it.each([0, 500])('表示件数の変更の失敗(%i)は、件数を行を取った条件へ戻し、再試行で切り替える', async (status) => {
    server.memberTotal = 60
    const w = await mountPage()
    server.failMembers = true
    server.membersFailure = status
    await changePage(w, 0, 50)
    expect(lastMembersUrl()).toContain('page=0&size=50')
    expect(paginator(w).props('rows')).toBe(20)
    expect(rowButton(w).exists()).toBe(true)
    server.failMembers = false
    await retryList(w)
    expect(lastMembersUrl()).toContain('page=0&size=50')
    expect(paginator(w).props('rows')).toBe(50)
    expect(rowButton(w).exists()).toBe(true)
  })

  it('ページ移動の応答待ちの間は、前のページの行を操作させない', async () => {
    server.memberTotal = 60
    const w = await mountPage()
    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    await changePage(w, 1, 20)
    expect(rowButton(w).exists()).toBe(false)
    release()
    await settle()
    expect(rowButton(w).exists()).toBe(true)
  })

  const el = (w: Page, testid: string) => w.find(`[data-testid="${testid}"]`)
  const disabled = (w: Page, testid: string) => (el(w, testid).element as HTMLButtonElement).disabled
  const roleDisabled = (w: Page, userId: number) => disabled(w, `member-role-select-${userId}`)
  const writesTo = (suffix: string) => server.writes.filter(write => write.url.endsWith(suffix))
  async function changeRole(w: Page, userId: number, roleId: number) {
    await (w.findComponent(MemberTable).vm as unknown as { changeRole: (u: number, r: number) => Promise<void> }).changeRole(userId, roleId)
    await settle()
  }
  function expectAllLocked(w: Page) {
    for (const userId of [42, 43]) {
      expect(disabled(w, `member-remove-${userId}`)).toBe(true)
      expect(disabled(w, `member-permission-groups-${userId}`)).toBe(true)
      expect(roleDisabled(w, userId)).toBe(true)
    }
    expect(el(w, 'member-list-load-error').text()).toContain(useNuxtApp().$i18n.t('member.staleList'))
  }
  async function expectRecovered(w: Page) {
    server.failMembers = false
    await retryList(w)
    for (const userId of [42, 43]) {
      expect(disabled(w, `member-remove-${userId}`)).toBe(false)
      expect(disabled(w, `member-permission-groups-${userId}`)).toBe(false)
      expect(roleDisabled(w, userId)).toBe(false)
    }
    expect(el(w, 'member-list-load-error').exists()).toBe(false)
  }

  it('ロール変更の成功後に一覧の取り直しが失敗したら、古い行を操作させず、再試行で回復する', async () => {
    server.assignments = { 42: [], 43: [] }
    const w = await mountPage()
    server.failMembersAfterWrite = true
    server.membersFailure = 503
    await changeRole(w, 42, 3)
    expect(writesTo('/members/42/role')).toHaveLength(1)
    expectAllLocked(w)
    // 古い行の操作は、呼ばれても送らない。
    await changeRole(w, 42, 4)
    await changeRole(w, 43, 3)
    expect(server.writes).toHaveLength(1)
    await expectRecovered(w)
    await changeRole(w, 42, 4)
    expect(writesTo('/members/42/role')).toHaveLength(2)
  })

  it('除名の成功後に一覧の取り直しが失敗したら、除名した行を操作させない', async () => {
    server.assignments = { 42: [], 43: [] }
    vi.stubGlobal('confirm', vi.fn(() => true))
    const w = await mountPage()
    server.failMembersAfterWrite = true
    server.membersFailure = 0
    await el(w, 'member-remove-42').trigger('click')
    await settle()
    expect(writesTo('/members/42')).toHaveLength(1)
    expectAllLocked(w)
    await el(w, 'member-remove-42').trigger('click')
    await settle()
    expect(writesTo('/members/42')).toHaveLength(1)
    await expectRecovered(w)
    vi.unstubAllGlobals()
  })

  it('割当の保存の成功後に一覧の取り直しが失敗したら、古い行を操作させない', async () => {
    server.assignments = { 42: [], 43: [] }
    const w = await mountPage()
    await open(w)
    await checkbox(w, 3).setValue(true)
    server.failMembersAfterWrite = true
    await save(w)
    expectAllLocked(w)
    await expectRecovered(w)
  })

  it('書き込みの結果が分からない失敗では、取り直せるまで古い行を操作させない', async () => {
    server.assignments = { 42: [], 43: [] }
    const w = await mountPage()
    server.rejectOnce = [503, 'COMMON_999']
    server.failMembersAfterWrite = true
    await changeRole(w, 42, 3)
    expectAllLocked(w)
    await expectRecovered(w)
  })

  it.each(['AUTH_SESSION_CHANGED', 'token_refresh_failed', 'not_authenticated', 'unexpected'])('取り直しが %s なら、前の行を保たない', async (message) => {
    const w = await mountPage()
    server.failMembers = true
    server.membersFailure = message
    await refreshTable(w)
    expect(rowButton(w).exists()).toBe(false)
  })

  it.each<number | string>([0, 408, 429, 500, 'token_refresh_transient'])('取り直しが一時的な失敗(%s)なら、前の行を保つ', async (status) => {
    const w = await mountPage()
    server.failMembers = true
    server.membersFailure = status
    await refreshTable(w)
    expect(rowButton(w).exists()).toBe(true)
    expect(disabled(w, 'member-permission-groups-42')).toBe(false)
  })

  describe('割当ダイアログの取得が 403/404 なら、共通の「見つかりません」にする', () => {
    const notFound = () => useScopeNotFound().notFound.value

    it.each([403, 404])('開くときの権限グループの取得(%i)', async (status) => {
      const w = await mountPage()
      server.failGroups = true
      server.groupsFailure = status
      await open(w)
      expect(notFound()).toBe(true)
    })

    it.each([403, 404])('開閉が変わったときの取り直し(%i)', async (status) => {
      const w = await mountPage()
      await open(w)
      server.view = 'CLOSED'
      server.failGroups = true
      server.groupsFailure = status
      useFeatureFlagStore().closureState = 'closed'
      await settle()
      expect(notFound()).toBe(true)
    })

    it.each([403, 404])('対象の行の取り直し(%i)', async (status) => {
      // 開くときに対象の行も取り直す(グループの対象ロールと合わない)。
      server.stored[0]!.targetRole = 'DEPUTY_ADMIN'
      const w = await mountPage()
      server.failMembers = true
      server.membersFailure = status
      await open(w)
      expect(notFound()).toBe(true)
    })

    it.each([403, 404])('送る直前の照合(%i)', async (status) => {
      const w = await mountPage()
      await open(w)
      await checkbox(w, 3).setValue(true)
      server.failGroups = true
      server.groupsFailure = status
      await save(w)
      expect(server.writes).toHaveLength(0)
      expect(notFound()).toBe(true)
    })

    it('一時的な失敗(503)は「見つかりません」にしない', async () => {
      const w = await mountPage()
      server.failGroups = true
      server.groupsFailure = 503
      await open(w)
      expect(notFound()).toBe(false)
    })
  })

  describe('割当の保存の結果が分からないとき', () => {
    it.each<number | string>([503, 0, 408, 'unexpected'])('反映後に失敗(%s)したら親の一覧を取り直し、開き直しで新しい割当を出す', async (status) => {
      const w = await mountPage()
      await open(w)
      await checkbox(w, 3).setValue(true)
      const before = server.gets.members
      server.applyThenFail = status
      await save(w)
      expect(server.gets.members).toBeGreaterThan(before)
      await close(w)
      await open(w)
      expect(checked(w, 3)).toBe(true)
    })

    it('取り直せるまで行を操作させず、再割当もできない', async () => {
      const w = await mountPage()
      await open(w)
      await checkbox(w, 3).setValue(true)
      server.failMembersAfterWrite = true
      server.applyThenFail = 503
      await save(w)
      expect(server.writes).toHaveLength(1)
      if (submit(w).exists()) await save(w)
      expect(server.writes).toHaveLength(1)
      await close(w)
      expect(disabled(w, 'member-permission-groups-42')).toBe(true)
      server.failMembers = false
      await retryList(w)
      await open(w)
      expect(checked(w, 3)).toBe(true)
    })

    it('確定した拒否(400)は、行を古い扱いにしない', async () => {
      const w = await mountPage()
      await open(w)
      await checkbox(w, 3).setValue(true)
      server.failMembersAfterWrite = true
      server.rejectOnce = [400, 'COMMON_001']
      await save(w)
      await close(w)
      expect(disabled(w, 'member-permission-groups-42')).toBe(false)
    })
  })

  describe('1 人のメンバーへの書き込みは同時に 1 つ', () => {
    async function standalone() {
      const dialogOnly = await mountSuspended(TeamMemberPermissionGroupsDialog, {
        props: {
          visible: true, canGrantAdminOnly: true, teamSlug: 'team-1',
          ...(page === TeamMembersPage ? { scopeType: 'team' as const, scopeId: 77 } : { scopeType: 'organization' as const, scopeId: 88 }),
          member: { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] },
        },
        global: { stubs },
      })
      await settle()
      await dialogOnly.find('[data-testid="pg-check-3"]').setValue(true)
      return dialogOnly
    }
    const assignments = () => server.writes.filter(write => write.url.endsWith('/members/42/permission-groups'))

    it.each(['role', 'remove'] as const)('%s の応答待ちの間は、割当を開けず保存もできない', async (kind) => {
      vi.stubGlobal('confirm', vi.fn(() => true))
      const w = await mountPage()
      let release!: () => void
      server.holdWrite = new Promise<void>((resolve) => { release = resolve })
      // 応答を保留するので、完了は待たない。
      if (kind === 'role') void (w.findComponent(MemberTable).vm as unknown as { changeRole: (u: number, r: number) => Promise<void> }).changeRole(42, 3)
      else await el(w, 'member-remove-42').trigger('click')
      await settle()
      expect(disabled(w, 'member-permission-groups-42')).toBe(true)
      expect(disabled(w, 'member-remove-42')).toBe(true)
      expect(roleDisabled(w, 42)).toBe(true)
      const other = await standalone()
      const button = other.find('[data-testid="pg-assign-submit"]')
      expect((button.element as HTMLButtonElement).disabled).toBe(true)
      await button.trigger('click')
      await settle()
      expect(assignments()).toHaveLength(0)
      release()
      await settle()
      expect(disabled(w, 'member-permission-groups-42')).toBe(false)
      other.unmount()
      vi.unstubAllGlobals()
    })

    it('割当の保存の応答待ちの間は、同じメンバーのロール変更・除名を始めない', async () => {
      vi.stubGlobal('confirm', vi.fn(() => true))
      server.assignments = { 42: [], 43: [] }
      const w = await mountPage()
      await open(w)
      await checkbox(w, 3).setValue(true)
      let release!: () => void
      server.holdWrite = new Promise<void>((resolve) => { release = resolve })
      await save(w)
      expect(disabled(w, 'member-remove-42')).toBe(true)
      expect(roleDisabled(w, 42)).toBe(true)
      expect(disabled(w, 'member-remove-43')).toBe(false)
      await changeRole(w, 42, 3)
      await el(w, 'member-remove-42').trigger('click')
      await settle()
      release()
      await settle()
      expect(server.writes).toHaveLength(1)
      expect(disabled(w, 'member-remove-42')).toBe(false)
      vi.unstubAllGlobals()
    })
  })

  it('ロックを解く取得が表の行と違っても、表の取り直しは 1 回', async () => {
    const w = await mountPage()
    // 表を出した後に、同じメンバーの割当を別の場所で保存する(ロックは残る)。
    const other = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: {
        visible: true, canGrantAdminOnly: true, teamSlug: 'team-1',
        ...(page === TeamMembersPage ? { scopeType: 'team' as const, scopeId: 77 } : { scopeType: 'organization' as const, scopeId: 88 }),
        member: { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] },
      },
      global: { stubs },
    })
    await settle()
    await other.find('[data-testid="pg-check-3"]').setValue(true)
    await other.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    other.unmount()
    // 保存の通知で表は取り直される。その後に別の操作者が割当を足して、表を古くする。
    server.assignments = { 42: [1, 3] }
    const before = server.gets.members
    // ロックを解く取得より後の GET(表の取り直し)は、応答を遅らせる。
    let release!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    let reads = 0
    boundary.api.mockImplementation(async (url: string, o) => {
      const response = server.api(url, o)
      if (/\/members\?/.test(url) && (o?.method ?? 'GET') === 'GET' && ++reads >= 2) await gate
      return response
    })
    await open(w)
    release()
    await settle()
    expect(checked(w, 3)).toBe(true)
    // ロックを解く取得と、表の取り直し。
    expect(server.gets.members - before).toBe(2)
    expect(dialog(w).emitted('reloadTarget')).toHaveLength(1)
  })

  it('開いている間に操作できなくなったら、理由を知らせて閉じる', async () => {
    const w = await mountPage()
    await open(w)
    canManage.value = false
    await settle()
    expect(dialog(w).exists()).toBe(false)
    expect(warned.mock.calls).toEqual([[useNuxtApp().$i18n.t('teamAffiliations.group_form.closed_not_editable')]])
  })

  it('単一進行: 保存中は閉じられず、ほかのメンバーの割当を開けない', async () => {
    server.assignments = { 42: [], 43: [] }
    const w = await mountPage()
    await open(w)
    await checkbox(w, 3).setValue(true)
    let release!: () => void
    server.holdWrite = new Promise<void>((resolve) => { release = resolve })
    await save(w)
    const disabled = (testid: string) => (w.find(`[data-testid="${testid}"]`).element as HTMLButtonElement).disabled
    expect(disabled('pg-assign-cancel')).toBe(true)
    w.findAllComponents(primeStubs.Dialog).find(d => d.props('visible'))!.vm.$emit('update:visible', false)
    await settle()
    expect(submit(w).exists()).toBe(true)
    expect(disabled('member-permission-groups-43')).toBe(true)
    release()
    await settle()
    expect(submit(w).exists()).toBe(false)
    expect(disabled('member-permission-groups-43')).toBe(false)
  })

  it('保存中は割当の入力欄を変更できず、監視対象が変わっても完了までは閉じられない', async () => {
    const w = await mountPage()
    await open(w)
    await checkbox(w, 3).setValue(true)
    let release!: () => void
    server.holdWrite = new Promise<void>((resolve) => { release = resolve })
    await save(w)
    const inputs = () => dialog(w).findAll('input').map(input => (input.element as HTMLInputElement).disabled)
    const cancel = () => w.find('[data-testid="pg-assign-cancel"]').element as HTMLButtonElement
    expect(inputs().length).toBeGreaterThan(1)
    expect(inputs()).not.toContain(false)
    // 利用者は変えられないが、監視が走っても閉じられるようにはしない。
    Object.assign(dialog(w).vm.$.props, { scopeId: 999 })
    await settle()
    expect(cancel().disabled).toBe(true)
    release()
    await settle()
    expect(cancel().disabled).toBe(false)
  })

  it('照合中に対象の行が親の一覧から消えたら、割当を送らない', async () => {
    const w = await mountPage()
    await open(w)
    await checkbox(w, 3).setValue(true)
    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    await save(w)
    server.assignments = {}
    await refreshTable(w)
    expect(w.find('[data-testid="pg-target-missing"]').exists()).toBe(true)
    release()
    await settle()
    expect(server.writes).toHaveLength(0)
  })

  it('一覧を取り直した後に同じメンバーを開き直すと、新しい割当を含めて保存する', async () => {
    const w = await mountPage()
    await open(w)
    await close(w)
    server.assignments = { 42: [1] }
    await refreshTable(w)
    await open(w)
    expect(checked(w, 1)).toBe(true)
    await checkbox(w, 3).setValue(true)
    await save(w)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [1, 3] })
  })

  it('保存してロックを解除した後の一覧の取り直しも、開き直しに反映する', async () => {
    const w = await mountPage()
    await open(w)
    await checkbox(w, 1).setValue(true)
    await save(w)
    await open(w)
    await close(w)
    server.assignments = { 42: [1, 2] }
    await refreshTable(w)
    await open(w)
    await checkbox(w, 3).setValue(true)
    await save(w)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [1, 2, 3] })
  })

  /** 開いている間に、親が同じメンバーの新しい値を渡す。 */
  async function replaceMember(w: Page, ids: number[]) {
    server.assignments = { 42: ids }
    await refreshTable(w)
    await open(w)
  }

  it('未操作のまま割当が変わったら、新しい割当で初期化し直す', async () => {
    const w = await mountPage()
    await open(w)
    await replaceMember(w, [1])
    expect(checked(w, 1)).toBe(true)
    await checkbox(w, 3).setValue(true)
    await save(w)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [1, 3] })
  })

  it('操作した後に割当が変わったら、保存を止めて読み込み直しを促す', async () => {
    const w = await mountPage()
    await open(w)
    await checkbox(w, 3).setValue(true)
    await replaceMember(w, [1])
    expect(checked(w, 3)).toBe(true)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)
    expect((submit(w).element as HTMLButtonElement).disabled).toBe(true)
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    expect(checked(w, 1)).toBe(true)
    expect(checked(w, 3)).toBe(false)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(false)
  })

  it('割当の中身が同じなら、操作中の選択をそのまま残す', async () => {
    const w = await mountPage()
    await open(w)
    await checkbox(w, 3).setValue(true)
    const groupGets = () => boundary.api.mock.calls.filter(call => String(call[0]).endsWith('/permission-groups')).length
    const before = groupGets()
    await replaceMember(w, [])
    expect(checked(w, 3)).toBe(true)
    expect(groupGets()).toBe(before)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(false)
  })
})

describe.each([
  ['チーム', TeamMembersPage],
  ['組織', OrgMembersPage],
] as const)('%sのメンバー一覧: ダイアログを開いたまま変わる割当と、送信直前の照合', (_, page) => {
  async function openDialog() {
    const w = await mountSuspended(page, { global: { stubs } })
    await settle()
    await w.find('[data-testid="member-permission-groups-42"]').trigger('click')
    await settle()
    return w
  }
  type Page = Awaited<ReturnType<typeof openDialog>>
  const checked = (w: Page, id: number) => (w.find(`[data-testid="pg-check-${id}"]`).element as HTMLInputElement).checked
  const check = (w: Page, id: number) => w.find(`[data-testid="pg-check-${id}"]`).setValue(true)
  const submit = (w: Page) => w.find('[data-testid="pg-assign-submit"]')
  async function save(w: Page) {
    await submit(w).trigger('click')
    await settle()
  }
  /** クリックし直さず、開いたまま一覧だけを取り直す。 */
  async function refreshBehind(w: Page, ids: number[]) {
    server.assignments = { 42: ids }
    await (w.findComponent(MemberTable).vm as unknown as { refresh: () => Promise<void> }).refresh()
    await settle()
  }

  it('未操作なら、新しい割当で初期化し直す', async () => {
    const w = await openDialog()
    await refreshBehind(w, [1])
    expect(checked(w, 1)).toBe(true)
  })

  it('操作済みなら、保存を止めて読み込み直しを促す', async () => {
    const w = await openDialog()
    await check(w, 3)
    await refreshBehind(w, [1])
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)
    expect((submit(w).element as HTMLButtonElement).disabled).toBe(true)
    await save(w)
    expect(server.writes).toHaveLength(0)
  })

  it('一覧から対象の行が消えたら操作させず、読み込み直しで戻れば操作できる', async () => {
    const w = await openDialog()
    await check(w, 3)
    server.assignments = {}
    await (w.findComponent(MemberTable).vm as unknown as { refresh: () => Promise<void> }).refresh()
    await settle()
    expect(w.find('[data-testid="pg-target-missing"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    expect(submit(w).exists()).toBe(false)
    expect(server.writes).toHaveLength(0)
    server.assignments = { 42: [1] }
    await w.find('[data-testid="pg-target-reload"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-target-missing"]').exists()).toBe(false)
    expect(checked(w, 1)).toBe(true)
  })

  const refreshList = async (w: Page) => {
    await (w.findComponent(MemberTable).vm as unknown as { refresh: () => Promise<void> }).refresh()
    await settle()
  }

  it('親の一覧の取り直しが通信エラーでも消失と案内せず、再試行で選択を残して復旧する', async () => {
    const w = await openDialog()
    await check(w, 3)
    server.failMembers = true
    await refreshList(w)
    expect(w.find('[data-testid="pg-target-missing"]').exists()).toBe(false)
    expect(w.find('[data-testid="pg-source-error"]').exists()).toBe(true)
    expect(submit(w).exists()).toBe(false)
    // 一覧は「0 件」と区別して、失敗と再試行を出す。
    expect(w.find('[data-testid="member-list-load-error"]').exists()).toBe(true)
    expect(w.text()).not.toContain(w.vm.$t('member.empty'))
    // 失敗のままの再試行でも同じ。
    await w.find('[data-testid="pg-source-retry"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-source-error"]').exists()).toBe(true)
    server.failMembers = false
    await w.find('[data-testid="pg-source-retry"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-source-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-list-load-error"]').exists()).toBe(false)
    expect(checked(w, 3)).toBe(true)
    await save(w)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [3] })
  })

  it('一覧の表示側の再試行でも、ダイアログは選択を残して復旧する', async () => {
    const w = await openDialog()
    await check(w, 3)
    server.failMembers = true
    await refreshList(w)
    server.failMembers = false
    await w.find('[data-testid="member-list-retry"]').trigger('click')
    await settle()
    expect(checked(w, 3)).toBe(true)
  })

  /** 親の一覧は古いまま、固定ページから対象の行が居なくなった状態にして、割当を読み込み直す。 */
  async function loseRow() {
    const w = await openDialog()
    await check(w, 3)
    server.assignments = {}
    await save(w)
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    return w
  }
  const has = (w: Page, testid: string) => w.find(`[data-testid="${testid}"]`).exists()

  it.each([
    ['別ページへ移った', {}, 'pg-target-missing'],
    ['同じページに戻った', { 42: [1] }, 'pg-check-1'],
  ] as const)('固定ページに行が無い状態から親の一覧を取り直す: %s', async (_label, assignments, shown) => {
    const w = await loseRow()
    expect(has(w, 'pg-current-unknown')).toBe(true)
    server.assignments = { ...assignments } as Record<number, number[]>
    await w.find('[data-testid="pg-unknown-reload"]').trigger('click')
    await settle()
    expect(has(w, shown)).toBe(true)
    expect(has(w, 'pg-current-unknown')).toBe(false)
    if (shown === 'pg-check-1') expect(checked(w, 1)).toBe(true)
  })

  /** どの状態にも、閉じる以外の復旧の操作がある。 */
  it.each([
    ['一覧の取得失敗', 'pg-load-error', 'pg-retry', async () => {
      server.failGroups = true
      return openDialog()
    }],
    ['照合の不一致', 'pg-assigned-changed', 'pg-reload', async () => {
      const w = await openDialog()
      await check(w, 3)
      server.assignments = { 42: [1] }
      await save(w)
      return w
    }],
    ['固定ページに行が無い', 'pg-current-unknown', 'pg-unknown-reload', loseRow],
    ['親の一覧から行が消えた', 'pg-target-missing', 'pg-target-reload', async () => {
      const w = await openDialog()
      server.assignments = {}
      await (w.findComponent(MemberTable).vm as unknown as { refresh: () => Promise<void> }).refresh()
      await settle()
      return w
    }],
  ] as const)('状態表: %s は %s を出し、%s で復旧できる', async (label, state, recover, arrive) => {
    const w = await arrive()
    expect(has(w, state)).toBe(true)
    expect(has(w, recover)).toBe(true)
    server.failGroups = false
    server.assignments = { 42: [1] }
    await w.find(`[data-testid="${recover}"]`).trigger('click')
    await settle()
    expect(has(w, state)).toBe(false)
    // 一覧の取得失敗の再試行は、親の一覧の割当（空のまま）を使う。
    expect(checked(w, 1)).toBe(label !== '一覧の取得失敗')
  })

  /** 放すまで、次のメンバー一覧 GET を保留する。 */
  function holdMembers() {
    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    return async () => {
      release()
      await settle()
    }
  }
  const table = (w: Page) => w.findComponent(MemberTable).vm as unknown as { refresh: () => Promise<void> }
  const submitDisabled = (w: Page) => (submit(w).element as HTMLButtonElement).disabled

  it('親が対象の行を取り直している間は保存できない', async () => {
    const w = await openDialog()
    await check(w, 3)
    const release = holdMembers()
    void table(w).refresh()
    await settle()
    expect(submitDisabled(w)).toBe(true)
    await save(w)
    expect(server.writes).toHaveLength(0)
    await release()
    expect(submitDisabled(w)).toBe(false)
  })

  it('シェルが権限を取り直している間は保存できない', async () => {
    const w = await openDialog()
    await check(w, 3)
    permissionsLoading.value = true
    await settle()
    expect(submitDisabled(w)).toBe(true)
    permissionsLoading.value = false
    await settle()
    expect(submitDisabled(w)).toBe(false)
  })

  it('照合の途中で親が取り直しを始めたら送らない', async () => {
    const w = await openDialog()
    await check(w, 3)
    const releaseVerify = holdMembers()
    await save(w)
    const releaseTable = holdMembers()
    void table(w).refresh()
    await settle()
    await releaseVerify()
    await releaseTable()
    expect(server.writes).toHaveLength(0)
  })

  it('照合でロールが変わっていたら送らず、親の行を取り直して新しいロールで選び直させる', async () => {
    const w = await openDialog()
    await check(w, 3)
    server.roles = { 42: 'DEPUTY_ADMIN' }
    const before = server.gets.members
    await save(w)
    expect(server.writes).toHaveLength(0)
    expect(server.gets.members - before).toBe(2)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-role-mismatch-3"]').exists()).toBe(true)
  })

  it('照合で選んだグループの対象ロールが変わっていたら送らない', async () => {
    const w = await openDialog()
    await check(w, 3)
    server.stored[2]!.targetRole = 'DEPUTY_ADMIN'
    await save(w)
    expect(server.writes).toHaveLength(0)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-role-mismatch-3"]').exists()).toBe(true)
  })

  it.each([
    ['付ける', [], 2],
    ['外す', [2], 2],
  ] as const)('照合: %sグループに権限が足されていたら送らず、再確認を求める', async (_, assigned, stored) => {
    server.assignments = { 42: [...assigned] }
    const w = await openDialog()
    await check(w, 3)
    if (assigned.length > 0) await w.find(`[data-testid="pg-check-${assigned[0]}"]`).setValue(false)
    else await check(w, 1)
    const target = server.stored[assigned.length > 0 ? stored - 1 : 0]!
    target.permissions = [...target.permissions, 'MANAGE_ORG_AFFILIATION']
    await save(w)
    expect(server.writes).toHaveLength(0)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)
  })

  it('照合中に親の割当が変わって操作が失効したら、保存が解けた時点で親の値を反映する', async () => {
    const w = await openDialog()
    await check(w, 3)
    const releaseVerify = holdMembers()
    await save(w)
    server.assignments = { 42: [1] }
    await table(w).refresh()
    await settle()
    await releaseVerify()
    expect(server.writes).toHaveLength(0)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)
    expect(submitDisabled(w)).toBe(true)
  })

  it('親の行のロールが古く選択肢が全部無効になる場合は、行を取り直して最新のロールで選べる', async () => {
    for (const group of server.stored) group.targetRole = 'DEPUTY_ADMIN'
    const w = await mountSuspended(page, { global: { stubs } })
    await settle()
    // 一覧を出した後に、別の画面でロールが変わる。
    server.roles = { 42: 'DEPUTY_ADMIN' }
    const before = server.gets.members
    await w.find('[data-testid="member-permission-groups-42"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-role-mismatch-3"]').exists()).toBe(false)
    // 照合用の取り直しと、親の対象行の更新。
    expect(server.gets.members - before).toBe(2)
    await check(w, 3)
    await save(w)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [3] })
  })

  it('取り直した行のロールが違えば、親が古い行を渡し続けても最新のロールで表示と判定をする', async () => {
    const stale = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] }
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: { visible: true, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: stale },
      global: { stubs },
    })
    await settle()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    server.roles = { 42: 'DEPUTY_ADMIN' }
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(0)
    expect(w.emitted('reloadTarget')).toHaveLength(1)
    expect(w.find('[data-testid="pg-role-mismatch-3"]').exists()).toBe(true)
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-role-mismatch-3"]').exists()).toBe(true)
  })

  it('照合が一致すれば送る', async () => {
    const w = await openDialog()
    await check(w, 3)
    const before = server.gets.members
    await save(w)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [3] })
    expect(server.gets.members - before).toBeGreaterThanOrEqual(1)
  })

  it('一覧が知らない変更があれば送らず、読み込み直すと最新の割当で保存できる', async () => {
    const w = await openDialog()
    await check(w, 3)
    server.assignments = { 42: [1] }
    await save(w)
    expect(server.writes).toHaveLength(0)
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)
    expect((submit(w).element as HTMLButtonElement).disabled).toBe(true)
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    expect(checked(w, 1)).toBe(true)
    await check(w, 3)
    await save(w)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [1, 3] })
  })

  it('照合の取得に失敗したら送らず、取得できるようになれば送れる', async () => {
    const w = await openDialog()
    await check(w, 3)
    server.failMembers = true
    await save(w)
    expect(server.writes).toHaveLength(0)
    expect(w.find('[data-testid="pg-assign-error"]').exists()).toBe(true)
    server.failMembers = false
    await save(w)
    expect(server.writes.at(-1)!.body).toEqual({ groupIds: [3] })
  })
})

describe('権限グループ画面とその作成・編集ダイアログ', () => {
  async function mountPage() {
    const w = await mountSuspended(TeamPermissionGroupsPage, { global: { stubs: { ...stubs, NuxtLink: true } } })
    await settle()
    return w
  }
  type Page = Awaited<ReturnType<typeof mountPage>>
  async function open(w: Page, id: number) {
    await w.find(`[data-testid="group-edit-${id}"]`).trigger('click')
    await settle()
  }
  async function close(w: Page) {
    w.findComponent(TeamPermissionGroupFormDialog).vm.$emit('update:visible', false)
    await settle()
  }
  const submit = (w: Page) => w.find('[data-testid="pf-submit"]')

  it('一覧を取り直した後に同じグループを開き直すと、新しい権限を含めて保存する', async () => {
    const w = await mountPage()
    await open(w, 3)
    await close(w)
    server.stored[2]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_POSTS']
    // 別のグループの保存で、一覧が取り直される。
    await open(w, 1)
    await submit(w).trigger('click')
    await settle()
    await close(w)
    await open(w, 3)
    await submit(w).trigger('click')
    await settle()
    expect(server.writes.at(-1)!.body).toMatchObject({ permissionIds: [2, 4] })
  })

  it.each([403, 404])('カタログの取得が %i なら、共通の「見つかりません」にする', async (status) => {
    useScopeNotFound().reset()
    const w = await mountPage()
    server.failCatalog = true
    server.catalogFailure = status
    await open(w, 3)
    expect(useScopeNotFound().notFound.value).toBe(true)
  })

  it('別のグループへ開き直すとき、直前のグループの分のカタログは取りに行かない', async () => {
    const w = await mountPage()
    await open(w, 3)
    await close(w)
    const before = server.gets.catalog
    await open(w, 1)
    expect(server.gets.catalog - before).toBe(1)
  })
})
