import { featureForSidebar } from '~/constants/featureDisplay'
import type { SidebarItem } from '~/types/sidebar'
import { MANAGE_SHIFTS_PERMISSION, resolveShiftPermission } from '~/composables/useShiftPermission'
import { RECEIPT_MANAGE_PERMISSION, resolveReceiptManage } from '~/utils/receiptAccess'

/**
 * サイドバー項目・管理メニュー項目の可視判定（CMP-260902-1016）。
 *
 * BaseSidebar.vue の isItemVisible を純関数として抽出したもの。サイドバーと管理メニュー（設定ハブ）が
 * 同じ判定を通ることで、「サイドバーには出るのにメニューには無い（またはその逆）」を構造的に防ぐ。
 * 判定の順序: 閉鎖・機能ゲート → ロールの許可リスト → モジュール → access の個別判定 → レンズ・ロール段（CMP-261020-1531）。
 *
 * 運営（SYSTEM_ADMIN）の素通しは持たない。運営ロール単独は許可リストに無いので何も出さない
 * （docs/security/03_role_authority_model.md §3.6）。このファイルは運営ロール名の文字列を持たない
 * （番人 sysadmin-bypass-guard の基準線を増やさない）。
 */

/** 項目を出しうるロール（許可リスト）。未知のロール・null・所属の無いロールは通さない。 */
const SCOPE_MEMBER_ROLES: readonly string[] = ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER']
/** メニューを出すロール。サポーターは supporterAccess の付いた項目（安否確認）だけの例外（CMP-261226-0029）。 */
const SCOPE_SIDEBAR_ROLES: readonly string[] = [...SCOPE_MEMBER_ROLES, 'SUPPORTER']

/**
 * チーム・組織のメニュー（ハンバーガーと Drawer）を出すロールか。枠の 4 か所（layouts/team・organization、
 * pages/teams・organizations の [slug]）と BaseSidebar がこの 1 つを使う。
 * 許可したロールだけを通し、GUEST・運営・未知のロール・null（未所属・取得失敗）には出さない（fail-closed）。
 */
export function canOpenScopeSidebar(roleName: string | null | undefined): boolean {
  return typeof roleName === 'string' && SCOPE_SIDEBAR_ROLES.includes(roleName)
}

export interface SidebarItemVisibilityContext {
  scopeType: 'team' | 'organization'
  /** /me/permissions の roleName（未取得・取得失敗は null） */
  roleName: string | null
  /** 対象スコープの ADMIN 割当（useRoleAccess.isScopeAdmin。運営ロール単独は含まない） */
  isScopeAdmin: boolean
  /** requiredRole 'ADMIN' の判定に使う値（サイドバーは useRoleAccess.isAdmin、管理メニューは isScopeAdmin） */
  isAdmin: boolean
  /** requiredRole 'DEPUTY_ADMIN' の判定に使う値（サイドバーは useRoleAccess.isAdminOrDeputy、管理メニューはスコープの ADMIN / DEPUTY_ADMIN） */
  isAdminOrDeputy: boolean
  /**
   * access 'scope-admin-or-deputy' の判定に使う値: 対象スコープの ADMIN・DEPUTY_ADMIN 割当（BE の scopeAdminOrDeputy。
   * 運営ロール単独は含まない。CMP-261211-1354 権限グループ）。サイドバーは useRoleAccess.canManageScope、
   * 管理メニューはスコープの ADMIN / DEPUTY_ADMIN。
   */
  canManageScope: boolean
  /**
   * access 'confirmable-manage' の判定に使う値: クイック確認を管理できるか（useRoleAccess.canManageConfirmable。
   * BE の /me/permissions.canManageConfirmable、旧 BE は代用の式。CMP-261020-1531）。
   */
  canManageConfirmable: boolean
  can: (permission: string) => boolean
  enabledModuleSlugs: ReadonlySet<string>
  memberLensActive: boolean
  deputyHourlyRateViewEnabled: boolean
  loyaltyAllowed: boolean
  /** featureForSidebar(item.path, scopeType) の結果を、表示ポリシーで見せてよいか */
  isFeatureVisible: (feature: string | undefined) => boolean
  /** useRouteAvailability().isRouteAvailable */
  isRouteAvailable: (to: string) => boolean
  /** 項目のリンク先。リンク先が無ければ null（閉鎖判定をしない） */
  linkTo: (item: SidebarItem) => string | null
}

export function isSidebarItemVisible(item: SidebarItem, ctx: SidebarItemVisibilityContext): boolean {
  const feature = item.requiredRole === 'MEMBER' && !item.absolutePath ? featureForSidebar(item.path, ctx.scopeType) : undefined
  if (!ctx.isFeatureVisible(feature)) return false
  // リンク先が閉鎖中（閉鎖状態が未取得を含む）・機能ゲートが閉じている（OFF・未取得）項目は誰にも出さない（fail-closed）。
  // route 層の middleware も同じ判定で弾くため、踏めない導線を作らない（先行リリース A4-2。CMP-261201-2347）。
  // access による個別判定より先に見る。先に access で確定させるとゲートが効かない（CMP-261014-1425）。
  const to = ctx.linkTo(item)
  if (to !== null && !ctx.isRouteAvailable(to)) return false
  // ロールの許可リスト。MEMBER 以上と、supporterAccess の付いた項目だけ SUPPORTER を通す。
  // access の分岐より前で落とし、個別判定の材料がそろっていても他のロールには出さない。
  const allowedRoles = item.supporterAccess === true ? SCOPE_SIDEBAR_ROLES : SCOPE_MEMBER_ROLES
  if (ctx.roleName === null || !allowedRoles.includes(ctx.roleName)) return false
  // モジュール判定も access の分岐より前（掲示板カテゴリや住民台帳〔CMP-261226-0545〕のように access とモジュールの両方を持つ項目がある）。
  if (item.moduleSlug !== null && !ctx.enabledModuleSlugs.has(item.moduleSlug)) return false
  if (item.access === 'scope-admin') return !ctx.memberLensActive && ctx.isScopeAdmin
  // スコープの ADMIN・DEPUTY_ADMIN（BE の scopeAdminOrDeputy）。運営ロール単独には出さない（CMP-261211-1354 権限グループ）
  if (item.access === 'scope-admin-or-deputy') return !ctx.memberLensActive && ctx.canManageScope
  // クイック確認（CMP-261020-1531）: BE の判定値 canManageConfirmable（送信・宛先プレビューの門と同じ）。ロールや権限から組み立て直さない。
  if (item.access === 'confirmable-manage') return !ctx.memberLensActive && ctx.canManageConfirmable
  // 求人管理（CMP-261127-1120）: チーム ADMIN、または jobs.manage を持つ DEPUTY_ADMIN だけ。
  if (item.access === 'jobs-manage') return ctx.scopeType === 'team' && !ctx.memberLensActive && (ctx.isScopeAdmin || (ctx.roleName === 'DEPUTY_ADMIN' && ctx.can('jobs.manage')))
  // シフト管理（CMP-261125-2114）: ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ。
  if (item.access === 'shift-manage') return !ctx.memberLensActive && (ctx.isScopeAdmin || (ctx.roleName === 'DEPUTY_ADMIN' && ctx.can('MANAGE_SHIFTS')))
  // ブログ設定（CMP-261207-0833）・掲示板カテゴリ（CMP-261020-1531）: ADMIN、または MANAGE_CONTENT を持つ DEPUTY_ADMIN だけ。
  if (item.access === 'content-manage') return !ctx.memberLensActive && (ctx.isScopeAdmin || (ctx.roleName === 'DEPUTY_ADMIN' && ctx.can('MANAGE_CONTENT')))
  // 時給設定（CMP-261125-2114）: ADMIN・MANAGE_SHIFTS 付き副管理者・時給閲覧切替が ON の副管理者だけ。
  if (item.access === 'shift-hourly-rate') {
    if (ctx.memberLensActive) return false
    return resolveShiftPermission({
      roleName: ctx.roleName,
      isScopeAdmin: ctx.isScopeAdmin,
      permissions: ctx.can(MANAGE_SHIFTS_PERMISSION) ? [MANAGE_SHIFTS_PERMISSION] : [],
      deputyShiftViewEnabled: false,
      deputyHourlyRateViewEnabled: ctx.deputyHourlyRateViewEnabled,
    }).canViewHourlyRate
  }
  if (item.access === 'loyalty-operate') return !ctx.memberLensActive && ctx.loyaltyAllowed
  // 組織で付与された予算の読取権限を確認してから共通の表示判定へ進む。
  if (item.access === 'shift-budget-view'
    && (ctx.scopeType !== 'organization' || ctx.memberLensActive || !ctx.can('BUDGET_VIEW'))) return false
  // 領収書（CMP-261208-1107）: ADMIN、または RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ。運営でも出さない。モジュール判定は残す。
  if (item.access === 'receipt-manage') {
    if (ctx.memberLensActive) return false
    if (item.moduleSlug !== null && !ctx.enabledModuleSlugs.has(item.moduleSlug)) return false
    return resolveReceiptManage({
      isScopeAdmin: ctx.isScopeAdmin,
      roleName: ctx.roleName,
      permissions: ctx.can(RECEIPT_MANAGE_PERMISSION) ? [RECEIPT_MANAGE_PERMISSION] : [],
    })
  }
  if (ctx.memberLensActive) {
    // レンズ=メンバー: 実ロールに関わらず ADMIN/DEPUTY_ADMIN 項目は隠す（狭める方向のみ）。
    return item.requiredRole !== 'DEPUTY_ADMIN' && item.requiredRole !== 'ADMIN'
  }
  if (item.requiredRole === 'DEPUTY_ADMIN' && !ctx.isAdminOrDeputy) return false
  if (item.requiredRole === 'ADMIN' && !ctx.isAdmin) return false
  return true
}
