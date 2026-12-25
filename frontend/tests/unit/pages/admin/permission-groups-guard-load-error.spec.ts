import { reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'

/**
 * CMP-261225-0902（AP-F0。CMP-261211-1354 の実機E2Eの不合格）— 旧管理画面 /admin/permission-groups。
 *
 * 入口ガード（実物の useAdminScopeGuard）が所属一覧を取得できなかったとき、ページはそれを失敗として表示し、
 * 再試行で取り直せること。BE が戻れば再読み込みなしで一覧が出ること。
 *   AP-F0-1 初回表示でガードの取得が失敗したら、本文を空白にせず失敗の表示と再試行ボタンを出す（一覧 API は呼ばない）
 *   AP-F0-2 再試行が成功したら失敗の表示を消し、一覧を出す
 *   AP-F0-3 組織 O1 の一覧を表示中にスコープを T1 へ切り替え、ガードの取得が失敗したら、O1 の一覧を残さず
 *           失敗の表示と再試行を出す。再試行が成功したら T1 の一覧を出す
 */
const apiMock = vi.fn()
const { navigateToMock } = vi.hoisted(() => ({ navigateToMock: vi.fn() }))
const scopeStoreStub = reactive({ current: { type: 'organization', id: '1', name: 'Org 1' } })
/** 所属一覧の取得を失敗させるか（BE 停止の再現）。 */
let affiliationDown = false

mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useScopeStore', () => () => scopeStoreStub)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('navigateTo', () => navigateToMock)
mockNuxtImport('useMyAffiliationLookup', () => () => ({
  findMyAffiliation: vi.fn(async (type: 'team' | 'organization', id: string) => {
    if (affiliationDown) throw new TypeError('Failed to fetch')
    return { slug: `${type}-${id}`, role: 'ADMIN' }
  }),
}))

function groupsOf(scopeType: string, scopeId: number) {
  return [{
    id: scopeId * 100,
    name: `${scopeType}-${scopeId} のグループ`,
    targetRole: 'MEMBER',
    permissions: [],
    createdAt: '2026-12-01T00:00:00Z',
  }]
}

function routeApi(url: string, opts?: { method?: string, query?: { scopeType: string, scopeId: number } }) {
  if (url === '/api/v1/admin/permission-groups' && (!opts?.method || opts.method === 'GET')) {
    return Promise.resolve({ data: groupsOf(opts!.query!.scopeType, opts!.query!.scopeId) })
  }
  if (url.endsWith('/me/permissions')) {
    return Promise.resolve({ data: { canGrantAdminOnlyPermissions: true } })
  }
  return Promise.resolve({ data: [] })
}

const listCalls = () => apiMock.mock.calls.filter(([url, opts]) =>
  url === '/api/v1/admin/permission-groups' && (!opts?.method || opts.method === 'GET'))

async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

describe('pages/admin/permission-groups.vue — 入口ガードの所属一覧の取得失敗（CMP-261225-0902 AP-F0）', () => {
  let consoleError: ReturnType<typeof vi.spyOn>

  beforeEach(() => {
    apiMock.mockReset()
    apiMock.mockImplementation(routeApi)
    navigateToMock.mockReset()
    affiliationDown = false
    scopeStoreStub.current = { type: 'organization', id: '1', name: 'Org 1' }
    // ガードは取得失敗を console.error で残す（握りつぶさない）。テストの出力を汚さないよう受け止めて検める。
    consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
  })

  afterEach(() => {
    consoleError.mockRestore()
  })

  it('AP-F0-1: 初回表示でガードの取得が失敗したら、失敗の表示と再試行ボタンを出し、一覧 API は呼ばない', async () => {
    affiliationDown = true
    const w = await mountSuspended(AdminPermissionGroupsPage)
    await settle()
    expect(w.find('[data-testid="permission-groups-guard-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-groups-guard-retry"]').exists()).toBe(true)
    expect(listCalls()).toHaveLength(0)
    expect(navigateToMock).not.toHaveBeenCalled()
    // 操作（作成ボタン）は出さない
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    expect(consoleError).toHaveBeenCalled()
  })

  it('AP-F0-2: 再試行が成功したら失敗の表示を消し、一覧を出す（再読み込みなしで回復）', async () => {
    affiliationDown = true
    const w = await mountSuspended(AdminPermissionGroupsPage)
    await settle()
    expect(w.find('[data-testid="permission-groups-guard-retry"]').exists()).toBe(true)
    affiliationDown = false
    await w.get('[data-testid="permission-groups-guard-retry"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="permission-groups-guard-error"]').exists()).toBe(false)
    expect(w.text()).toContain('ORGANIZATION-1 のグループ')
    expect(listCalls()).toHaveLength(1)
  })

  it('AP-F0-3: O1 の一覧の表示中に T1 へ切り替えてガードの取得が失敗したら、O1 の一覧を残さず失敗と再試行を出し、再試行で T1 の一覧を出す', async () => {
    const w = await mountSuspended(AdminPermissionGroupsPage)
    await settle()
    expect(w.text()).toContain('ORGANIZATION-1 のグループ')

    affiliationDown = true
    scopeStoreStub.current = { type: 'team', id: '1', name: 'Team 1' }
    await settle()
    expect(w.find('[data-testid="permission-groups-guard-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-groups-guard-retry"]').exists()).toBe(true)
    expect(w.text()).not.toContain('ORGANIZATION-1 のグループ')
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    expect(navigateToMock).not.toHaveBeenCalled()

    affiliationDown = false
    await w.get('[data-testid="permission-groups-guard-retry"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="permission-groups-guard-error"]').exists()).toBe(false)
    expect(w.text()).toContain('TEAM-1 のグループ')
    expect(w.text()).not.toContain('ORGANIZATION-1 のグループ')
    expect(listCalls().at(-1)?.[1]?.query).toEqual({ scopeType: 'TEAM', scopeId: 1 })
  })
})
