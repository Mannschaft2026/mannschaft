import { describe, expect, it } from 'vitest'
import { ORG_ADMIN_SEGMENT_POLICY, TEAM_ADMIN_SEGMENT_POLICY, shouldLeaveAdminSegment } from '~/composables/useAdminSegmentGuard'

/**
 * CMP-261010-1127 検分 中③: サポーター管理ルートのガードは canManageScope で判定する。
 * isAdminOrDeputy は SYSTEM_ADMIN を含むため、SYSTEM_ADMIN 単独（canManageScope=false）を通してはならない。
 * 他の管理タブの既存権限は変えない。
 */
const base = { adminLens: true, ready: true }
const sysadminOnly = { ...base, isAdmin: true, isAdminOrDeputy: true, canManageScope: false }
const deputy = { ...base, isAdmin: false, isAdminOrDeputy: true, canManageScope: true }

describe.each([['組織', ORG_ADMIN_SEGMENT_POLICY], ['チーム', TEAM_ADMIN_SEGMENT_POLICY]] as const)('%s', (_name, policy) => {
  it('SYSTEM_ADMIN 単独は supporters から退出させられる', () => {
    expect(shouldLeaveAdminSegment({ ...sysadminOnly, tab: 'supporters', policy })).toBe(true)
  })

  it('DEPUTY_ADMIN（canManageScope=true）は supporters に留まる', () => {
    expect(shouldLeaveAdminSegment({ ...deputy, tab: 'supporters', policy })).toBe(false)
  })

  it('canManageScope が渡されなければ従来の判定（adminOrDeputy）のまま', () => {
    expect(shouldLeaveAdminSegment({ ...base, tab: 'supporters', isAdmin: false, isAdminOrDeputy: true, policy })).toBe(false)
  })

  it('他の管理タブ（招待・参加申請）は canManageScope の影響を受けず、既存の権限のまま', () => {
    for (const tab of ['invites', 'join-requests']) {
      expect(shouldLeaveAdminSegment({ ...sysadminOnly, tab, policy }), tab).toBe(false)
    }
  })
})

describe('組織の ADMIN 限定タブは従来どおり', () => {
  it('SYSTEM_ADMIN 単独（isAdmin=true）は modules に留まり、DEPUTY は退出する', () => {
    expect(shouldLeaveAdminSegment({ ...sysadminOnly, tab: 'modules', policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
    expect(shouldLeaveAdminSegment({ ...deputy, tab: 'modules', policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(true)
  })
})
