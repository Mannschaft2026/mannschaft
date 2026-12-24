/**
 * S11b・S11c（陣 A4-7 T8a。CMP-261217-2355）: /admin/permission-groups（通信は実物の useAdminPermissionGroupApi）。
 * 閉鎖中・未取得・失敗ではファイルの選択肢を出さず、制限されたグループの複製・割当を止め、表示版を添えて保存する。
 */
import { ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import PermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import { primeStubs } from '../../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), warn: vi.fn(), error: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: boundary.error, warn: boundary.warn, info: vi.fn() }))
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})

interface PageVm {
  groups: { id: number, name: string }[]
  showAssignDialog: boolean
  assignUserId: number | null
  openEdit: (g: { id: number }) => void
  openAssign: (g: { id: number }) => void
  duplicateGroup: (g: { id: number }) => Promise<void>
  assignToUser: () => Promise<void>
}

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
async function mountPage() {
  const w = await mountSuspended(PermissionGroupsPage, { global: { stubs: { ...primeStubs, NuxtLink: true } } })
  await settle()
  return { w, vm: w.vm as unknown as PageVm }
}
type Mounted = Awaited<ReturnType<typeof mountPage>>
/** MANAGE_FILES（偽の BE のカタログの id=5）。ファイルの権限はこれだけ。 */
const fileOption = (w: Mounted['w']) => w.find('[data-testid="pf-perm-5"]')
async function openCreate(w: Mounted['w']) {
  await w.find('[data-testid="permission-group-create"]').trigger('click')
  await settle()
}
async function openEdit(vm: PageVm, id: number) {
  vm.openEdit({ id })
  await settle()
}
const checked = (w: Mounted['w'], id: number) => (w.find(`[data-testid="pf-perm-${id}"]`).element as HTMLInputElement).checked
async function submit(w: Mounted['w']) {
  await w.find('[data-testid="pf-submit"]').trigger('click')
  await settle()
}

beforeEach(() => {
  server.reset()
  boundary.warn.mockReset()
  boundary.error.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useTeamStore().myTeams = [{ id: 7, role: 'ADMIN' }] as never
  useScopeStore().setTeamScope(7, 'テストチーム')
})

describe('/admin/permission-groups のファイルの選択肢（S11c）', () => {
  it('閉鎖中は 0、開放中は出る（作成）', async () => {
    const closed = await mountPage()
    await openCreate(closed.w)
    expect(fileOption(closed.w).exists()).toBe(false)
    expect(closed.w.find('[data-testid="pf-perm-2"]').exists()).toBe(true)
    closed.w.unmount()

    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'unknown'
    const open = await mountPage()
    await openCreate(open.w)
    expect(fileOption(open.w).exists()).toBe(true)
  })

  it('公開フラグが取得できないときは出さない', async () => {
    server.view = 'OPEN'
    server.failFlags = true
    const { w } = await mountPage()
    await openCreate(w)
    expect(w.find('[data-testid="pf-perm-2"]').exists()).toBe(true)
    expect(fileOption(w).exists()).toBe(false)
  })

  it('閉鎖中の編集は、出さないファイルの権限を保持して送る', async () => {
    const { w, vm } = await mountPage()
    await openEdit(vm, 1)
    expect(fileOption(w).exists()).toBe(false)
    await submit(w)
    expect((server.writes[0]!.body as { permissionIds: number[] }).permissionIds).toEqual([2, 5])
  })
})

describe('/admin/permission-groups の範囲外の権限', () => {
  it('閉鎖中はファイル以外の範囲外も新規に選べない。開放中は選べる', async () => {
    const closed = await mountPage()
    await openCreate(closed.w)
    for (const id of [6, 7]) expect(closed.w.find(`[data-testid="pf-perm-${id}"]`).exists()).toBe(false)
    closed.w.unmount()

    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'unknown'
    const open = await mountPage()
    await openCreate(open.w)
    for (const id of [6, 7]) expect(open.w.find(`[data-testid="pf-perm-${id}"]`).exists()).toBe(true)
  })
})

describe('/admin/permission-groups の作成・更新（実 DTO の本文）', () => {
  it('作成は name・targetRole・permissionIds と表示版を送って成功する', async () => {
    const { w } = await mountPage()
    await openCreate(w)
    await w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue('新規')
    await w.find('[data-testid="pf-target-role"]').setValue('DEPUTY_ADMIN')
    await w.find('[data-testid="pf-perm-2"]').setValue(true)
    await submit(w)
    expect(server.writes).toEqual([{
      url: '/api/v1/admin/permission-groups',
      method: 'POST',
      body: { name: '新規', targetRole: 'DEPUTY_ADMIN', permissionIds: [2] },
      headers: { 'X-Extended-Scope-View': 'CLOSED' },
    }])
    expect(boundary.api.mock.calls.find(([, o]) => o?.method === 'POST')![1].query)
      .toEqual({ scopeType: 'TEAM', scopeId: 7 })
    expect(w.find('[data-testid="pf-saved"]').exists()).toBe(true)
    expect(server.gets.groups).toBe(2)
  })

  it('更新は PUT /{id} に同じ形と表示版を送って成功する', async () => {
    const { w, vm } = await mountPage()
    await openEdit(vm, 3)
    await submit(w)
    expect(server.writes).toEqual([{
      url: '/api/v1/admin/permission-groups/3',
      method: 'PUT',
      body: { name: '予定', targetRole: 'MEMBER', permissionIds: [2] },
      headers: { 'X-Extended-Scope-View': 'CLOSED' },
    }])
    expect(w.find('[data-testid="pf-saved"]').exists()).toBe(true)
  })

  it.each([[409, 'FEATURE_GATE_002'], [400, 'FEATURE_GATE_003']] as const)(
    '%i %s なら取り直し、選択を初期化する', async (status, code) => {
      const { w, vm } = await mountPage()
      await openEdit(vm, 3)
      await w.find('[data-testid="pf-perm-4"]').setValue(true)
      server.rejectOnce = [status, code]
      await submit(w)
      expect(server.writes).toHaveLength(0)
      // 初回の取得、送る直前の照合、拒否後の取り直しの 3 回。
      expect(server.gets.groups).toBe(3)
      expect(checked(w, 2)).toBe(true)
      expect(checked(w, 4)).toBe(false)
      expect(boundary.warn).toHaveBeenCalledTimes(1)
      expect(w.find('[data-testid="pf-error"]').exists()).toBe(false)
    })

  it('取得の後に開閉が変わった保存は表示版で拒否され、取り直す', async () => {
    const { w, vm } = await mountPage()
    await openEdit(vm, 3)
    server.view = 'OPEN'
    await submit(w)
    expect(server.writes).toHaveLength(0)
    expect(boundary.warn).toHaveBeenCalledTimes(1)
    expect(fileOption(w).exists()).toBe(true)
  })
})

describe('/admin/permission-groups の表示版と制限（S11b）', () => {
  it('制限を表示し、そのグループの複製・割当は押せない', async () => {
    const { w } = await mountPage()
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-group-duplicate-1"]').attributes('disabled')).toBeDefined()
    expect(w.find('[data-testid="permission-group-assign-1"]').attributes('disabled')).toBeDefined()
    expect(w.find('[data-testid="permission-group-duplicate-3"]').attributes('disabled')).toBeUndefined()
    expect(w.find('[data-testid="permission-group-assign-3"]').attributes('disabled')).toBeUndefined()
  })

  it('複製・割当は表示版を添える', async () => {
    const { vm } = await mountPage()
    await vm.duplicateGroup({ id: 3 })
    await settle()
    vm.openAssign({ id: 3 })
    vm.assignUserId = 55
    await vm.assignToUser()
    await settle()
    expect(server.writes.map(wr => [wr.method, wr.headers?.['X-Extended-Scope-View']])).toEqual([
      ['POST', 'CLOSED'], ['PATCH', 'CLOSED'],
    ])
  })

  it('開閉が変わったのを知ったら取り直し、割当は閉じ、作成の入力は初期化する', async () => {
    server.view = 'OPEN'
    const { w, vm } = await mountPage()
    vm.openAssign({ id: 3 })
    await openCreate(w)
    await fileOption(w).setValue(true)
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    expect(vm.showAssignDialog).toBe(false)
    expect(fileOption(w).exists()).toBe(false)
    expect((w.find('[data-testid="pf-submit"]').element as HTMLButtonElement).disabled).toBe(true)
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
  })
})

describe('/admin/permission-groups の取得失敗', () => {
  // 画面の文言は i18n 化された（CMP-261211-1354）。
  const emptyText = (w: Awaited<ReturnType<typeof mountPage>>['w']) => w.vm.$t('adminConsole.permissionGroups.empty')

  it('失敗は空と区別してエラー表示し、再試行で復旧する', async () => {
    server.failGroups = true
    const { w } = await mountPage()
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
    expect(w.text()).not.toContain(emptyText(w))
    server.failGroups = false
    await w.find('[data-testid="permission-groups-load-retry"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(false)
    expect(w.text()).toContain('予定')
  })

  it('取得に成功して 0 件なら、空状態だけを出す', async () => {
    server.stored = []
    const { w } = await mountPage()
    expect(w.text()).toContain(emptyText(w))
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(false)
  })

  it('保存後の取り直しに失敗したら、ダイアログを閉じてエラー表示にする', async () => {
    const { w, vm } = await mountPage()
    await openEdit(vm, 3)
    server.rejectOnce = [409, 'FEATURE_GATE_002']
    server.failGroupsAfterWrite = true
    await submit(w)
    expect(vm.groups).toEqual([])
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
  })
})
