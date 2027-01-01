import { describe, expect, it } from 'vitest'
import { isSidebarItemVisible, type SidebarItemVisibilityContext } from '~/composables/useSidebarItemVisibility'
import type { SidebarItem } from '~/types/sidebar'

const item: SidebarItem = {
  labelKey: 'jobmatching.list.teamTitle', icon: 'pi pi-briefcase', path: 'jobs',
  moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'jobs-manage',
}

function context(roleName: string | null, permissions: string[] = []): SidebarItemVisibilityContext {
  return {
    scopeType: 'team', roleName, isScopeAdmin: roleName === 'ADMIN',
    isAdmin: roleName === 'ADMIN', isAdminOrDeputy: roleName === 'ADMIN' || roleName === 'DEPUTY_ADMIN',
    canManageScope: roleName === 'ADMIN' || roleName === 'DEPUTY_ADMIN', canManageConfirmable: false,
    can: permission => permissions.includes(permission), enabledModuleSlugs: new Set(),
    memberLensActive: false, deputyHourlyRateViewEnabled: false, loyaltyAllowed: false,
    isFeatureVisible: () => true, isRouteAvailable: () => true,
    linkTo: target => `/teams/my-team/${target.path}`,
  }
}

describe('CMP-261127-1120 求人管理のサイドバー導線', () => {
  it('ADMIN と jobs.manage を持つ副管理者に出す', () => {
    expect(isSidebarItemVisible(item, context('ADMIN'))).toBe(true)
    expect(isSidebarItemVisible(item, context('DEPUTY_ADMIN', ['jobs.manage']))).toBe(true)
  })

  it('権限なしの副管理者に出さない', () => {
    expect(isSidebarItemVisible(item, context('DEPUTY_ADMIN'))).toBe(false)
  })

  it.each(['MEMBER', 'SUPPORTER', 'GUEST', 'SYSTEM_ADMIN', 'UNKNOWN', null])('権限を持っていても %s には出さない', (role) => {
    expect(isSidebarItemVisible(item, context(role, ['jobs.manage']))).toBe(false)
  })

  it('対象チームの権限に切り替わったら、他チームの管理者の資格を使わない', () => {
    expect(isSidebarItemVisible(item, context('ADMIN'))).toBe(true)
    expect(isSidebarItemVisible(item, context('MEMBER'))).toBe(false)
    expect(isSidebarItemVisible(item, context(null))).toBe(false)
  })

  it('メンバーレンズ中は管理者にも出さない', () => {
    expect(isSidebarItemVisible(item, { ...context('ADMIN'), memberLensActive: true })).toBe(false)
  })

  it('閉鎖中・機能ゲートOFF・未取得は権限があっても出さない', () => {
    expect(isSidebarItemVisible(item, { ...context('ADMIN'), isRouteAvailable: () => false })).toBe(false)
  })

  it('既存の表示ポリシーの拒否を上書きしない', () => {
    expect(isSidebarItemVisible(item, { ...context('ADMIN'), isFeatureVisible: () => false })).toBe(false)
  })

  it('組織の管理者の資格では出さない', () => {
    expect(isSidebarItemVisible(item, { ...context('ADMIN'), scopeType: 'organization' })).toBe(false)
  })
})
