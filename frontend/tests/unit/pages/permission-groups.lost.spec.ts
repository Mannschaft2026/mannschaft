/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 操作できないことが確定したら、一覧の一時的な失敗が重なっても入力を捨てる
 * （取り直しで権限が戻っても、失う前の入力を復元しない）。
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
import { permissionLabel } from '~/utils/permissionLabel'
import { ID_CASES } from '../helpers/idCases'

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
const failure = (status: number) => Object.assign(new Error(String(status)), { statusCode: status, status })

const GROUPS = /\/permission-groups(\?[^/]*)?$/
const GRANT = /\/me\/permissions$/
const MEMBERS = /\/members(\?|$)/
/** 次の GET を保留する経路と、その応答。 */
let gates = new Map<RegExp, Promise<void>>()
/** `result` が数値なら失敗、`'readonly'` なら操作不可の応答にする。 */
function hold(path: RegExp, result: number | 'readonly') {
  let open!: () => void
  gates.set(path, new Promise<void>((resolve, reject) => {
    open = () => {
      if (result === 'readonly') {
        server.canGrant = false
        resolve()
      }
      else reject(failure(result))
    }
  }))
  return async () => {
    open()
    await settle()
  }
}

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  server.assignments = { 42: [] }
  resetViewWriteLocks()
  gates = new Map()
  boundary.api.mockReset().mockImplementation(async (url: string, o?: FakeRequest) => {
    if ((o?.method ?? 'GET') === 'GET') {
      for (const [path, gate] of gates) {
        if (!path.test(url)) continue
        gates.delete(path)
        await gate
      }
    }
    return server.api(url, o)
  })
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
  useScopeNotFound().clear()
})

const PAGES = [['チーム', TeamPermissionGroupsPage], ['組織', OrgPermissionGroupsPage], ['管理', AdminPermissionGroupsPage]] as const
const LOSSES = ['readonly', 403, 404] as const
const TRANSIENT = [500, 0] as const
const ORDERS = ['操作可否が先', '一覧が先'] as const

describe.each(PAGES)('%sの画面: 操作不可の確定と一覧の一時失敗が重なる', (_, page) => {
  it.each(LOSSES.flatMap(loss => TRANSIENT.flatMap(status => ORDERS.map(order => [loss, status, order] as const))))(
    '操作可否 %s × 一覧 %s（%s）: 権限が戻っても入力は戻らない', async (loss, status, order) => {
      const w = await mountSuspended(page, { global: { stubs } })
      await settle()
      const vm = w.vm as unknown as { load: () => Promise<unknown>, openEdit: (group: { id: number }) => void }
      vm.openEdit({ id: 3 })
      await settle()
      const name = () => w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]')
      await name().setValue('予定の管理')
      const releaseGrant = hold(GRANT, loss)
      const releaseList = hold(GROUPS, status)
      void vm.load()
      await settle()
      for (const release of order === '一覧が先' ? [releaseList, releaseGrant] : [releaseGrant, releaseList]) await release()
      server.canGrant = true
      await vm.load()
      await settle()
      expect(name().exists()).toBe(false)
    })
})

/** 再試行をはさむ取得で、GET ごとの応答を順に決める。`opens` を呼ぶまで応答しない。 */
type Step = 'ok' | 'stale' | 'readonly' | 403 | 404 | 500
function script(path: RegExp, steps: Step[]) {
  const opens: (() => void)[] = []
  const gatesOf = steps.map(() => new Promise<void>((resolve) => { opens.push(resolve) }))
  let next = 0
  const inner = boundary.api.getMockImplementation()!
  boundary.api.mockImplementation(async (url: string, o?: FakeRequest) => {
    if ((o?.method ?? 'GET') !== 'GET' || !path.test(url) || next >= steps.length) return inner(url, o)
    const index = next++
    await gatesOf[index]
    const step = steps[index]!
    if (typeof step === 'number') throw failure(step)
    if (step === 'readonly') return { data: { canGrantAdminOnlyPermissions: false } }
    if (step === 'ok') return inner(url, o)
    // 表示版だけが手元の開閉と食い違う応答。
    server.view = 'CLOSED'
    const response = server.api(url, o)
    server.view = 'OPEN'
    return response
  })
  return async (index: number) => {
    opens[index]!()
    await settle()
  }
}

async function openWithInput(page: (typeof PAGES)[number][1]) {
  // 公開フラグは開放のまま（閉鎖側の表示版の応答が「食い違い」になる）。
  boundary.flags.mockImplementation(async () => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }])
  const w = await mountSuspended(page, { global: { stubs } })
  await settle()
  const vm = w.vm as unknown as { load: () => Promise<unknown>, openEdit: (group: { id: number }) => void }
  vm.openEdit({ id: 3 })
  await settle()
  const name = () => w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]')
  await name().setValue('予定の管理')
  return { vm, name }
}

const SECOND = ['ok', 500, 'stale'] as const

describe.each(PAGES)('%sの画面: 表示版の不一致をはさんでも、確定した喪失は消えない', (_, page) => {
  it.each(LOSSES.flatMap(loss => SECOND.flatMap(second => ORDERS.map(order => [loss, second, order] as const))))(
    '初回 %s × 再取得の一覧 %s（%s）: 権限が戻っても入力は戻らない', async (loss, second, order) => {
      const { vm, name } = await openWithInput(page)
      const grant = script(GRANT, [loss, 'ok'])
      const list = script(GROUPS, ['stale', second])
      void vm.load()
      await settle()
      for (const attempt of [0, 1]) {
        for (const release of order === '一覧が先' ? [list, grant] : [grant, list]) await release(attempt)
      }
      await vm.load()
      await settle()
      expect(name().exists()).toBe(false)
    })

  it.each(LOSSES)('%s が確定した後、一覧を待つ間に次の取得が始まって一時失敗しても、入力は戻らない', async (loss) => {
    const { vm, name } = await openWithInput(page)
    const grant = script(GRANT, [loss])
    const list = script(GROUPS, ['ok', 500])
    void vm.load()
    await settle()
    await grant(0)
    void vm.load()
    await settle()
    await list(1)
    await list(0)
    await vm.load()
    await settle()
    expect(name().exists()).toBe(false)
  })
})

describe('割当ダイアログの照合: 拒否と一時失敗が重なる', () => {
  const member = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] }
  it.each([403, 404].flatMap(status => (['グループ一覧', '対象の行'] as const).flatMap(denied => ORDERS.map(order => [status, denied, order] as const))))(
    '%i を返す%s（%s）: 入力を捨てる', async (status, denied, order) => {
      const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
        props: { visible: true, scopeType: 'team' as const, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: { ...member } },
        global: { stubs: primeStubs },
      })
      await settle()
      await w.find('[data-testid="pg-check-1"]').setValue(true)
      const releaseList = hold(GROUPS, denied === 'グループ一覧' ? status : 500)
      const releaseRow = hold(MEMBERS, denied === '対象の行' ? status : 500)
      await w.find('[data-testid="pg-assign-submit"]').trigger('click')
      await settle()
      // 「操作可否が先」の行は、対象の行（メンバー一覧）を先に返す。
      for (const release of order === '一覧が先' ? [releaseList, releaseRow] : [releaseRow, releaseList]) await release()
      expect(server.writes).toHaveLength(0)
      expect(w.emitted('reloadTarget')).toHaveLength(1)
      expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
    })
})

describe('管理画面の利用者 ID の入力', () => {
  it.each(ID_CASES.filter(([, text]) => !text.includes('\n')))('%s（%j）', async (_, text, expected) => {
    const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
    await settle()
    await w.find('[data-testid="permission-group-assign-3"]').trigger('click')
    await settle()
    await w.find('#admin-pg-assign-user').setValue(text)
    await settle()
    const submit = w.find('#admin-pg-assign-submit')
    expect((submit.element as HTMLButtonElement).disabled).toBe(expected === null)
    expect(w.find('[data-testid="admin-pg-assign-user-invalid"]').exists()).toBe(expected === null && text !== '')
    await submit.trigger('click')
    await settle()
    const assigned = server.writes.map(write => write.url.split('/assign/')[1])
    expect(assigned).toEqual(expected === null ? [] : [String(expected)])
  })
})

describe('管理画面の割当ダイアログ: 表示は今の一覧の内容、同意の基準は開いたときの内容', () => {
  const label = (code: string) => permissionLabel(useNuxtApp().$i18n.t as Parameters<typeof permissionLabel>[0], code)
  const STATES = ['割当禁止', '読み取り専用', '削除', '変わらない'] as const
  const CHANGES = ['変更なし', '名前と権限の変更'] as const

  async function openAssign() {
    const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
    await settle()
    await w.find('[data-testid="permission-group-assign-3"]').trigger('click')
    await settle()
    await w.find('#admin-pg-assign-user').setValue('42')
    await settle()
    const vm = w.vm as unknown as { load: () => Promise<unknown> }
    return { w, reload: async () => {
      await vm.load()
      await settle()
    } }
  }
  function apply(state: (typeof STATES)[number], change: (typeof CHANGES)[number]) {
    const group = server.stored[2]!
    if (change === '名前と権限の変更') {
      group.name = '改名後'
      group.permissions = ['MANAGE_POSTS']
    }
    if (state === '割当禁止') {
      server.view = 'CLOSED'
      server.closedPermissions = [...server.closedPermissions, group.permissions[0]!]
    }
    if (state === '読み取り専用') server.canGrant = false
    if (state === '削除') server.stored = server.stored.filter(g => g.id !== 3)
  }

  it.each(STATES.flatMap(state => CHANGES.map(change => [state, change] as const)))(
    '%s × %s', async (state, change) => {
      const { w, reload } = await openAssign()
      apply(state, change)
      await reload()
      const content = w.find('[data-testid="pg-content-3"]')
      const stays = state === '割当禁止' || (state === '変わらない' && change === '変更なし')
      expect(w.find('#admin-pg-assign-user').exists()).toBe(stays)
      if (!stays) return
      const changed = change === '名前と権限の変更'
      expect(content.find('summary').text()).toContain(changed ? '改名後' : '予定')
      expect(content.find('[data-testid="pg-content-current-3"]').text()).toContain(label(changed ? 'MANAGE_POSTS' : 'MANAGE_SCHEDULES'))
      if (changed) expect(content.text()).not.toContain(label('MANAGE_SCHEDULES'))
      expect((w.find('#admin-pg-assign-submit').element as HTMLButtonElement).disabled).toBe(state === '割当禁止')
    })

  it.each(CHANGES)('割当禁止が解けたとき（%s）: 開いたときの内容と比べる', async (change) => {
    const { w, reload } = await openAssign()
    apply('割当禁止', change)
    await reload()
    server.view = 'OPEN'
    server.closedPermissions = ['MANAGE_FILES']
    await reload()
    expect(w.find('#admin-pg-assign-user').exists()).toBe(change === '変更なし')
    if (change !== '変更なし') return
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(server.writes.map(write => write.url.split('/assign/')[1])).toEqual(['42'])
  })
})

describe('静的検査', () => {
  const read = (file: string) => readFileSync(resolve(process.cwd(), file), 'utf8')
  it.each(['app/pages/admin/permission-groups.vue', 'app/components/timetable/TimetableTermManager.vue'])(
    '%s: 数値の入力に NFKC を使わない', (file) => {
      expect(read(file)).not.toContain('NFKC')
    })
  it.each([
    'app/composables/usePermissionGroupList.ts',
    'app/pages/admin/permission-groups.vue',
    'app/components/team/TeamMemberPermissionGroupsDialog.vue',
    'app/components/team/TeamPermissionGroupFormDialog.vue',
  ])('%s: 並行取得は joinFetches を通す', (file) => {
    expect(read(file)).not.toMatch(/Promise\.all\(/)
  })
})
