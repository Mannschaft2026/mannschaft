/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 管理画面の割当は、割り当てるグループの権限をその場で見せる。内容が変わって閉じた
 * 後に開き直すと、前回見ていた内容との差分を示す。
 */
import { ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn(), error: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: boundary.error, warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useMyAffiliationLookup', () => () => ({ findMyAffiliation: async () => ({ slug: 'team-a', role: 'ADMIN' }) }))
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})

const stubs = { ...primeStubs, NuxtLink: true, PageHeader: true }

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
const i18n = (key: string) => useNuxtApp().$i18n.t(`teamAffiliations.${key}`)
const label = (code: string) => i18n(`permission_names.${code}`)

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.error.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
})

describe('管理画面の割当', () => {
  async function mountPage() {
    const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
    await settle()
    return w
  }
  type Page = Awaited<ReturnType<typeof mountPage>>
  async function open(w: Page, id: number) {
    await w.find(`[data-testid="permission-group-assign-${id}"]`).trigger('click')
    ;(w.vm as unknown as { assignUserId: number }).assignUserId = 42
    await settle()
  }
  const text = (w: Page, testid: string) => w.find(`[data-testid="${testid}"]`).exists() ? w.find(`[data-testid="${testid}"]`).text() : null

  it('開いた時点で権限を示し、変わって閉じた後に開き直すと差分を示す', async () => {
    const w = await mountPage()
    await open(w, 3)
    expect(text(w, 'pg-content-current-3')).toContain(label('MANAGE_SCHEDULES'))
    expect(w.find('[data-testid="pg-content-added-3"]').exists()).toBe(false)

    server.stored[2]!.permissions = ['MANAGE_POSTS']
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(0)
    await open(w, 3)
    expect(text(w, 'pg-content-added-3')).toContain(label('MANAGE_POSTS'))
    expect(text(w, 'pg-content-removed-3')).toContain(label('MANAGE_SCHEDULES'))
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
  })

  // 差分の基準は、利用者がその操作の直前に見て同意しようとした内容。不一致が確定するたびに進める。
  it.each(['送る直前の照合', '一覧の取り直し'] as const)('A → B → A と変わっても、直前に見た B からの差分を示す（%s）', async (path) => {
    const w = await mountPage()
    async function changeTo(permissions: string[]) {
      server.stored[2]!.permissions = permissions
      if (path === '送る直前の照合') await w.find('#admin-pg-assign-submit').trigger('click')
      else await (w.vm as unknown as { load: () => Promise<void> }).load()
      await settle()
      expect(w.find('#admin-pg-assign-submit').exists()).toBe(false)
      await open(w, 3)
    }
    await open(w, 3)
    await changeTo(['MANAGE_POSTS'])
    expect(text(w, 'pg-content-added-3')).toContain(label('MANAGE_POSTS'))
    await changeTo(['MANAGE_SCHEDULES'])
    expect(text(w, 'pg-content-added-3')).toContain(label('MANAGE_SCHEDULES'))
    expect(text(w, 'pg-content-removed-3')).toContain(label('MANAGE_POSTS'))
    expect(server.writes).toHaveLength(0)
  })

  it('照合で権限が読めなければ、変わったと断定せず確認できなかったと知らせる', async () => {
    const w = await mountPage()
    await open(w, 3)
    server.omitPermissions = true
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(0)
    expect(boundary.error).toHaveBeenCalledWith(i18n('group_form.unverified_reload'))
    expect(boundary.error).not.toHaveBeenCalledWith(i18n('group_form.changed_elsewhere'))
  })

  async function unverifiedAssign() {
    const w = await mountPage()
    await open(w, 3)
    server.omitPermissions = true
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    server.omitPermissions = false
    return w
  }
  const userId = (w: Page) => (w.vm as unknown as { assignUserId: number | null }).assignUserId
  const disabled = (w: Page) => (w.find('#admin-pg-assign-submit').element as HTMLButtonElement).disabled
  async function reload(w: Page) {
    await w.find('[data-testid="admin-pg-assign-reload"]').trigger('click')
    await settle()
  }

  it('判定できない間は入力を残して送らせず、一致を確認できたら送れる', async () => {
    const w = await unverifiedAssign()
    expect(userId(w)).toBe(42)
    expect(disabled(w)).toBe(true)
    expect(text(w, 'admin-pg-assign-unverified')).toContain(i18n('group_form.unverified_reload'))
    await reload(w)
    expect(userId(w)).toBe(42)
    expect(w.find('[data-testid="admin-pg-assign-unverified"]').exists()).toBe(false)
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
  })

  it('取り直して変わったと確定したら、閉じて知らせる', async () => {
    const w = await unverifiedAssign()
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    await reload(w)
    expect(w.find('#admin-pg-assign-submit').exists()).toBe(false)
    expect(server.writes).toHaveLength(0)
  })

  it('取り直しても判定できなければ、開いたまま送らせない', async () => {
    const w = await unverifiedAssign()
    server.omitPermissions = true
    await reload(w)
    expect(userId(w)).toBe(42)
    expect(disabled(w)).toBe(true)
  })
})
