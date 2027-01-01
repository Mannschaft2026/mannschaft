/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 進行中の表示は、結果が採用されうる要求にだけ結びつく。後の取得が同じ役割を
 * 引き継いだら、古い要求の完了を待たずに操作でき、古い要求の結果は反映しない。
 */
import { computed, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import type { FakeRequest } from '../helpers/extendedScopeApi'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn(), warn: vi.fn(), error: vi.fn(), confirm: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: boundary.error, warn: boundary.warn, info: vi.fn() }))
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
async function mountPage(page: typeof TeamPermissionGroupsPage) {
  const w = await mountSuspended(page, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
interface Vm { load: () => Promise<unknown>, openEdit: (group: { id: number }) => void, assignUserId: number | null, duplicateGroup: (group: { id: number }) => Promise<void> }
const vm = (w: Page) => w.vm as unknown as Vm
async function reload(w: Page) {
  await vm(w).load()
  await settle()
}

const serve = (url: string, o?: FakeRequest) => server.api(url, o)
beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.warn.mockReset()
  boundary.error.mockReset()
  boundary.api.mockReset().mockImplementation(serve)
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
  useScopeNotFound().clear()
})

const PAGES = [['チーム', TeamPermissionGroupsPage], ['組織', OrgPermissionGroupsPage], ['管理', AdminPermissionGroupsPage]] as const

type Screen = Awaited<ReturnType<typeof mountPage>>
const enabled = (w: Screen, selector: string) => w.find(selector).exists() && !(w.find(selector).element as HTMLButtonElement).disabled

/** 次の該当する GET を保留し、`status` があれば解放後に失敗させる。 */
function holdNext(match: RegExp, respond: (url: string, o?: FakeRequest) => Promise<unknown> = serve) {
  let release = () => {}
  const hold = new Promise<void>((resolve) => { release = resolve })
  let used = false
  boundary.api.mockImplementation(async (url: string, o?: FakeRequest) => {
    if (used || (o?.method ?? 'GET') !== 'GET' || !match.test(url)) return serve(url, o)
    used = true
    await hold
    return respond(url, o)
  })
  return async () => {
    release()
    await settle()
  }
}
const LIST = /\/permission-groups(\?|$)/
const NEWER = [
  ['一覧の取り直し', async (w: Screen) => { await reload(w) }],
  ['開閉の切り替えによる取り直し', async () => {
    server.view = server.view === 'OPEN' ? 'CLOSED' : 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
  }],
] as const
/**
 * 後追いの取り直し（`refresh`）が進行中の間は、開閉の切り替えは新しい取得を始めない（その応答が食い違いを解く）。
 * 引き継ぎが起きるのは、画面が改めて一覧を読み込むとき。
 */
const TAKEOVER = [NEWER[0]] as const

describe('管理画面の操作可否の再確認: 後の一覧の取得が引き継いだら、待たずに操作できる', () => {
  const duplicate = '[data-testid="permission-group-duplicate-3"]'
  async function slowRetry(lateAnswer: () => Promise<unknown>) {
    server.failGrant = true
    const w = await mountPage(AdminPermissionGroupsPage)
    const release = holdNext(/\/me\/permissions/, lateAnswer)
    await w.find('[data-testid="permission-groups-editable-retry"]').trigger('click')
    await settle()
    server.failGrant = false
    return { w, release }
  }

  it.each(NEWER)('%sが成功したら、複製できる', async (_, newer) => {
    const { w, release } = await slowRetry(async () => ({ data: { canGrantAdminOnlyPermissions: false } }))
    await newer(w)
    expect(enabled(w, duplicate)).toBe(true)
    // 古い再確認の答えは反映しない。
    await release()
    expect(enabled(w, duplicate)).toBe(true)
  })

  it('後の取得が失敗したときも、古い再確認の答えは反映しない', async () => {
    const { w, release } = await slowRetry(async () => ({ data: { canGrantAdminOnlyPermissions: true } }))
    server.failGroups = true
    await reload(w)
    await release()
    expect(w.find(duplicate).exists()).toBe(false)
    expect(w.find('[data-testid="permission-groups-editable-retry"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
  })
})

describe.each(PAGES)('%sの画面の保存後の取り直し: 後の一覧の取得が引き継いだら、待たずに操作できる', (_, page) => {
  it.each(TAKEOVER)('%sが成功したら、保存の進行中が解ける', async (_, newer) => {
    const w = await mountPage(page)
    vm(w).openEdit({ id: 3 })
    await settle()
    // 照合の GET は通し、保存の後の取り直しを遅らせる。
    let release = async () => {}
    boundary.api.mockImplementation(async (url: string, o?: FakeRequest) => {
      const result = await serve(url, o)
      if ((o?.method ?? 'GET') !== 'GET') release = holdNext(LIST)
      return result
    })
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(enabled(w, '[data-testid="pf-cancel"]')).toBe(false)
    await newer(w)
    expect(enabled(w, '[data-testid="pf-cancel"]')).toBe(true)
    await release()
  })
})

describe('管理の割当: 開いた直後の取り直しが遅くても、後の一覧の取得が引き継いだら操作できる', () => {
  it.each(TAKEOVER)('%sが成功したら、割当の保存ボタンが操作できる', async (_, newer) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    vm(w).openEdit({ id: 3 })
    await settle()
    server.stored[2]!.name = '別の場所で改名'
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-cancel"]').trigger('click')
    await settle()
    server.stored[2]!.name = '予定'
    const release = holdNext(LIST)
    await w.find('[data-testid="permission-group-assign-3"]').trigger('click')
    vm(w).assignUserId = 42
    await settle()
    await newer(w)
    expect(enabled(w, '#admin-pg-assign-submit')).toBe(true)
    await release()
    expect(enabled(w, '#admin-pg-assign-submit')).toBe(true)
  })
})
