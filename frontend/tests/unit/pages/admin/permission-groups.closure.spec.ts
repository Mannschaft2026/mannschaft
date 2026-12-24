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
  groups: { id: number, name: string, permissionKeys: string[] }[]
  selectedPermissions: string[]
  showCreateDialog: boolean
  showEditDialog: boolean
  showAssignDialog: boolean
  assignUserId: number | null
  openCreate: () => void
  openEdit: (g: unknown) => void
  openAssign: (g: unknown) => void
  onEdit: () => Promise<void>
  duplicateGroup: (g: unknown) => Promise<void>
  assignToUser: () => Promise<void>
}

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
async function mountPage() {
  const w = await mountSuspended(PermissionGroupsPage, { global: { stubs: { Dialog: primeStubs.Dialog } } })
  await settle()
  return { w, vm: w.vm as unknown as PageVm }
}
const fileOptions = (w: Awaited<ReturnType<typeof mountPage>>['w']) => w.findAll('label[for*="file."]')

beforeEach(() => {
  server.reset()
  boundary.warn.mockReset()
  boundary.error.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'テストチーム')
})

describe('/admin/permission-groups のファイルの選択肢（S11c）', () => {
  it('閉鎖中は 0、開放中は 2（作成・編集）', async () => {
    const closed = await mountPage()
    closed.vm.openCreate()
    await settle()
    expect(fileOptions(closed.w)).toHaveLength(0)
    expect(closed.w.find('label[for="perm-create-post.create"]').exists()).toBe(true)
    closed.w.unmount()

    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'unknown'
    const open = await mountPage()
    open.vm.openCreate()
    await settle()
    expect(fileOptions(open.w)).toHaveLength(2)
  })

  it('公開フラグが取得できないときは 0', async () => {
    server.view = 'OPEN'
    server.failFlags = true
    const { w, vm } = await mountPage()
    vm.openCreate()
    await settle()
    expect(fileOptions(w)).toHaveLength(0)
  })
})

describe('/admin/permission-groups の表示版と制限（S11b）', () => {
  it('制限を表示し、そのグループの複製・割当は押せない', async () => {
    const { w } = await mountPage()
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
    expect(w.find('[data-testid="group-duplicate-1"]').attributes('disabled')).toBeDefined()
    expect(w.find('[data-testid="group-assign-1"]').attributes('disabled')).toBeDefined()
    expect(w.find('[data-testid="group-duplicate-3"]').attributes('disabled')).toBeUndefined()
    expect(w.find('[data-testid="group-assign-3"]').attributes('disabled')).toBeUndefined()
  })

  it('更新・複製・割当は表示版を添える', async () => {
    const { vm } = await mountPage()
    vm.openEdit(vm.groups[2])
    await vm.onEdit()
    await settle()
    await vm.duplicateGroup(vm.groups[2])
    await settle()
    vm.openAssign(vm.groups[2])
    vm.assignUserId = 55
    await vm.assignToUser()
    await settle()
    expect(server.writes.map(wr => [wr.method, wr.headers?.['X-Extended-Scope-View']])).toEqual([
      ['PUT', 'CLOSED'], ['POST', 'CLOSED'], ['PATCH', 'CLOSED'],
    ])
  })

  it.each([[409, 'FEATURE_GATE_002'], [400, 'FEATURE_GATE_003']] as const)(
    '%i %s なら取り直し、開いているダイアログと選択を初期化する', async (status, code) => {
      const { vm } = await mountPage()
      vm.openEdit(vm.groups[2])
      server.rejectOnce = [status, code]
      await vm.onEdit()
      await settle()
      expect(server.writes).toHaveLength(0)
      expect(server.gets.groups).toBe(2)
      expect(vm.showEditDialog).toBe(false)
      expect(vm.selectedPermissions).toEqual([])
      expect(boundary.warn).toHaveBeenCalledTimes(1)
      expect(boundary.error).not.toHaveBeenCalled()
    })

  it('開閉が変わったのを知ったら取り直し、開いているダイアログを閉じる', async () => {
    server.view = 'OPEN'
    const { w, vm } = await mountPage()
    vm.openCreate()
    await settle()
    expect(fileOptions(w)).toHaveLength(2)
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    expect(vm.showCreateDialog).toBe(false)
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
  })

  it('取り直しに失敗したら、一覧を残さない', async () => {
    const { vm } = await mountPage()
    vm.openEdit(vm.groups[2])
    server.rejectOnce = [409, 'FEATURE_GATE_002']
    server.failGroups = true
    await vm.onEdit()
    await settle()
    expect(vm.groups).toEqual([])
    expect(vm.showEditDialog).toBe(false)
  })
})
