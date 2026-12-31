/**
 * 試練（CMP-260902-1016 管理者向け管理メニュー）: サイドバー項目の可視判定を純関数へ抽出する。
 *
 * ## 実装側が満たすべきインターフェース（このテストが正本）
 *
 * ファイル: `frontend/app/composables/useSidebarItemVisibility.ts`
 *
 * ```ts
 * import type { SidebarItem } from '~/types/sidebar'
 *
 * export interface SidebarItemVisibilityContext {
 *   scopeType: 'team' | 'organization'
 *   // /me/permissions の roleName（未取得・取得失敗は null）
 *   roleName: string | null
 *   // 対象スコープの ADMIN 割当（useRoleAccess.isScopeAdmin。SYSTEM_ADMIN は含まない）
 *   isScopeAdmin: boolean
 *   // requiredRole 'ADMIN' の判定に使う値。サイドバーは useRoleAccess.isAdmin（従来どおり）、
 *   // 管理メニュー（設定ハブ）は isScopeAdmin を渡す（SYSTEM_ADMIN 単独を ADMIN 扱いしない）
 *   isAdmin: boolean
 *   // requiredRole 'DEPUTY_ADMIN' の判定に使う値。サイドバーは useRoleAccess.isAdminOrDeputy、
 *   // 管理メニューは「スコープの ADMIN / DEPUTY_ADMIN（兼任確認済みを含む）」を渡す
 *   isAdminOrDeputy: boolean
 *   // access 'scope-admin-or-deputy' の判定に使う値（対象スコープの ADMIN・DEPUTY_ADMIN 割当。BE の scopeAdminOrDeputy。
 *   // 運営ロール単独は含まない。CMP-261211-1354）
 *   canManageScope: boolean
 *   can: (permission: string) => boolean
 *   enabledModuleSlugs: ReadonlySet<string>
 *   memberLensActive: boolean
 *   // 運営（SYSTEM_ADMIN）の素通し入力 operatorBypass は撤去した（CMP-261020-1531 PR-A1。本番では常に false だった。
 *   // docs/security/03_role_authority_model.md §3.6）。roleName は MEMBER・DEPUTY_ADMIN・ADMIN の許可リストで判定する。
 *   deputyHourlyRateViewEnabled: boolean
 *   loyaltyAllowed: boolean
 *   // featureForSidebar(item.path, scopeType) の結果を受けて表示ポリシーで見せてよいか
 *   isFeatureVisible: (feature: string | undefined) => boolean
 *   // useRouteAvailability().isRouteAvailable
 *   isRouteAvailable: (to: string) => boolean
 *   // 項目のリンク先（absolutePath ?? `${base}/${path}`）。リンク先が無ければ null
 *   linkTo: (item: SidebarItem) => string | null
 * }
 *
 * export function isSidebarItemVisible(item: SidebarItem, ctx: SidebarItemVisibilityContext): boolean
 * ```
 *
 * 挙動は現行の BaseSidebar.vue の isItemVisible と同一（判定順も同じ）。BaseSidebar はこの関数を呼ぶだけにする
 * （既存の BaseSidebar.spec.ts / AdminLinksPhase3.spec.ts が挙動不変の番人）。
 */
import { describe, expect, it } from 'vitest'
import type { SidebarItem } from '../types/sidebar'
import {
  canOpenScopeSidebar, isSidebarItemVisible,
  type SidebarItemVisibilityContext,
} from './useSidebarItemVisibility'

function ctx(overrides: Partial<SidebarItemVisibilityContext> = {}): SidebarItemVisibilityContext {
  return {
    scopeType: 'team',
    roleName: 'ADMIN',
    isScopeAdmin: true,
    isAdmin: true,
    isAdminOrDeputy: true,
    canManageScope: true,
    canManageConfirmable: true,
    can: () => false,
    enabledModuleSlugs: new Set(['bulletin', 'payment', 'repair_longterm_plan']),
    memberLensActive: false,
    deputyHourlyRateViewEnabled: false,
    loyaltyAllowed: false,
    isFeatureVisible: () => true,
    isRouteAvailable: () => true,
    linkTo: (item) => item.absolutePath ?? (item.path === '' ? null : `/teams/sample/${item.path}`),
    ...overrides,
  }
}

const lineSettings: SidebarItem = { labelKey: 'x', icon: '', path: '', absolutePath: '/admin/line-settings', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN' }
const bulletin: SidebarItem = { labelKey: 'x', icon: '', path: '', absolutePath: '/admin/bulletin-categories', moduleSlug: 'bulletin', requiredRole: 'DEPUTY_ADMIN' }
const memberPermissions: SidebarItem = { labelKey: 'x', icon: '', path: '', absolutePath: '/admin/member-permissions', moduleSlug: null, requiredRole: 'ADMIN' }
const receipts: SidebarItem = { labelKey: 'x', icon: '', path: '', absolutePath: '/admin/receipts', moduleSlug: 'payment', requiredRole: 'DEPUTY_ADMIN', access: 'receipt-manage' }
const hourlyRate: SidebarItem = { labelKey: 'x', icon: '', path: 'settings/hourly-rate', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'shift-hourly-rate' }

describe('isSidebarItemVisible（BaseSidebar.isItemVisible の純関数化）', () => {
  it('AC-4: SYSTEM_ADMIN 単独（所属ロールなし）には管理項目を一切見せない', () => {
    const sysadmin = ctx({ roleName: 'SYSTEM_ADMIN', isScopeAdmin: false, isAdmin: false, isAdminOrDeputy: false })
    for (const item of [lineSettings, bulletin, memberPermissions, receipts]) {
      expect(isSidebarItemVisible(item, sysadmin)).toBe(false)
    }
  })

  it('CMP-261020-1531 AC-01: SYSTEM_ADMIN 単独は判定材料がすべて真でも常に false（素通し入力 operatorBypass の撤去）', () => {
    // 旧テスト「operatorBypass=true なら SYSTEM_ADMIN に出す」の置き換え（§6。入力の撤去）。
    const sysadmin = ctx({
      roleName: 'SYSTEM_ADMIN', isScopeAdmin: true, isAdmin: true, isAdminOrDeputy: true, canManageScope: true,
      can: () => true, loyaltyAllowed: true, deputyHourlyRateViewEnabled: true,
    })
    for (const item of [lineSettings, bulletin, memberPermissions, receipts, hourlyRate]) {
      expect(isSidebarItemVisible(item, sysadmin)).toBe(false)
    }
  })

  it('AC-5: DEPUTY_ADMIN には ADMIN 限定（member-permissions）を出さず、DEPUTY 項目は出す', () => {
    const deputy = ctx({ roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false, isAdminOrDeputy: true })
    expect(isSidebarItemVisible(memberPermissions, deputy)).toBe(false)
    expect(isSidebarItemVisible(lineSettings, deputy)).toBe(true)
  })

  it.each([
    { label: 'ADMIN', c: { roleName: 'ADMIN', isScopeAdmin: true }, visible: true },
    { label: 'RECEIPT_MANAGE 委譲 DEPUTY_ADMIN', c: { roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false, can: (p: string) => p === 'RECEIPT_MANAGE' }, visible: true },
    { label: '委譲なし DEPUTY_ADMIN', c: { roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false }, visible: false },
    { label: 'RECEIPT_MANAGE 付き MEMBER', c: { roleName: 'MEMBER', isScopeAdmin: false, isAdmin: false, isAdminOrDeputy: false, can: (p: string) => p === 'RECEIPT_MANAGE' }, visible: false },
  ])('AC-5: receipts は ADMIN か RECEIPT_MANAGE 委譲 DEPUTY のみ（$label → $visible）', ({ c, visible }) => {
    expect(isSidebarItemVisible(receipts, ctx(c))).toBe(visible)
  })

  it('AC-6: MEMBER / GUEST / 未所属（roleName=null）には管理項目を出さない', () => {
    for (const roleName of ['MEMBER', 'GUEST', 'SUPPORTER', null]) {
      const c = ctx({ roleName, isScopeAdmin: false, isAdmin: false, isAdminOrDeputy: false })
      expect(isSidebarItemVisible(lineSettings, c)).toBe(false)
      expect(isSidebarItemVisible(memberPermissions, c)).toBe(false)
    }
  })

  it('AC-8: モジュール無効（bulletin / payment）の項目は ADMIN にも出さない', () => {
    const noModules = ctx({ enabledModuleSlugs: new Set() })
    expect(isSidebarItemVisible(bulletin, noModules)).toBe(false)
    expect(isSidebarItemVisible(receipts, noModules)).toBe(false)
    expect(isSidebarItemVisible(lineSettings, noModules)).toBe(true)
  })

  it('AC-8: isRouteAvailable=false の項目は ADMIN にも DEPUTY_ADMIN にも出さない（access 判定より先に見る）', () => {
    const closed = (to: string) => to !== '/admin/line-settings' && to !== '/admin/receipts'
    expect(isSidebarItemVisible(lineSettings, ctx({ isRouteAvailable: closed }))).toBe(false)
    expect(isSidebarItemVisible(receipts, ctx({ isRouteAvailable: closed }))).toBe(false)
    expect(isSidebarItemVisible(lineSettings, ctx({ roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false, isRouteAvailable: closed }))).toBe(false)
    expect(isSidebarItemVisible(memberPermissions, ctx({ isRouteAvailable: closed }))).toBe(true)
  })

  it('AC-10: 時給閲覧設定が未取得・取得失敗（false）のとき、MANAGE_SHIFTS 無し副管理者に時給設定を出さない（安全側）', () => {
    const deputy = { roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false, isAdminOrDeputy: true }
    expect(isSidebarItemVisible(hourlyRate, ctx({ ...deputy, deputyHourlyRateViewEnabled: false }))).toBe(false)
    expect(isSidebarItemVisible(hourlyRate, ctx({ ...deputy, deputyHourlyRateViewEnabled: true }))).toBe(true)
  })

  it('AC-6: メンバーレンズ中は管理項目を隠す（実ロールの昇格に使わない）', () => {
    expect(isSidebarItemVisible(lineSettings, ctx({ memberLensActive: true }))).toBe(false)
    expect(isSidebarItemVisible(memberPermissions, ctx({ memberLensActive: true }))).toBe(false)
  })

  it('CMP-261211-1354: scope-admin-or-deputy は canManageScope で判定し、運営の素通し・メンバーレンズでは出さない', () => {
    const permissionGroups: SidebarItem = { labelKey: 'x', icon: '', path: 'permission-groups', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN', access: 'scope-admin-or-deputy' }
    const deputy = { roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false, isAdminOrDeputy: true }
    expect(isSidebarItemVisible(permissionGroups, ctx({ ...deputy, canManageScope: true }))).toBe(true)
    expect(isSidebarItemVisible(permissionGroups, ctx({ ...deputy, canManageScope: false }))).toBe(false)
    // 運営ロール単独（スコープ割当なし）には出さない
    expect(isSidebarItemVisible(permissionGroups, ctx({ roleName: 'SYSTEM_ADMIN', isScopeAdmin: false, isAdmin: true, isAdminOrDeputy: true, canManageScope: false }))).toBe(false)
    expect(isSidebarItemVisible(permissionGroups, ctx({ canManageScope: true, memberLensActive: true }))).toBe(false)
  })

  it('CMP-261226-0545: scope-admin-or-deputy でもモジュールを持つ項目は、そのモジュールが有効なときだけ出す', () => {
    const residents: SidebarItem = { labelKey: 'x', icon: '', path: 'residents', moduleSlug: 'resident_register', requiredRole: 'DEPUTY_ADMIN', access: 'scope-admin-or-deputy' }
    const enabled = new Set(['resident_register'])
    expect(isSidebarItemVisible(residents, ctx({ canManageScope: true, enabledModuleSlugs: enabled }))).toBe(true)
    expect(isSidebarItemVisible(residents, ctx({ canManageScope: true, enabledModuleSlugs: new Set(['other']) }))).toBe(false)
    expect(isSidebarItemVisible(residents, ctx({ canManageScope: true, enabledModuleSlugs: new Set() }))).toBe(false)
    expect(isSidebarItemVisible(residents, ctx({ roleName: 'SYSTEM_ADMIN', canManageScope: true, enabledModuleSlugs: enabled }))).toBe(false)
    expect(isSidebarItemVisible(residents, ctx({ canManageScope: false, enabledModuleSlugs: enabled }))).toBe(false)
    expect(isSidebarItemVisible(residents, ctx({ canManageScope: true, enabledModuleSlugs: enabled, memberLensActive: true }))).toBe(false)
  })
})

describe('CMP-261226-0029: サポーターの例外（supporterAccess）と、メニューを出すロール（canOpenScopeSidebar）', () => {
  const safety: SidebarItem = { labelKey: 'x', icon: '', path: 'safety', moduleSlug: 'safety_check', requiredRole: 'MEMBER', supporterAccess: true }
  const supporter = { roleName: 'SUPPORTER', isScopeAdmin: false, isAdmin: false, isAdminOrDeputy: false, enabledModuleSlugs: new Set(['safety_check']) }

  it('A-6: メニューを出すのは ADMIN・DEPUTY_ADMIN・MEMBER・SUPPORTER だけ。GUEST・SYSTEM_ADMIN・未知・空・null・undefined は出さない', () => {
    for (const role of ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER', 'SUPPORTER']) expect(canOpenScopeSidebar(role), role).toBe(true)
    for (const role of ['GUEST', 'SYSTEM_ADMIN', 'OWNER', 'supporter', '', null, undefined]) expect(canOpenScopeSidebar(role), String(role)).toBe(false)
  })

  it('A-4: SUPPORTER には supporterAccess の項目だけを出す（印の無い同じ項目は出さない）', () => {
    expect(isSidebarItemVisible(safety, ctx(supporter))).toBe(true)
    expect(isSidebarItemVisible({ ...safety, supporterAccess: undefined }, ctx(supporter))).toBe(false)
  })

  it('A-8: 表示設定・閉鎖・モジュールの判定は SUPPORTER にもそのまま掛かる', () => {
    expect(isSidebarItemVisible(safety, ctx({ ...supporter, isFeatureVisible: () => false }))).toBe(false)
    expect(isSidebarItemVisible(safety, ctx({ ...supporter, isRouteAvailable: () => false }))).toBe(false)
    expect(isSidebarItemVisible(safety, ctx({ ...supporter, enabledModuleSlugs: new Set() }))).toBe(false)
  })

  it('A-6: supporterAccess の項目でも GUEST・SYSTEM_ADMIN・未知・null には出さない', () => {
    for (const roleName of ['GUEST', 'SYSTEM_ADMIN', 'OWNER', null]) {
      expect(isSidebarItemVisible(safety, ctx({ ...supporter, roleName, isScopeAdmin: true, isAdmin: true, isAdminOrDeputy: true })), String(roleName)).toBe(false)
    }
  })
})
