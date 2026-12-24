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
 *   Codex指摘2 操作可否の確認（/me/permissions）が通信断・5xx で失敗したときは、閲覧専用（＝権限なし）に倒さず
 *          取得失敗として理由と再試行ボタンを出し、確認できるまで操作は出さない。403/404（権限なし）は閲覧専用のまま
 *   Codex3回目2 スコープを切り替えたら編集・割当ダイアログと入力・対象を捨て、切替前に始めたカタログ取得の応答も捨てる
 *   Codex3回目3 一覧 API が失敗したら空表示や切替前の一覧を出さず、一覧の取得失敗と再試行（load）を出す
 *   Codex4回目2 保存・割当・複製・削除の応答待ちにスコープを切り替えたら、切替前の応答で切替先のダイアログ・一覧に触れない
 *   Codex指摘3 権限を 1 件も選んでいない（カタログに無い ID だけの選択を含む）ときは保存できない（BE の @NotEmpty で 400 になるため）
 */
const apiMock = vi.fn()
const notificationMock = { success: vi.fn(), error: vi.fn() }
const scopeStoreStub = reactive({ current: { type: 'team', id: '12', name: 'Team 12' } })
let canGrant = false
/** /me/permissions の応答を差し替える（undefined なら canGrant に従う正常応答）。 */
let mePermissionsFailure: (() => Promise<never>) | undefined
/** 一覧 API の応答を差し替える（undefined なら [GROUP]）。 */
let listFailure: (() => Promise<never>) | undefined
/** 権限カタログ API の応答を差し替える（undefined なら CATALOG）。 */
let catalogImpl: (() => Promise<unknown>) | undefined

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

/** 変更系（POST・PUT・PATCH・DELETE）の応答を差し替える（undefined なら成功）。 */
let mutationImpl: ((url: string, method: string) => Promise<unknown>) | undefined

function routeApi(url: string, opts?: { method?: string, onResponse?: (ctx: unknown) => void }) {
  // この spec は範囲外機能を開放した状態で確かめる（閉鎖中の出し分けは permission-groups.closure.spec.ts。陣 A4-7 T8a）。
  opts?.onResponse?.({ response: { headers: new Headers({ 'X-Extended-Scope-View': 'OPEN' }) } })
  if (mutationImpl && opts?.method && opts.method !== 'GET') {
    return mutationImpl(url, opts.method)
  }
  if (url === '/api/v1/admin/permission-groups' && (!opts?.method || opts.method === 'GET')) {
    if (listFailure) return listFailure()
    return Promise.resolve({ data: [GROUP] })
  }
  if (url.endsWith('/me/permissions')) {
    if (mePermissionsFailure) return mePermissionsFailure()
    return Promise.resolve({
      data: { roleName: canGrant ? 'ADMIN' : 'DEPUTY_ADMIN', permissions: [], scopeAdmin: canGrant, canGrantAdminOnlyPermissions: canGrant },
    })
  }
  if (url.startsWith('/api/v1/permissions')) {
    if (catalogImpl) return catalogImpl()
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
    mePermissionsFailure = undefined
    listFailure = undefined
    catalogImpl = undefined
    mutationImpl = undefined
    useFeatureFlagStore().closureState = 'open'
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

  it.each([
    ['5xx', () => Promise.reject(Object.assign(new Error('Server Error'), { statusCode: 503 }))],
    ['通信断', () => Promise.reject(Object.assign(new TypeError('Failed to fetch'), { name: 'TypeError' }))],
  ])('Codex指摘2: 操作可否の確認が %s で失敗したら閲覧専用に倒さず、取得失敗の理由と再試行を出して操作は隠す', async (_label, failure) => {
    canGrant = true
    mePermissionsFailure = failure
    const w = await mountPage()
    expect(w.text()).toContain('シフト係')
    expect(w.find('[data-testid="permission-groups-editable-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-groups-editable-retry"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    for (const op of ['edit', 'duplicate', 'assign', 'delete']) {
      expect(w.find(`[data-testid="permission-group-${op}-5"]`).exists(), op).toBe(false)
    }
  })

  /** 同じスコープのまま一覧を取り直す。 */
  async function reload(w: Awaited<ReturnType<typeof mountPage>>) {
    await (w.vm as unknown as { load: () => Promise<void> }).load()
    await flushPromises()
  }
  const OPERATIONS = ['edit', 'duplicate', 'assign', 'delete']

  it('一覧の取り直しで ADMIN でなくなっていれば、操作を消す（開いていたダイアログも閉じる）', async () => {
    canGrant = true
    const w = await mountPage()
    await w.get('[data-testid="permission-group-edit-5"]').trigger('click')
    await flushPromises()
    canGrant = false
    await reload(w)
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    for (const op of OPERATIONS) expect(w.find(`[data-testid="permission-group-${op}-5"]`).exists(), op).toBe(false)
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(true)
    expect(document.body.querySelector('[data-testid="pf-submit"]')).toBeNull()
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
  })

  it('複製の後の取り直しでも、操作可否を取り直す', async () => {
    canGrant = true
    const w = await mountPage()
    mutationImpl = () => {
      canGrant = false
      return Promise.resolve({ data: {} })
    }
    await w.get('[data-testid="permission-group-duplicate-5"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(w.find('[data-testid="permission-group-edit-5"]').exists()).toBe(false)
  })

  it('一覧の取り直しで ADMIN になっていれば、操作を出す', async () => {
    canGrant = false
    const w = await mountPage()
    canGrant = true
    await reload(w)
    for (const op of OPERATIONS) expect(w.find(`[data-testid="permission-group-${op}-5"]`).exists(), op).toBe(true)
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(false)
  })

  it('取り直しで操作可否の確認に失敗したら、操作を出さず取得失敗を示す', async () => {
    canGrant = true
    const w = await mountPage()
    mePermissionsFailure = () => Promise.reject(Object.assign(new Error('Server Error'), { statusCode: 500 }))
    await reload(w)
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-group-edit-5"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-groups-editable-error"]').exists()).toBe(true)
  })

  it('Codex指摘2: 再試行で確認できたら操作を出し、取得失敗の表示を消す', async () => {
    canGrant = true
    mePermissionsFailure = () => Promise.reject(Object.assign(new Error('Server Error'), { statusCode: 500 }))
    const w = await mountPage()
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    mePermissionsFailure = undefined
    await w.get('[data-testid="permission-groups-editable-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(w.find('[data-testid="permission-groups-editable-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-group-edit-5"]').exists()).toBe(true)
  })

  it.each([403, 404])('Codex指摘2: 操作可否の確認が %s（権限なし）なら取得失敗ではなく閲覧専用の注記を出す', async (status) => {
    canGrant = false
    mePermissionsFailure = () => Promise.reject(Object.assign(new Error('denied'), { statusCode: status }))
    const w = await mountPage()
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-groups-editable-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
  })

  it('Codex指摘2: 副管理者（確認は成功・権限なし）は取得失敗を出さず閲覧専用の注記だけを出す', async () => {
    canGrant = false
    const w = await mountPage()
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(true)
    expect(w.find('[data-testid="permission-groups-editable-error"]').exists()).toBe(false)
  })

  it('Codex指摘3: 権限を 1 件も選んでいないときは保存ボタンを押せず、1 件選ぶと押せる', async () => {
    canGrant = true
    const w = await mountPage()
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await flushPromises()
    await flushPromises()
    const name = document.querySelector<HTMLInputElement>('[data-testid="admin-pg-name"]')
    expect(name).not.toBeNull()
    name!.value = '新しいグループ'
    name!.dispatchEvent(new Event('input'))
    await flushPromises()
    const save = () => document.querySelector<HTMLButtonElement>('form button[type="submit"]')
    expect(save()).not.toBeNull()
    expect(save()!.disabled).toBe(true)
    document.querySelector<HTMLInputElement>('[data-testid="permission-option-101"] input')!.click()
    await flushPromises()
    expect(save()!.disabled).toBe(false)
    w.unmount()
  })

  it('Codex3回目2: 編集ダイアログを開いたままスコープを切り替えると、ダイアログと入力を捨て、切替前のグループへ保存しない', async () => {
    canGrant = true
    const w = await mountPage()
    await w.get('[data-testid="permission-group-edit-5"]').trigger('click')
    await flushPromises()
    await flushPromises()
    const name = document.querySelector<HTMLInputElement>('[data-testid="admin-pg-name"]')
    expect(name?.value).toBe('シフト係')
    scopeStoreStub.current = { type: 'organization', id: '34', name: 'Org 34' }
    await flushPromises()
    await flushPromises()
    await flushPromises()
    expect(document.querySelector('[data-testid="admin-pg-name"]'), '切替後に編集ダイアログが残らない').toBeNull()
    // 切替先で作成を開くと、切替前の入力（名前）は残っていない
    await w.get('[data-testid="permission-group-create"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(document.querySelector<HTMLInputElement>('[data-testid="admin-pg-name"]')?.value).toBe('')
    expect(apiMock.mock.calls.some(([url, o]) => String(url) === '/api/v1/admin/permission-groups/5'
      && (o as { method?: string } | undefined)?.method === 'PUT')).toBe(false)
    w.unmount()
  })

  it('Codex3回目2: 切替前に始めたカタログ取得の応答が後から届いても、切替先のカタログを上書きしない', async () => {
    canGrant = true
    let resolveOld: (v: unknown) => void = () => {}
    catalogImpl = () => new Promise((resolve) => { resolveOld = resolve })
    const w = await mountPage()
    await w.get('[data-testid="permission-group-create"]').trigger('click')
    await flushPromises()
    scopeStoreStub.current = { type: 'organization', id: '34', name: 'Org 34' }
    await flushPromises()
    await flushPromises()
    await flushPromises()
    catalogImpl = () => Promise.resolve({ data: [
      { id: 201, name: 'MANAGE_CHARTS', displayName: 'カルテ管理', scope: 'ORGANIZATION', assignableTargetRoles: ['DEPUTY_ADMIN', 'MEMBER'] },
    ] })
    await w.get('[data-testid="permission-group-create"]').trigger('click')
    await flushPromises()
    await flushPromises()
    resolveOld({ data: CATALOG })
    await flushPromises()
    await flushPromises()
    const body = document.body.innerHTML
    expect(body).toContain('data-testid="permission-option-201"')
    expect(body).not.toContain('data-testid="permission-option-101"')
    w.unmount()
  })

  it('Codex3回目3: 一覧 API が失敗したら空表示を出さず、一覧の取得失敗と再試行を出し、再試行で一覧を出す', async () => {
    canGrant = true
    listFailure = () => Promise.reject(Object.assign(new Error('Server Error'), { statusCode: 500 }))
    const w = await mountPage()
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
    expect(w.text()).not.toContain(w.vm.$t('adminConsole.permissionGroups.empty'))
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    listFailure = undefined
    await w.get('[data-testid="permission-groups-load-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(false)
    expect(w.text()).toContain('シフト係')
  })

  it('Codex3回目3: スコープ切替後に一覧 API が失敗したら、切替前の一覧を新しいスコープの見出しの下に出さない', async () => {
    canGrant = true
    const w = await mountPage()
    expect(w.text()).toContain('シフト係')
    listFailure = () => Promise.reject(Object.assign(new Error('Server Error'), { statusCode: 503 }))
    scopeStoreStub.current = { type: 'organization', id: '34', name: 'Org 34' }
    await flushPromises()
    await flushPromises()
    await flushPromises()
    expect(w.text()).not.toContain('シフト係')
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
  })

  const listCalls = () => apiMock.mock.calls.filter(([url, o]) => url === '/api/v1/admin/permission-groups'
    && (!(o as { method?: string } | undefined)?.method || (o as { method?: string }).method === 'GET')).length

  async function switchToOrg() {
    scopeStoreStub.current = { type: 'organization', id: '34', name: 'Org 34' }
    await flushPromises()
    await flushPromises()
    await flushPromises()
  }

  it('Codex4回目2: 保存の応答待ちにスコープを切り替えたら、切替前の応答で切替先の作成フォームを閉じず一覧も取り直さない', async () => {
    canGrant = true
    let resolveSave: (v: unknown) => void = () => {}
    const w = await mountPage()
    await w.get('[data-testid="permission-group-edit-5"]').trigger('click')
    await flushPromises()
    await flushPromises()
    mutationImpl = () => new Promise((resolve) => { resolveSave = resolve })
    document.querySelector<HTMLButtonElement>('form button[type="submit"]')!.click()
    await flushPromises()
    await switchToOrg()
    await w.get('[data-testid="permission-group-create"]').trigger('click')
    await flushPromises()
    await flushPromises()
    const name = document.querySelector<HTMLInputElement>('[data-testid="admin-pg-name"]')!
    name.value = '切替先の入力'
    name.dispatchEvent(new Event('input'))
    await flushPromises()
    const listsBefore = listCalls()
    resolveSave({ data: GROUP })
    await flushPromises()
    await flushPromises()
    expect(document.querySelector<HTMLInputElement>('[data-testid="admin-pg-name"]')?.value, '切替先のフォームが開いたまま').toBe('切替先の入力')
    expect(listCalls(), '切替前の応答で一覧を取り直さない').toBe(listsBefore)
    expect(notificationMock.success).not.toHaveBeenCalled()
    w.unmount()
  })

  it('Codex4回目2: 割当の応答待ちにスコープを切り替えたら、切替前の応答で切替先の割当ダイアログを閉じない', async () => {
    canGrant = true
    let resolveAssign: (v: unknown) => void = () => {}
    const w = await mountPage()
    const vm = w.vm as unknown as { assignUserId: number | null }
    await w.get('[data-testid="permission-group-assign-5"]').trigger('click')
    await flushPromises()
    vm.assignUserId = 7
    await flushPromises()
    mutationImpl = () => new Promise((resolve) => { resolveAssign = resolve })
    const assignButton = () => [...document.querySelectorAll<HTMLButtonElement>('button')]
      .find(b => b.textContent?.trim() === w.vm.$t('adminConsole.permissionGroups.assign') && !b.closest('[data-testid]'))
    assignButton()!.click()
    await flushPromises()
    await switchToOrg()
    await w.get('[data-testid="permission-group-assign-5"]').trigger('click')
    await flushPromises()
    expect(document.querySelector('#admin-pg-assign-user'), '前提: 切替先の割当ダイアログが開いている').not.toBeNull()
    resolveAssign({})
    await flushPromises()
    await flushPromises()
    expect(document.querySelector('#admin-pg-assign-user'), '切替先の割当ダイアログが開いたまま').not.toBeNull()
    expect(notificationMock.success).not.toHaveBeenCalled()
    w.unmount()
  })

  it.each(['duplicate', 'delete'] as const)('Codex4回目2: %s の応答待ちにスコープを切り替えたら、切替前の応答で切替先の一覧を取り直さない', async (op) => {
    canGrant = true
    vi.stubGlobal('confirm', vi.fn(() => true))
    let resolveOp: (v: unknown) => void = () => {}
    const w = await mountPage()
    mutationImpl = () => new Promise((resolve) => { resolveOp = resolve })
    await w.get(`[data-testid="permission-group-${op}-5"]`).trigger('click')
    await flushPromises()
    await switchToOrg()
    const listsBefore = listCalls()
    resolveOp({})
    await flushPromises()
    await flushPromises()
    expect(listCalls()).toBe(listsBefore)
    expect(notificationMock.success).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })
})
