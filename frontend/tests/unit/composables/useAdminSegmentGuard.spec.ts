import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { effectScope, nextTick, ref } from 'vue'
import {
  ORG_ADMIN_SEGMENT_POLICY,
  TEAM_ADMIN_SEGMENT_POLICY,
  shouldLeaveAdminSegment,
  useAdminSegmentGuard,
} from '~/composables/useAdminSegmentGuard'

/**
 * CMP-260910-1056 — 管理ルート（参加申請・招待・権限グループ等）の滞在防止をフルロードでも効かせる。
 *
 *   ASG-01 ready 前（権限・シェルの読み込み中）は、誰であっても差し戻さない（正当な管理者を追い返さない）
 *   ASG-02 ready 後、レンズ OFF なら管理者でも差し戻す
 *   ASG-03 ready 後、管理権限が無ければ差し戻す（組織の ADMIN 限定タブは副管理者も不可。supporters は CMP-261010-1127 B1 で副管理者以上）
 *   ASG-04 ready 後、管理者・レンズ ON なら留まる
 *   ASG-05 管理ルートでなければ差し戻さない
 *   ASG-06 フルロード相当（初期状態で管理ルート・ready=false → true）で、ready になった時点で一度判定する
 *   ASG-07 ready 済みの状態で生成されても（immediate）判定する
 *   ASG-08 ready 後のレンズ OFF・権限喪失・管理ルートへの遷移でも差し戻す（SPA 内の従来挙動を維持）
 *   ASG-09 組織・チームの両シェルが本 composable を使っている（初回描画で発火しない watch への退行を防ぐ）
 */
const admin = { adminLens: true, isAdmin: true, isAdminOrDeputy: true, canManageScope: true }
const deputy = { adminLens: true, isAdmin: false, isAdminOrDeputy: true, canManageScope: true }
const member = { adminLens: true, isAdmin: false, isAdminOrDeputy: false, canManageScope: false }
/** SYSTEM_ADMIN 単独（スコープの ADMIN/DEPUTY 割当なし）。roleName 由来の isAdmin は true だが、スコープの管理者ではない。 */
const systemAdminOnly = { adminLens: true, isAdmin: true, isAdminOrDeputy: true, canManageScope: false }

describe('shouldLeaveAdminSegment', () => {
  it('ASG-01 ready 前は差し戻さない', () => {
    expect(shouldLeaveAdminSegment({ ...member, tab: 'join-requests', ready: false, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    expect(shouldLeaveAdminSegment({ ...admin, adminLens: false, tab: 'invites', ready: false, policy: TEAM_ADMIN_SEGMENT_POLICY })).toBe(false)
  })

  it('ASG-02 レンズ OFF は管理者でも差し戻す', () => {
    for (const tab of Object.keys(ORG_ADMIN_SEGMENT_POLICY)) {
      expect(shouldLeaveAdminSegment({ ...admin, adminLens: false, tab, ready: true, policy: ORG_ADMIN_SEGMENT_POLICY }), tab).toBe(true)
    }
    for (const tab of Object.keys(TEAM_ADMIN_SEGMENT_POLICY)) {
      expect(shouldLeaveAdminSegment({ ...admin, adminLens: false, tab, ready: true, policy: TEAM_ADMIN_SEGMENT_POLICY }), tab).toBe(true)
    }
  })

  it('ASG-03 権限が無ければ差し戻す（組織の ADMIN 限定タブは副管理者も不可。supporters は B1 で副管理者可）', () => {
    expect(shouldLeaveAdminSegment({ ...member, tab: 'join-requests', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(true)
    expect(shouldLeaveAdminSegment({ ...member, tab: 'join-requests', ready: true, policy: TEAM_ADMIN_SEGMENT_POLICY })).toBe(true)
    expect(shouldLeaveAdminSegment({ ...deputy, tab: 'join-requests', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    expect(shouldLeaveAdminSegment({ ...deputy, tab: 'invites', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    for (const tab of ['modules']) {
      expect(shouldLeaveAdminSegment({ ...deputy, tab, ready: true, policy: ORG_ADMIN_SEGMENT_POLICY }), tab).toBe(true)
    }
    // CMP-261010-1127 B1: サポーター管理は ADMIN・DEPUTY_ADMIN 全員（BE の checkAdminOrAbove と同じ）
    expect(shouldLeaveAdminSegment({ ...deputy, tab: 'supporters', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    // チームは管理タブすべて副管理者以上（従来の判定を維持）
    for (const tab of Object.keys(TEAM_ADMIN_SEGMENT_POLICY)) {
      expect(shouldLeaveAdminSegment({ ...deputy, tab, ready: true, policy: TEAM_ADMIN_SEGMENT_POLICY }), tab).toBe(false)
    }
  })

  it('ASG-10 組織の権限グループはチーム画面と同じ基準: スコープの ADMIN・DEPUTY_ADMIN は留まり、SYSTEM_ADMIN 単独は差し戻す（CMP-261211-1354）', () => {
    expect(shouldLeaveAdminSegment({ ...deputy, tab: 'permission-groups', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    expect(shouldLeaveAdminSegment({ ...admin, tab: 'permission-groups', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    expect(shouldLeaveAdminSegment({ ...systemAdminOnly, tab: 'permission-groups', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(true)
    expect(shouldLeaveAdminSegment({ ...member, tab: 'permission-groups', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(true)
    expect(shouldLeaveAdminSegment({ ...deputy, adminLens: false, tab: 'permission-groups', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(true)
  })

  it('ASG-11 組織シェルの権限グループのタブは canViewPermissionGroups で出し、ガードにスコープの管理者判定を渡す（CMP-261211-1354）', () => {
    const src = readFileSync(resolve(__dirname, '../../../app/pages/organizations/[slug].vue'), 'utf8')
    const tab = src.slice(src.indexOf("key: 'permission-groups'"), src.indexOf("key: 'permission-groups'") + 300)
    expect(tab).toMatch(/visible:\s*canViewPermissionGroups\.value/)
    expect(src).toMatch(/canManageScope:\s*\(\)\s*=>/)
  })

  it('ASG-12 ミドルウェアがルートを拒否済み（ScopeNotFound 表示中）なら、権限が無くても差し戻さず表示を保つ（Codex 4 回目 1）', () => {
    // 所属の無い SYSTEM_ADMIN が組織の権限グループへ直リンク: org-role-guard が setRouteDenied 済み
    expect(shouldLeaveAdminSegment({ ...systemAdminOnly, tab: 'permission-groups', ready: true, routeDenied: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    expect(shouldLeaveAdminSegment({ ...member, tab: 'modules', ready: true, routeDenied: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    expect(shouldLeaveAdminSegment({ ...member, tab: 'invites', ready: true, routeDenied: true, policy: TEAM_ADMIN_SEGMENT_POLICY })).toBe(false)
    // 拒否されていなければ従来どおり差し戻す
    expect(shouldLeaveAdminSegment({ ...systemAdminOnly, tab: 'permission-groups', ready: true, routeDenied: false, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(true)
  })

  it('ASG-12 レンズ OFF の差し戻しはルート拒否の有無に関係なく従来どおり（両者を区別する）', () => {
    expect(shouldLeaveAdminSegment({ ...admin, adminLens: false, tab: 'permission-groups', ready: true, routeDenied: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(true)
    expect(shouldLeaveAdminSegment({ ...admin, adminLens: false, tab: 'invites', ready: true, routeDenied: true, policy: TEAM_ADMIN_SEGMENT_POLICY })).toBe(true)
  })

  it('ASG-12 組織・チームの両シェルがルート拒否の状態（isRouteDenied）をガードへ渡す', () => {
    for (const shell of ['organizations', 'teams']) {
      const src = readFileSync(resolve(__dirname, `../../../app/pages/${shell}/[slug].vue`), 'utf8')
      const guard = src.slice(src.indexOf('useAdminSegmentGuard({'), src.indexOf('useAdminSegmentGuard({') + 1200)
      expect(guard, shell).toMatch(/routeDenied:\s*\(\)\s*=>\s*isRouteDenied\(route\.path\)/)
    }
  })

  it('ASG-04 管理者・レンズ ON は留まる', () => {
    for (const tab of Object.keys(ORG_ADMIN_SEGMENT_POLICY)) {
      expect(shouldLeaveAdminSegment({ ...admin, tab, ready: true, policy: ORG_ADMIN_SEGMENT_POLICY }), tab).toBe(false)
    }
    for (const tab of Object.keys(TEAM_ADMIN_SEGMENT_POLICY)) {
      expect(shouldLeaveAdminSegment({ ...admin, tab, ready: true, policy: TEAM_ADMIN_SEGMENT_POLICY }), tab).toBe(false)
    }
  })

  it('ASG-05 管理ルートでなければ差し戻さない', () => {
    for (const tab of ['dashboard', 'info', 'members', 'affiliations']) {
      expect(shouldLeaveAdminSegment({ ...member, adminLens: false, tab, ready: true, policy: TEAM_ADMIN_SEGMENT_POLICY }), tab).toBe(false)
    }
  })
})

interface GuardState {
  tab: string
  ready: boolean
  adminLens: boolean
  isAdmin: boolean
  isAdminOrDeputy: boolean
  canManageScope?: boolean
}

function setup(initial: GuardState) {
  const tab = ref(initial.tab)
  const ready = ref(initial.ready)
  const adminLens = ref(initial.adminLens)
  const isAdmin = ref(initial.isAdmin)
  const isAdminOrDeputy = ref(initial.isAdminOrDeputy)
  const canManageScope = ref(initial.canManageScope ?? false)
  const leave = vi.fn()
  const scope = effectScope()
  scope.run(() => useAdminSegmentGuard({
    tab: () => tab.value,
    ready: () => ready.value,
    adminLens: () => adminLens.value,
    isAdmin: () => isAdmin.value,
    isAdminOrDeputy: () => isAdminOrDeputy.value,
    canManageScope: () => canManageScope.value,
    policy: ORG_ADMIN_SEGMENT_POLICY,
    leave,
  }))
  return { tab, ready, adminLens, isAdmin, isAdminOrDeputy, canManageScope, leave, scope }
}

describe('useAdminSegmentGuard（フルロード相当）', () => {
  it('ASG-06 非管理者: ready 前は何もせず、ready になった時点で差し戻す', async () => {
    const s = setup({ tab: 'join-requests', ready: false, ...member })
    await nextTick()
    expect(s.leave).not.toHaveBeenCalled()
    // 権限取得の完了（roleName 確定）と同時に ready になる
    s.ready.value = true
    await nextTick()
    expect(s.leave).toHaveBeenCalledTimes(1)
    s.scope.stop()
  })

  it('ASG-06 管理者・レンズ ON: ready 前の未確定な権限（false）では追い返さず、ready 後も留まる', async () => {
    // 読み込み中は roleName=null のため isAdmin=false。ここで判定すると正当な管理者を追い返す
    const s = setup({ tab: 'join-requests', ready: false, adminLens: true, isAdmin: false, isAdminOrDeputy: false })
    await nextTick()
    s.isAdmin.value = true
    s.isAdminOrDeputy.value = true
    s.ready.value = true
    await nextTick()
    expect(s.leave).not.toHaveBeenCalled()
    s.scope.stop()
  })

  it('ASG-06 レンズ OFF の管理者: ready になった時点で差し戻す', async () => {
    const s = setup({ tab: 'modules', ready: false, ...admin, adminLens: false })
    await nextTick()
    expect(s.leave).not.toHaveBeenCalled()
    s.ready.value = true
    await nextTick()
    expect(s.leave).toHaveBeenCalledTimes(1)
    s.scope.stop()
  })

  it('ASG-07 生成時点で ready なら即座に判定する', () => {
    const s = setup({ tab: 'invites', ready: true, ...member })
    expect(s.leave).toHaveBeenCalledTimes(1)
    s.scope.stop()
  })

  it('ASG-08 ready 後のレンズ OFF・権限喪失・管理ルートへの遷移でも差し戻す', async () => {
    const s = setup({ tab: 'dashboard', ready: true, ...admin })
    expect(s.leave).not.toHaveBeenCalled()
    s.tab.value = 'permission-groups'
    await nextTick()
    expect(s.leave).not.toHaveBeenCalled()
    s.adminLens.value = false
    await nextTick()
    expect(s.leave).toHaveBeenCalledTimes(1)
    s.adminLens.value = true
    await nextTick()
    // 権限グループはスコープの ADMIN・DEPUTY_ADMIN 割当で判定する（CMP-261211-1354）。その喪失で差し戻す
    s.canManageScope.value = false
    await nextTick()
    expect(s.leave).toHaveBeenCalledTimes(2)
    s.scope.stop()
  })
})

describe('シェルへの組み込み', () => {
  const pagesDir = resolve(__dirname, '../../../app/pages')
  it.each([
    ['organizations/[slug].vue', 'ORG_ADMIN_SEGMENT_POLICY'],
    ['teams/[slug].vue', 'TEAM_ADMIN_SEGMENT_POLICY'],
  ])('ASG-09 %s は useAdminSegmentGuard（%s・ready 条件付き）で滞在防止する', (file, policy) => {
    const src = readFileSync(resolve(pagesDir, file), 'utf8')
    expect(src).toContain('useAdminSegmentGuard({')
    expect(src).toContain(`policy: ${policy}`)
    expect(src).toMatch(/ready: \(\) => \w+Loaded\.value && roleResolved\.value && !roleLoading\.value/)
    // 旧来の「初回描画で発火しない」滞在防止 watch が残っていないこと
    expect(src).not.toMatch(/ADMIN_ONLY_SEGMENTS/)
  })
})
