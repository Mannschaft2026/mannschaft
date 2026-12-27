/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 結果が分からず直後の再取得にも失敗した書き込みは、後で一覧の取得に成功すれば、
 * どの経路の取得でも次の操作が本当に送られる。
 */
import { defineComponent, h, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import { groupListScopes, resetViewWriteLocks, useViewWriteOperations, viewTargetKeys } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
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
const sent = () => boundary.api.mock.calls
  .map(call => call as [string, { method?: string }?])
  .filter(([, options]) => (options?.method ?? 'GET') !== 'GET')

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useTeamStore().myTeams = [{ id: 7, role: 'ADMIN', slug: 'team-1' }] as never
  useScopeStore().setTeamScope(7, 'テストチーム')
  vi.stubGlobal('confirm', () => true)
})

const mountPage = async () => {
  const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
interface Vm {
  assignUserId: number | null
  openAssign: (g: { id: number }) => void
}

const operations = {
  複製: async (w: Page) => {
    await w.find('[data-testid="permission-group-duplicate-3"]').trigger('click')
    await settle()
  },
  削除: async (w: Page) => {
    await w.find('[data-testid="permission-group-delete-3"]').trigger('click')
    await settle()
  },
  割当追加: async (w: Page) => {
    const vm = w.vm as unknown as Vm
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    await settle()
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()
  },
}

/** 失敗した一覧を、後で取得し直す経路。戻り値は以後操作する画面。 */
const routes = {
  手動の再試行: async (w: Page) => {
    await w.find('[data-testid="permission-groups-load-retry"]').trigger('click')
    await settle()
    return w
  },
  '画面を開き直した初回の取得': async (w: Page) => {
    w.unmount()
    return mountPage()
  },
  '別の書き込みの完了による自動の取り直し': async (w: Page) => {
    await otherWrite()
    await settle()
    return w
  },
}

/** 別の画面で、同じ一覧を変える書き込みをする。画面より先にマウントしておく。 */
let otherWrite: () => Promise<void>
async function mountOtherScreen() {
  const scope = { type: 'team', id: 7 } as const
  await mountSuspended(defineComponent({
    setup() {
      const writes = useViewWriteOperations({
        reloading: () => false, reloadSince: async () => 'applied', scope: () => scope,
        listScopes: () => groupListScopes('team', 7),
      })
      otherWrite = () => writes.run({
        target: viewTargetKeys.groupCreate(scope), hold: 'write', effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, sendable: () => 'target',
        write: async () => {}, onSuccess: () => {}, onFailure: () => {},
      })
      return () => h('div')
    },
  }))
}

const cases = Object.keys(operations).flatMap(op => Object.keys(routes).map(route => [op, route] as const))

describe('結果不明 × 直後の再取得失敗 × あとの取得成功', () => {
  it.each(cases)('%s × %s: もう一度操作すると送られる', async (op, route) => {
    await mountOtherScreen()
    let w = await mountPage()
    server.rejectOnce = [503, 'COMMON_999']
    server.failGroupsAfterWrite = true
    await operations[op as keyof typeof operations](w)
    expect(sent()).toHaveLength(1)
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)

    server.failGroupsAfterWrite = false
    server.failGroups = false
    w = await routes[route as keyof typeof routes](w)
    await operations[op as keyof typeof operations](w)
    expect(sent()).toHaveLength(2)
  })
})
