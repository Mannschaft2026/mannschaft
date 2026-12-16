import { reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'

/**
 * CMP-261211-1354（マスター裁定 2026-12-15・検分指摘）— 管理画面 /admin/permission-groups。
 *
 *   AC-FE1 権限グループの作成・編集・複製・割当・削除は、スコープの ADMIN 本人（BE の canGrantAdminOnlyPermissions）だけに出す。
 *          副管理者（DEPUTY_ADMIN）・SYSTEM_ADMIN 兼任者には操作 UI を出さず、閲覧専用であることを注記する
 *   AC-FE2 作成・編集で選べる権限は直書きの一覧ではなく権限カタログ API（GET /api/v1/permissions）由来。
 *          保存は BE の PermissionGroupRequest（name・targetRole・permissionIds）で送る
 */
const apiMock = vi.fn()
const notificationMock = { success: vi.fn(), error: vi.fn() }
const scopeStoreStub = reactive({ current: { type: 'team', id: '12', name: 'Team 12' } })
let canGrant = false

mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useScopeStore', () => () => scopeStoreStub)
mockNuxtImport('useNotification', () => () => notificationMock)
// 入口ガード（useAdminScopeGuard('DEPUTY_ADMIN')）は admin-pages-guard.spec.ts で検査する。
mockNuxtImport('useAdminScopeGuard', async () => {
  const { ref } = await import('vue')
  return () => ({ ready: ref(true) })
})
mockNuxtImport('useMyAffiliationLookup', () => () => ({
  findMyAffiliation: vi.fn(async () => ({ slug: 'team-12', role: canGrant ? 'ADMIN' : 'DEPUTY_ADMIN' })),
}))

const GROUP = {
  id: 5,
  name: 'シフト係',
  description: null,
  targetRole: 'DEPUTY_ADMIN',
  permissions: ['MANAGE_SHIFTS'],
  memberCount: 2,
  createdAt: '2026-12-01T00:00:00Z',
}
const CATALOG = [
  { id: 101, name: 'MANAGE_SHIFTS', displayName: 'シフト管理', scope: 'TEAM', assignableTargetRoles: ['DEPUTY_ADMIN', 'MEMBER'] },
  { id: 102, name: 'MANAGE_CHARTS', displayName: 'カルテ管理', scope: 'TEAM', assignableTargetRoles: ['DEPUTY_ADMIN', 'MEMBER'] },
]

function routeApi(url: string, opts?: { method?: string }) {
  if (url === '/api/v1/admin/permission-groups' && (!opts?.method || opts.method === 'GET')) {
    return Promise.resolve({ data: [GROUP] })
  }
  if (url.startsWith('/api/v1/teams/team-12/me/permissions')) {
    return Promise.resolve({
      data: { roleName: canGrant ? 'ADMIN' : 'DEPUTY_ADMIN', permissions: [], scopeAdmin: canGrant, canGrantAdminOnlyPermissions: canGrant },
    })
  }
  if (url.startsWith('/api/v1/permissions')) {
    return Promise.resolve({ data: CATALOG })
  }
  return Promise.resolve({ data: {} })
}

async function mountPage() {
  const w = await mountSuspended(AdminPermissionGroupsPage)
  await flushPromises()
  await flushPromises()
  return w
}

describe('pages/admin/permission-groups.vue — ADMIN 専用の操作と権限カタログ（CMP-261211-1354）', () => {
  beforeEach(() => {
    apiMock.mockReset()
    apiMock.mockImplementation(routeApi)
    notificationMock.success.mockReset()
    notificationMock.error.mockReset()
    scopeStoreStub.current = { type: 'team', id: '12', name: 'Team 12' }
  })

  it('AC-FE1: 副管理者には一覧だけを出し、作成・編集・複製・割当・削除の操作は出さず、閲覧専用の注記を出す', async () => {
    canGrant = false
    const w = await mountPage()
    expect(w.text()).toContain('シフト係')
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    for (const op of ['edit', 'duplicate', 'assign', 'delete']) {
      expect(w.find(`[data-testid="permission-group-${op}-5"]`).exists(), op).toBe(false)
    }
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(true)
  })

  it('AC-FE1: スコープの ADMIN 本人には作成・編集・複製・割当・削除の操作を出し、注記は出さない', async () => {
    canGrant = true
    const w = await mountPage()
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(true)
    for (const op of ['edit', 'duplicate', 'assign', 'delete']) {
      expect(w.find(`[data-testid="permission-group-${op}-5"]`).exists(), op).toBe(true)
    }
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(false)
  })

  it('AC-FE2: 作成ダイアログの権限は権限カタログ API 由来で、直書きの権限キー（post.create 等）は出さない', async () => {
    canGrant = true
    const w = await mountPage()
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(apiMock.mock.calls.some(([url]) => String(url).startsWith('/api/v1/permissions'))).toBe(true)
    const body = document.body.innerHTML
    expect(body).toContain('data-testid="permission-option-101"')
    expect(body).toContain('data-testid="permission-option-102"')
    expect(body).not.toContain('post.create')
    expect(body).not.toContain('perm-create-post')
    w.unmount()
  })

  it('アリシゼーション #6: 表示中のグループがどのチーム／組織のものかを見出しに出す', async () => {
    canGrant = false
    const w = await mountPage()
    expect(w.get('[data-testid="permission-groups-scope-name"]').text()).toContain('Team 12')
    scopeStoreStub.current = { type: 'organization', id: '34', name: 'Org 34' }
    await flushPromises()
    expect(w.get('[data-testid="permission-groups-scope-name"]').text()).toContain('Org 34')
  })

  it('アリシゼーション #5: 操作ボタンは文字の途中で折り返さない（whitespace-nowrap）', async () => {
    canGrant = true
    const w = await mountPage()
    for (const op of ['edit', 'duplicate', 'assign', 'delete']) {
      expect(w.get(`[data-testid="permission-group-${op}-5"]`).classes(), op).toContain('whitespace-nowrap')
    }
  })
})
