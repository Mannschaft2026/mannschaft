/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 管理画面の進行中の状態は、現在のスコープの操作にだけ紐付ける。切替前のスコープの
 * 通信が遅れても・失敗しても、切替先の操作を止めない。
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
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn(), find: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useMyAffiliationLookup', () => () => ({ findMyAffiliation: boundary.find }))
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

/**
 * 値を持たない画面からの書き換え。対象のロックが残り、次に使う画面が取り直す。画面より先にマウントしておく。
 */
let rewriteElsewhere: (groupId: number) => Promise<void>
async function mountOtherScreen() {
  const scope = { type: 'team', id: 7 } as const
  await mountSuspended(defineComponent({
    setup() {
      const writes = useViewWriteOperations({
        reloading: () => false, reloadSince: async () => 'applied', scope: () => scope,
        listScopes: () => groupListScopes('team', 7),
      })
      rewriteElsewhere = groupId => writes.run({
        target: viewTargetKeys.group(scope, groupId), hold: 'foreign', effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, sendable: () => 'target',
        write: async () => {}, onSuccess: () => {}, onFailure: () => {},
      })
      return () => h('div')
    },
  }))
}

function held() {
  let answer!: () => void
  let fail!: () => void
  const promise = new Promise<void>((resolve, reject) => {
    answer = resolve
    fail = () => reject(Object.assign(new Error('fetch failed'), { name: 'FetchError' }))
  })
  // 待つ側がいない失敗を未処理扱いにしない（失敗は偽の BE を通して画面に届く）。
  promise.catch((error: unknown) => error)
  return { promise, answer, fail }
}

async function mountPage() {
  await mountOtherScreen()
  const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
const duplicate = async (w: Page, id: number) => {
  await w.find(`[data-testid="permission-group-duplicate-${id}"]`).trigger('click')
  await settle()
}
const sent = () => server.writes.filter(write => write.url.includes('duplicate')).map(write => write.url)
async function switchScope(id: number) {
  useScopeStore().setTeamScope(id, `チーム${id}`)
  await settle()
}

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  boundary.find.mockReset().mockResolvedValue({ slug: 'team-a', role: 'ADMIN' })
  vi.stubGlobal('confirm', () => true)
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
})

const operations = {
  '操作可否の再確認': async (w: Page, hold: Promise<void>) => {
    boundary.find.mockImplementationOnce(() => hold.then(() => ({ slug: 'team-a', role: 'ADMIN' })))
    await w.find('[data-testid="permission-groups-editable-retry"]').trigger('click')
  },
  '複製の前の照合': async (w: Page, hold: Promise<void>) => {
    server.holdGroups = hold
    await duplicate(w, 3)
  },
  '書き換えられた行の取り直し(複製)': async (w: Page, hold: Promise<void>) => {
    await rewriteElsewhere(1)
    await settle()
    server.holdGroups = hold
    await duplicate(w, 1)
  },
  '書き換えられた行の取り直し(割当ダイアログ)': async (w: Page, hold: Promise<void>) => {
    await rewriteElsewhere(1)
    await settle()
    server.holdGroups = hold
    ;(w.vm as unknown as { openAssign: (g: { id: number }) => void }).openAssign({ id: 1 })
  },
}
const outcomes = ['成功', '失敗', '遅延'] as const
const cases = Object.keys(operations).flatMap(op => outcomes.map(outcome => [op, outcome] as const))

describe('管理画面: スコープの切り替え × 切替前の通信', () => {
  it.each(cases)('%s × %s: 切替先で操作できる', async (op, outcome) => {
    if (op === '操作可否の再確認') boundary.find.mockRejectedValueOnce(new Error('down'))
    const w = await mountPage()
    const old = held()
    await operations[op as keyof typeof operations](w, old.promise)
    await settle()
    const before = sent().length
    await switchScope(8)
    if (outcome === '成功') old.answer()
    if (outcome === '失敗') old.fail()
    await settle()
    await duplicate(w, 3)
    expect(sent()).toHaveLength(before + 1)
  })

  it('切り替えて戻った行は、前の取り直しが終わらなくても操作できる', async () => {
    const w = await mountPage()
    const old = held()
    await operations['書き換えられた行の取り直し(複製)'](w, old.promise)
    await switchScope(8)
    await switchScope(7)
    await duplicate(w, 1)
    expect(sent()).toHaveLength(1)
  })
})
