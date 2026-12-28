// @vitest-environment happy-dom
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { effectScope, reactive, nextTick, ref, type EffectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const apiMock = vi.fn()
vi.mock('~/composables/useApi', () => ({ useApi: () => apiMock }))

const auth = reactive({ user: null as { id: string } | null, isAuthenticated: false, loadFromStorage: vi.fn() })
mockNuxtImport('useAuthStore', () => () => auth)
const { useRoleAccess: createRoleAccess } = await import('./useRoleAccess')
const scopes: EffectScope[] = []
function useRoleAccess(...args: Parameters<typeof createRoleAccess>) {
  const scope = effectScope()
  scopes.push(scope)
  return scope.run(() => createRoleAccess(...args))!
}
afterEach(() => { for (const scope of scopes.splice(0)) scope.stop() })

function deferred<T = unknown>() {
  let resolve: (value: T) => void = () => {}
  let reject: (reason?: unknown) => void = () => {}
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

function perms(roleName: string, flags: { scopeAdmin?: boolean; canCreateVoteSession?: boolean; canManageReservations?: boolean } = {}) {
  return { data: { roleName, permissions: [`perm.${roleName}`], ...flags } }
}

/**
 * `useRoleAccess.loadPermissions` の「最後の要求が勝つ」検証（CMP-261001-0835 検分修繕2）。
 * 古い応答が後から返っても roleName / 権限を上書きしないこと、戻り値 `{ ok }` の意味
 * （取得成否）を保つことを確認する。
 */
describe('useRoleAccess.loadPermissions（最後の要求が勝つ）', () => {
  beforeEach(() => {
    auth.user = null
    apiMock.mockReset()
  })

  it('成功すると roleName / permissions が反映され ok: true を返す', async () => {
    apiMock.mockResolvedValue(perms('ADMIN'))
    const { roleName, permissions, loadPermissions } = useRoleAccess('team', 'team-a')

    await expect(loadPermissions()).resolves.toEqual({ ok: true })

    expect(roleName.value).toBe('ADMIN')
    expect(permissions.value).toEqual(['perm.ADMIN'])
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/me/permissions')
  })

  it.each([
    ['ADMIN', true, true, true],
    ['DEPUTY_ADMIN', false, true, true],
    ['DEPUTY_ADMIN', false, false, false],
    ['SYSTEM_ADMIN', false, true, true],
    ['SYSTEM_ADMIN', false, false, false],
    ['MEMBER', false, false, false],
    ['ADMIN', true, undefined, true],
    ['DEPUTY_ADMIN', false, undefined, false],
    ['SYSTEM_ADMIN', false, undefined, false],
    ['ADMIN', true, false, false],
  ] as const)('投票作成の表示ロール%s、scopeAdmin=%s、API判定=%sは%sになる', async (role, scopeAdmin, capability, expected) => {
    apiMock.mockResolvedValue(perms(role, { scopeAdmin, canCreateVoteSession: capability }))
    const access = useRoleAccess('team', 'team-a')

    expect(access.canCreateVoteSession.value).toBe(false)
    await access.loadPermissions()

    expect(access.canCreateVoteSession.value).toBe(expected)
  })

  it.each([
    [true, true],
    [false, false],
    [undefined, null],
  ] as const)('予約の管理可否（CMP-261225-0240）: API の canManageReservations=%s は %s として公開する', async (value, expected) => {
    apiMock.mockResolvedValue(perms('ADMIN', { scopeAdmin: true, canManageReservations: value }))
    const access = useRoleAccess('team', 'team-a')
    expect(access.canManageReservationsFromApi.value).toBeNull()
    await access.loadPermissions()
    expect(access.canManageReservationsFromApi.value).toBe(expected)
  })

  it('予約の管理可否（CMP-261225-0240）: 取得失敗・scope 切替で以前の値を捨てる', async () => {
    apiMock.mockResolvedValueOnce(perms('ADMIN', { canManageReservations: true }))
      .mockRejectedValueOnce(new Error('failed'))
      .mockResolvedValueOnce(perms('ADMIN', { canManageReservations: true }))
    const slug = ref('team-a')
    const access = useRoleAccess('team', slug, { watchScope: false })
    await access.loadPermissions()
    expect(access.canManageReservationsFromApi.value).toBe(true)
    await access.loadPermissions()
    expect(access.canManageReservationsFromApi.value).toBeNull()
    await access.loadPermissions()
    slug.value = 'team-b'
    expect(access.canManageReservationsFromApi.value).toBeNull()
  })

  it('同じscopeの資格再取得中と失敗後は以前の投票作成許可を使わない', async () => {
    const refresh = deferred<ReturnType<typeof perms>>()
    apiMock.mockResolvedValueOnce(perms('SYSTEM_ADMIN', { canCreateVoteSession: true }))
      .mockReturnValueOnce(refresh.promise)
    const access = useRoleAccess('organization', 'org-a')
    await access.loadPermissions()
    expect(access.canCreateVoteSession.value).toBe(true)

    const pending = access.loadPermissions()
    expect(access.canCreateVoteSession.value).toBe(false)
    refresh.reject(new Error('refresh failed'))
    await expect(pending).resolves.toMatchObject({ ok: false })
    expect(access.canCreateVoteSession.value).toBe(false)
  })

  it('一連取得を呼び出し元で管理するときはスコープ変更による自動取得を止められる', async () => {
    apiMock.mockResolvedValue(perms('ADMIN'))
    const slug = ref('team-a')
    const { loadPermissions, canCreateVoteSession } = useRoleAccess('team', slug, { watchScope: false })
    await loadPermissions()
    expect(canCreateVoteSession.value).toBe(true)
    slug.value = 'team-b'
    expect(canCreateVoteSession.value).toBe(false)
    await nextTick()
    expect(apiMock).toHaveBeenCalledTimes(1)
    await loadPermissions()
    expect(apiMock).toHaveBeenLastCalledWith('/api/v1/teams/team-b/me/permissions')
    expect(canCreateVoteSession.value).toBe(true)
  })

  it('scope切替直後に旧ADMIN権限を消し、新scope取得失敗でも復活しない', async () => {
    const next = deferred<ReturnType<typeof perms>>()
    apiMock.mockResolvedValueOnce(perms('ADMIN', { canCreateVoteSession: true })).mockReturnValueOnce(next.promise)
    const slug = ref('team-a')
    const access = useRoleAccess('team', slug)
    await access.loadPermissions()
    expect(access.isAdmin.value).toBe(true)
    expect(access.canCreateVoteSession.value).toBe(true)
    slug.value = 'team-b'
    expect(access.roleName.value).toBeNull()
    expect(access.permissions.value).toEqual([])
    expect(access.roleResolved.value).toBe(false)
    expect(access.canCreateVoteSession.value).toBe(false)
    next.reject(new Error('new scope failed'))
    await vi.waitFor(() => expect(access.roleLoadFailed.value).toBe(true))
    expect(access.isAdmin.value).toBe(false)
    expect(access.canCreateVoteSession.value).toBe(false)
  })

  it('本人切替で旧応答と権限を破棄しログアウト時は再取得しない', async () => {
    auth.user = { id: 'viewer-a' }
    const old = deferred<ReturnType<typeof perms>>()
    const current = deferred<ReturnType<typeof perms>>()
    apiMock.mockReturnValueOnce(old.promise).mockReturnValueOnce(current.promise)
    const access = useRoleAccess('team', 'team-a')
    const first = access.loadPermissions()
    auth.user = { id: 'viewer-b' }
    expect(access.roleName.value).toBeNull()
    current.resolve(perms('SUPPORTER', { canCreateVoteSession: false }))
    await vi.waitFor(() => expect(access.roleName.value).toBe('SUPPORTER'))
    old.resolve(perms('ADMIN', { canCreateVoteSession: true }))
    await first
    expect(access.roleName.value).toBe('SUPPORTER')
    expect(access.canCreateVoteSession.value).toBe(false)
    auth.user = null
    expect(access.roleName.value).toBeNull()
    expect(access.canCreateVoteSession.value).toBe(false)
    expect(apiMock).toHaveBeenCalledTimes(2)
  })

  it('失敗すると roleName=null・ok: false を返す（後方互換）', async () => {
    apiMock.mockRejectedValue(new Error('boom'))
    const { roleName, loadPermissions } = useRoleAccess('organization', 'org-a')

    const result = await loadPermissions()

    expect(result.ok).toBe(false)
    expect(roleName.value).toBeNull()
  })

  it('同一スコープで古い応答が新しい応答の後に返っても、新しい結果が残る', async () => {
    const first = deferred<ReturnType<typeof perms>>()
    const second = deferred<ReturnType<typeof perms>>()
    apiMock.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
    const { roleName, permissions, loading, loadPermissions } = useRoleAccess('team', 'team-a')

    const p1 = loadPermissions()
    const p2 = loadPermissions()
    second.resolve(perms('GUEST'))
    await p2
    expect(roleName.value).toBe('GUEST')

    first.resolve(perms('SUPPORTER'))
    await p1

    expect(roleName.value).toBe('GUEST')
    expect(permissions.value).toEqual(['perm.GUEST'])
    expect(loading.value).toBe(false)
  })

  it('古い要求の失敗が後から返っても新しい結果を消さず、古い要求の呼び出し元にも最新要求の成否を返す', async () => {
    const first = deferred<ReturnType<typeof perms>>()
    apiMock.mockReturnValueOnce(first.promise).mockResolvedValueOnce(perms('MEMBER'))
    const { roleName, loadPermissions } = useRoleAccess('team', 'team-a')

    const p1 = loadPermissions()
    await loadPermissions()
    first.reject(new Error('stale failure'))

    await expect(p1).resolves.toEqual({ ok: true })
    expect(roleName.value).toBe('MEMBER')
  })

  it('スコープ遷移後に旧スコープの応答が返っても roleName を上書きしない', async () => {
    const oldScope = deferred<ReturnType<typeof perms>>()
    const newScope = deferred<ReturnType<typeof perms>>()
    apiMock.mockImplementation((url: string) =>
      url.includes('/team-a/') ? oldScope.promise : newScope.promise)
    const slug = ref('team-a')
    const { roleName, loadPermissions } = useRoleAccess('team', slug)

    const pOld = loadPermissions()
    slug.value = 'team-b'
    await nextTick()
    // useRoleAccess は scopeId の watch で新スコープの取得を自動で始める。
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-b/me/permissions')

    newScope.resolve(perms('MEMBER'))
    await vi.waitFor(() => expect(roleName.value).toBe('MEMBER'))

    oldScope.resolve(perms('ADMIN'))
    await pOld

    expect(roleName.value).toBe('MEMBER')
  })

  it('スコープ遷移後、新スコープの応答より先に旧スコープの応答が返っても反映せず、旧要求の呼び出し元には新スコープ要求の成否を返す', async () => {
    const oldScope = deferred<ReturnType<typeof perms>>()
    const newScope = deferred<ReturnType<typeof perms>>()
    apiMock.mockImplementation((url: string) =>
      url.includes('/team-a/') ? oldScope.promise : newScope.promise)
    const slug = ref('team-a')
    const { roleName, loadPermissions } = useRoleAccess('team', slug)

    const pOld = loadPermissions()
    slug.value = 'team-b'
    oldScope.resolve(perms('ADMIN'))
    // 旧要求の継続処理（マイクロタスク）をすべて流し切る。
    await new Promise(resolve => setTimeout(resolve, 0))

    expect(roleName.value).toBeNull()

    newScope.reject(new Error('new scope failed'))
    const result = await pOld

    expect(result.ok).toBe(false)
    expect(roleName.value).toBeNull()
  })
})


describe('ADMIN専用権限の確認済み判定', () => {
  beforeEach(() => { auth.user = null; apiMock.mockReset() })
  it.each([undefined, false, true])('API値 %s のとき明示trueのみ許可する', async (value) => {
    apiMock.mockResolvedValue({ data: { roleName: 'ADMIN', permissions: [], canGrantAdminOnlyPermissions: value } })
    const access = useRoleAccess('organization', 'org-a')
    expect(access.canGrantAdminOnlyPermissionsConfirmed.value).toBe(false)
    await access.loadPermissions()
    expect(access.canGrantAdminOnlyPermissionsConfirmed.value).toBe(value === true)
  })
  it('再取得中と失敗時は以前のtrueを使わない', async () => {
    const pending = deferred<ReturnType<typeof perms>>()
    apiMock.mockResolvedValueOnce({ data: { roleName: 'ADMIN', permissions: [], canGrantAdminOnlyPermissions: true } }).mockReturnValueOnce(pending.promise)
    const access = useRoleAccess('organization', 'org-a')
    await access.loadPermissions()
    expect(access.canGrantAdminOnlyPermissionsConfirmed.value).toBe(true)
    const reload = access.loadPermissions()
    expect(access.canGrantAdminOnlyPermissionsConfirmed.value).toBe(false)
    pending.reject(new Error('failed'))
    await reload
    expect(access.canGrantAdminOnlyPermissionsConfirmed.value).toBe(false)
  })
  it('scope切替直後は旧trueを破棄し、新応答が確定するまで許可しない', async () => {
    const pending = deferred<{ data: { roleName: string, permissions: string[], canGrantAdminOnlyPermissions: boolean } }>()
    apiMock.mockResolvedValueOnce({ data: { roleName: 'ADMIN', permissions: [], canGrantAdminOnlyPermissions: true } }).mockReturnValueOnce(pending.promise)
    const id = ref('org-a')
    const access = useRoleAccess('organization', id)
    await access.loadPermissions()
    id.value = 'org-b'
    expect(access.canGrantAdminOnlyPermissionsConfirmed.value).toBe(false)
    pending.resolve({ data: { roleName: 'ADMIN', permissions: [], canGrantAdminOnlyPermissions: true } })
    await vi.waitFor(() => expect(access.canGrantAdminOnlyPermissionsConfirmed.value).toBe(true))
  })
})

/**
 * 確認通知の管理画面（クイック確認）に入れる人の判定（CMP-261206-0225 → CMP-261020-1531 PR-A2）。
 * 資格は BE の判定値 /me/permissions.canManageConfirmable（hasAdminOrPermissionInScope(…, SEND_NOTIFICATION)。
 * 送信・宛先プレビューの門 checkAdminOrHasPermissionInScope と同じ値）をそのまま使う。
 * 値の無い旧 BE だけ isScopeAdmin || (DEPUTY_ADMIN && SEND_NOTIFICATION) で代用する（委任なしの DEPUTY は false の既知の制約）。
 * MEMBER は SEND_NOTIFICATION を持っていても BE の送信が 403 なので、旧 BE でも false（AC-1531-05）。
 */
describe('useRoleAccess.canManageConfirmable', () => {
  beforeEach(() => {
    auth.user = null
    apiMock.mockReset()
  })

  // 旧 BE（canManageConfirmable を返さない）の代用の式
  it.each([
    ['ADMIN', [], true],
    // 戦役 Z-A PR5: 旧応答の SYSTEM_ADMIN は管理者扱いしない（実ロールのみ。tests/unit/composables/useRoleAccess.spec.ts ROLE-002）
    ['SYSTEM_ADMIN', [], false],
    ['DEPUTY_ADMIN', ['SEND_NOTIFICATION'], true],
    ['DEPUTY_ADMIN', ['MANAGE_MEMBERS'], false],
    // 旧 BE の既知の制約: 委任なしの DEPUTY_ADMIN は BE（V216 の既定付与）では送れるが、FE は判定できず false
    ['DEPUTY_ADMIN', [], false],
    // CMP-261020-1531 PR-A2: BE の送信は MEMBER に 403 なので、SEND_NOTIFICATION 付きの MEMBER も false（旧: true）
    ['MEMBER', ['SEND_NOTIFICATION'], false],
    ['MEMBER', [], false],
  ])('AC-1531-05 旧 BE: %s・権限 %j のとき %s', async (roleName, permissions, expected) => {
    apiMock.mockResolvedValue({ data: { roleName, permissions } })
    const { canManageConfirmable, loadPermissions } = useRoleAccess('team', 'team-a')
    await loadPermissions()
    expect(canManageConfirmable.value).toBe(expected)
  })

  it('AC-1531-05 旧 BE: scopeAdmin=true（roleName が ADMIN 以外）でも代用の式は isScopeAdmin で通す', async () => {
    apiMock.mockResolvedValue({ data: { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: true } })
    const { canManageConfirmable, loadPermissions } = useRoleAccess('organization', 'org-a')
    await loadPermissions()
    expect(canManageConfirmable.value).toBe(true)
  })

  // 新 BE（canManageConfirmable を返す）: 値をそのまま使い、明示的な false を代用の式で上書きしない
  it.each([
    { label: '委任なしの DEPUTY_ADMIN（V216 の既定付与で true）', data: { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true }, expected: true },
    { label: 'SEND_NOTIFICATION 付きの MEMBER（BE の送信は 403）', data: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false }, expected: false },
    { label: 'ADMIN', data: { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true, canManageConfirmable: true }, expected: true },
    { label: '非所属（roleName=null）', data: { roleName: null, permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false }, expected: false },
    { label: '明示 false の DEPUTY_ADMIN（permissions に SEND_NOTIFICATION があっても代用しない）', data: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: false }, expected: false },
    { label: '明示 false の ADMIN（roleName・scopeAdmin から代用しない）', data: { roleName: 'ADMIN', permissions: ['SEND_NOTIFICATION'], scopeAdmin: true, scopeAdminOrDeputy: true, canManageConfirmable: false }, expected: false },
    { label: '明示 true の非所属（BE の判定をそのまま使う）', data: { roleName: null, permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: true }, expected: true },
  ])('AC-1531-05 新 BE: $label → $expected', async ({ data, expected }) => {
    apiMock.mockResolvedValue({ data })
    const { canManageConfirmable, loadPermissions } = useRoleAccess('team', 'team-a')
    await loadPermissions()
    expect(canManageConfirmable.value).toBe(expected)
  })

  const NEW_BE_DEPUTY = { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true }

  it.each([
    ['5xx', Object.assign(new Error('server error'), { statusCode: 500, response: { status: 500 } })],
    ['通信断', new Error('fetch failed')],
  ])('AC-1531-05(c): true を取得した後の再取得が %s なら false（旧い true を残さない）', async (_label, error) => {
    apiMock.mockResolvedValueOnce({ data: NEW_BE_DEPUTY }).mockRejectedValueOnce(error)
    const access = useRoleAccess('team', 'team-a')
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
    await expect(access.loadPermissions()).resolves.toMatchObject({ ok: false })
    expect(access.canManageConfirmable.value).toBe(false)
  })

  it('AC-1531-05(c): true を取得した後、値の無い旧 BE の応答に変わったら代用の式に戻る（旧い true を残さない）', async () => {
    apiMock.mockResolvedValueOnce({ data: NEW_BE_DEPUTY }).mockResolvedValueOnce({ data: { roleName: 'DEPUTY_ADMIN', permissions: [] } })
    const access = useRoleAccess('team', 'team-a')
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(false)
  })

  it('AC-1531-05(c): スコープが変わったら、次の取得が終わるまで false（旧スコープの true を使わない）', async () => {
    const next = deferred<{ data: typeof NEW_BE_DEPUTY }>()
    apiMock.mockResolvedValueOnce({ data: NEW_BE_DEPUTY }).mockReturnValueOnce(next.promise)
    const slug = ref('team-a')
    const access = useRoleAccess('team', slug)
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
    slug.value = 'team-b'
    expect(access.canManageConfirmable.value).toBe(false)
    next.resolve({ data: NEW_BE_DEPUTY })
    await vi.waitFor(() => expect(access.canManageConfirmable.value).toBe(true))
  })

  it('AC-1531-05(c): 本人が変わったら、次の取得が終わるまで false（前の本人の true を使わない）', async () => {
    const next = deferred<{ data: Record<string, unknown> }>()
    auth.user = { id: 'u1' }
    apiMock.mockResolvedValueOnce({ data: NEW_BE_DEPUTY }).mockReturnValueOnce(next.promise)
    const access = useRoleAccess('team', 'team-a')
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
    auth.user = { id: 'u2' }
    await nextTick()
    expect(access.canManageConfirmable.value).toBe(false)
    next.resolve({ data: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false } })
    await vi.waitFor(() => expect(access.roleName.value).toBe('MEMBER'))
    expect(access.canManageConfirmable.value).toBe(false)
  })

  it('AC-1531-17: 判定値は同じ /me/permissions の応答に載り、資格を読むための追加の取得をしない', async () => {
    apiMock.mockResolvedValue({ data: NEW_BE_DEPUTY })
    const access = useRoleAccess('team', 'team-a')
    await access.loadPermissions()
    void access.canManageConfirmable.value
    void access.canManageConfirmable.value
    expect(apiMock).toHaveBeenCalledTimes(1)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/me/permissions')
  })

  // Codex 検分 中-2: watchScope:false（スコープ変更で自動の破棄・再取得をしない）でも、取得元スコープと現在のスコープが
  // 一致しない間は、API の判定値も旧 BE の代用の式も使わず false にする（AC-1531-05(c)）。
  it.each([
    { label: '新 BE の副管理者（canManageConfirmable=true）', data: NEW_BE_DEPUTY },
    { label: '旧 BE の ADMIN（代用の式で true）', data: { roleName: 'ADMIN', permissions: [] } },
  ])('AC-1531-05(c) watchScope:false: $label でチーム A → B に切り替えたら、再取得前は false', async ({ data }) => {
    apiMock.mockResolvedValue({ data })
    const slug = ref('team-a')
    const access = useRoleAccess('team', slug, { watchScope: false })
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
    slug.value = 'team-b'
    expect(access.canManageConfirmable.value).toBe(false)
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
    expect(apiMock).toHaveBeenLastCalledWith('/api/v1/teams/team-b/me/permissions')
  })

  // Codex 第2回検分 中-2: watchScope:false でも、スコープが変わった時点で資格を失効させる（自動の再取得の有無とは分離）。
  // 元のスコープへ戻っても、再取得するまで以前の資格を復活させない。切替前に出した要求の遅れた応答でも復元しない。
  const WATCH_OFF_CASES = [
    { label: '新 BE の副管理者（canManageConfirmable=true）', data: NEW_BE_DEPUTY },
    { label: '旧 BE の ADMIN（代用の式で true）', data: { roleName: 'ADMIN', permissions: [] } },
  ]

  it.each(WATCH_OFF_CASES)('AC-1531-05(c) watchScope:false: $label で A → B → A と再取得なしで往復したら false（A の資格を復活させない）', async ({ data }) => {
    apiMock.mockResolvedValue({ data })
    const slug = ref('team-a')
    const access = useRoleAccess('team', slug, { watchScope: false })
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
    slug.value = 'team-b'
    slug.value = 'team-a'
    expect(access.canManageConfirmable.value).toBe(false)
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
  })

  it.each(WATCH_OFF_CASES)('AC-1531-05(c) watchScope:false: $label で A の要求中に B → A と往復し、切替前の応答が遅れて届いても false', async ({ data }) => {
    const first = deferred<{ data: Record<string, unknown> }>()
    apiMock.mockReturnValueOnce(first.promise).mockResolvedValue({ data })
    const slug = ref('team-a')
    const access = useRoleAccess('team', slug, { watchScope: false })
    const pending = access.loadPermissions()
    slug.value = 'team-b'
    slug.value = 'team-a'
    first.resolve({ data })
    await pending
    await nextTick()
    expect(access.canManageConfirmable.value).toBe(false)
    await access.loadPermissions()
    expect(access.canManageConfirmable.value).toBe(true)
  })
})
