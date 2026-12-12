import { describe, it, expect, beforeEach, vi } from 'vitest'

/**
 * useRoleAccess ユニットテスト（team-breakdown follow-up①）
 *
 * 背景: アンケ結果のチーム別内訳パネル表示ガードを isAdminPlus(DEPUTY 除外) から
 * isAdminOrDeputy(DEPUTY 含む) へ統一した。出欠側（EventDetailPanel = isAdminOrDeputy）
 * および BE 認可（checkAdminOrAbove = ADMIN/DEPUTY_ADMIN 許可）と一致させるための判定基盤。
 *
 * 検証観点（ガードが依拠する isAdminOrDeputy の真偽）:
 *   ROLE-001: DEPUTY_ADMIN は isAdminOrDeputy=true（過小露出の是正）
 *   ROLE-002: ADMIN は true、旧応答の SYSTEM_ADMIN は false（実ロールのみ。戦役 Z-A PR5）
 *   ROLE-003: MEMBER/SUPPORTER/GUEST は false（漏洩を新たに作らない）
 *   ROLE-004: isAdmin は DEPUTY_ADMIN で false のまま（=旧ガードは DEPUTY を弾いていた）
 */

const mockFetch = vi.fn()

vi.mock('~/composables/useApi', () => ({
  useApi: () => mockFetch,
}))

// eslint-disable-next-line import/first
import { useRoleAccess } from '~/composables/useRoleAccess'

async function loadWithRole(roleName: string) {
  mockFetch.mockResolvedValueOnce({ data: { roleName, permissions: [] } })
  const access = useRoleAccess('organization', 'org-1')
  await access.loadPermissions()
  return access
}

describe('useRoleAccess', () => {
  beforeEach(() => {
    mockFetch.mockReset()
  })

  it('ROLE-001: DEPUTY_ADMIN は isAdminOrDeputy=true', async () => {
    const access = await loadWithRole('DEPUTY_ADMIN')
    expect(access.isAdminOrDeputy.value).toBe(true)
  })

  it('ROLE-002: ADMIN は isAdminOrDeputy=true、旧応答 SYSTEM_ADMIN は false（運営ロールは管理者扱いしない）', async () => {
    expect((await loadWithRole('ADMIN')).isAdminOrDeputy.value).toBe(true)
    expect((await loadWithRole('SYSTEM_ADMIN')).isAdminOrDeputy.value).toBe(false)
  })

  it('ROLE-003: MEMBER/SUPPORTER/GUEST は isAdminOrDeputy=false（漏洩なし）', async () => {
    expect((await loadWithRole('MEMBER')).isAdminOrDeputy.value).toBe(false)
    expect((await loadWithRole('SUPPORTER')).isAdminOrDeputy.value).toBe(false)
    expect((await loadWithRole('GUEST')).isAdminOrDeputy.value).toBe(false)
  })

  it('ROLE-004: DEPUTY_ADMIN は isAdmin=false（旧ガード isAdminPlus は DEPUTY を弾いていた）', async () => {
    const access = await loadWithRole('DEPUTY_ADMIN')
    expect(access.isAdmin.value).toBe(false)
  })

  // 対象スコープの ADMIN 割当の有無（BE の AccessControlService.isAdmin と同じ判定の結果）。
  // roleName は実ロールのみ（運営ロールは返らない）。
  async function loadScopeAdmin(roleName: string, scopeAdmin?: boolean) {
    mockFetch.mockResolvedValueOnce({ data: { roleName, permissions: [], scopeAdmin } })
    const access = useRoleAccess('organization', 'org-1')
    await access.loadPermissions()
    return access.isScopeAdmin.value
  }

  it('ROLE-005: SYSTEM_ADMIN のみ（対象組織の ADMIN 割当なし）は isScopeAdmin=false', async () => {
    expect(await loadScopeAdmin('SYSTEM_ADMIN', false)).toBe(false)
  })

  it('ROLE-006: 運営と対象組織 ADMIN の兼任でも roleName は実ロール ADMIN で isScopeAdmin=true', async () => {
    expect(await loadScopeAdmin('ADMIN', true)).toBe(true)
  })

  it('ROLE-007: 対象組織の ADMIN 単独は isScopeAdmin=true', async () => {
    expect(await loadScopeAdmin('ADMIN', true)).toBe(true)
  })

  it('ROLE-008: 他組織の ADMIN だけ（対象組織では MEMBER 等・未所属）は isScopeAdmin=false', async () => {
    expect(await loadScopeAdmin('MEMBER', false)).toBe(false)
    expect(await loadScopeAdmin('GUEST', false)).toBe(false)
  })

  it('ROLE-009: scopeAdmin を返さない旧応答は roleName === ADMIN で判定し、SYSTEM_ADMIN は不可', async () => {
    expect(await loadScopeAdmin('ADMIN')).toBe(true)
    expect(await loadScopeAdmin('SYSTEM_ADMIN')).toBe(false)
  })

  // ADMIN 専用権限（MANAGE_ORG_AFFILIATION 等）を権限グループへ含めて付与・剥奪できるか。
  // BE の AccessControlService#checkScopeAdminOnly（SYSTEM_ADMIN は不可・ADMIN 割当が必要）の結果で、BE が返す。
  async function loadCanGrant(roleName: string, canGrant?: boolean, scopeAdmin?: boolean) {
    mockFetch.mockResolvedValueOnce({
      data: { roleName, permissions: [], scopeAdmin, canGrantAdminOnlyPermissions: canGrant },
    })
    const access = useRoleAccess('team', 'team-1')
    await access.loadPermissions()
    return access.canGrantAdminOnlyPermissions.value
  }

  it('ROLE-011: BE が返す canGrantAdminOnlyPermissions に従う（SYSTEM_ADMIN 兼任は scopeAdmin=true でも false）', async () => {
    expect(await loadCanGrant('ADMIN', true, true)).toBe(true)
    expect(await loadCanGrant('SYSTEM_ADMIN', false, true)).toBe(false)
    expect(await loadCanGrant('DEPUTY_ADMIN', false, false)).toBe(false)
  })

  it('ROLE-012: 項目を返さない旧応答は roleName === ADMIN のときだけ true（SYSTEM_ADMIN は不可）', async () => {
    expect(await loadCanGrant('ADMIN')).toBe(true)
    expect(await loadCanGrant('SYSTEM_ADMIN')).toBe(false)
  })

  it('ROLE-013: 取得失敗時は false', async () => {
    mockFetch.mockRejectedValueOnce(new Error('500'))
    const access = useRoleAccess('team', 'team-1')
    await access.loadPermissions()
    expect(access.canGrantAdminOnlyPermissions.value).toBe(false)
  })

  // CMP-261124-0159 PR-R: スコープ管理者（ADMIN/DEPUTY_ADMIN）か。BE の AccessControlService#isAdminOrAbove の結果。
  // roleName は SYSTEM_ADMIN が優先されるため、SYSTEM_ADMIN とスコープ ADMIN/DEPUTY の兼任は roleName では判定できない。
  async function loadCanManage(roleName: string, scopeAdminOrDeputy?: boolean) {
    mockFetch.mockResolvedValueOnce({ data: { roleName, permissions: [], scopeAdminOrDeputy } })
    const access = useRoleAccess('team', 'team-1')
    await access.loadPermissions()
    return access.canManageScope.value
  }

  it('ROLE-014: canManageScope は BE が返す scopeAdminOrDeputy に従う（SYSTEM_ADMIN 単独 false／兼任 true）', async () => {
    expect(await loadCanManage('SYSTEM_ADMIN', false)).toBe(false)
    expect(await loadCanManage('SYSTEM_ADMIN', true)).toBe(true)
    expect(await loadCanManage('ADMIN', true)).toBe(true)
    expect(await loadCanManage('DEPUTY_ADMIN', true)).toBe(true)
    expect(await loadCanManage('MEMBER', false)).toBe(false)
  })

  it('ROLE-015: 項目を返さない旧応答は roleName が ADMIN/DEPUTY_ADMIN のときだけ true（SYSTEM_ADMIN は不可）', async () => {
    expect(await loadCanManage('ADMIN')).toBe(true)
    expect(await loadCanManage('DEPUTY_ADMIN')).toBe(true)
    expect(await loadCanManage('SYSTEM_ADMIN')).toBe(false)
    expect(await loadCanManage('MEMBER')).toBe(false)
  })

  it('ROLE-016: 取得失敗時は canManageScope=false', async () => {
    mockFetch.mockRejectedValueOnce(new Error('500'))
    const access = useRoleAccess('team', 'team-1')
    await access.loadPermissions()
    expect(access.canManageScope.value).toBe(false)
  })

  it('ROLE-010: 取得失敗時は isScopeAdmin=false', async () => {
    mockFetch.mockRejectedValueOnce(new Error('500'))
    const access = useRoleAccess('organization', 'org-1')
    await access.loadPermissions()
    expect(access.isScopeAdmin.value).toBe(false)
  })

  // CMP-261013-1226 AC-14: roleName=null の「読込中／未所属／取得失敗」を呼び出し元が区別できる
  it('ROLE-RES-1: 取得前は roleResolved=false・roleLoadFailed=false', () => {
    const access = useRoleAccess('team', 'team-1')
    expect(access.roleResolved.value).toBe(false)
    expect(access.roleLoadFailed.value).toBe(false)
  })

  it('ROLE-RES-2: 正常応答で roleResolved=true・roleLoadFailed=false（未所属の roleName=null も解決済み）', async () => {
    mockFetch.mockResolvedValueOnce({ data: { roleName: null, permissions: [] } })
    const access = useRoleAccess('team', 'team-1')
    await access.loadPermissions()
    expect(access.roleName.value).toBeNull()
    expect(access.roleResolved.value).toBe(true)
    expect(access.roleLoadFailed.value).toBe(false)
  })

  it('ROLE-RES-3: 取得失敗は roleResolved=true・roleLoadFailed=true、再取得成功で failed が戻る', async () => {
    mockFetch.mockRejectedValueOnce(new Error('boom'))
    const access = useRoleAccess('team', 'team-1')
    await access.loadPermissions()
    expect(access.roleResolved.value).toBe(true)
    expect(access.roleLoadFailed.value).toBe(true)
    mockFetch.mockResolvedValueOnce({ data: { roleName: 'MEMBER', permissions: [] } })
    await access.loadPermissions()
    expect(access.roleLoadFailed.value).toBe(false)
  })
})
