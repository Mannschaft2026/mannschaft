import { featureForSidebar } from '~/constants/featureDisplay'
import type { SidebarItem } from '~/types/sidebar'
import { MANAGE_SHIFTS_PERMISSION, resolveShiftPermission } from '~/composables/useShiftPermission'
import { RECEIPT_MANAGE_PERMISSION, resolveReceiptManage } from '~/utils/receiptAccess'

/**
 * サイドバー項目・管理メニュー項目の可視判定（CMP-260902-1016）。
 *
 * BaseSidebar.vue の isItemVisible を純関数として抽出したもの。サイドバーと管理メニュー（設定ハブ）が
 * 同じ判定を通ることで、「サイドバーには出るのにメニューには無い（またはその逆）」を構造的に防ぐ。
 * 判定の順序は従来の BaseSidebar と同一（閉鎖・機能ゲート → access 個別判定 → 運営素通し → ロール・モジュール）。
 *
 * 運営（SYSTEM_ADMIN）の素通しは入力 operatorBypass として受け取り、このファイルは運営ロール名の文字列を持たない
 * （番人 sysadmin-bypass-guard の基準線を増やさない）。管理メニューは常に false を渡す
 * （docs/security/03_role_authority_model.md §3.6）。
 */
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
  can: (permission: string) => boolean
  enabledModuleSlugs: ReadonlySet<string>
  memberLensActive: boolean
  /** 運営の素通し。サイドバーの既存挙動を保つためだけの入力。管理メニューは常に false。 */
  operatorBypass: boolean
  deputyHourlyRateViewEnabled: boolean
  loyaltyAllowed: boolean
  /** featureForSidebar(item.path, scopeType) の結果を、表示ポリシーで見せてよいか */
  isFeatureVisible: (feature: string | undefined) => boolean
  /** useRouteAvailability().isRouteAvailable */
  isRouteAvailable: (to: string) => boolean
  /** 項目のリンク先。タブ遷移項目（リンクでない）は null */
  linkTo: (item: SidebarItem) => string | null
}

export function isSidebarItemVisible(item: SidebarItem, ctx: SidebarItemVisibilityContext): boolean {
  const feature = item.requiredRole === 'MEMBER' && !item.absolutePath ? featureForSidebar(item.path, ctx.scopeType) : undefined
  if (!ctx.isFeatureVisible(feature)) return false
  // リンク先が閉鎖中（閉鎖状態が未取得を含む）・機能ゲートが閉じている（OFF・未取得）項目は運営にも出さない（fail-closed）。
  // route 層の middleware も同じ判定で弾くため、踏めない導線を作らない（先行リリース A4-2。CMP-261201-2347）。
  // access による個別判定より先に見る。先に access で確定させるとゲートが効かない（CMP-261014-1425）。
  const to = ctx.linkTo(item)
  if (to !== null && !ctx.isRouteAvailable(to)) return false
  if (item.access === 'scope-admin') return !ctx.memberLensActive && ctx.isScopeAdmin
  // スコープの ADMIN・DEPUTY_ADMIN（BE の scopeAdminOrDeputy）。運営ロール単独には出さない（CMP-261211-1354 権限グループ）
  // モジュールを持つ項目（住民台帳。CMP-261226-0545）は、無効なスコープでは出さない。
  if (item.access === 'scope-admin-or-deputy' && item.moduleSlug !== null && !ctx.enabledModuleSlugs.has(item.moduleSlug)) return false
  if (item.access === 'scope-admin-or-deputy') return !ctx.memberLensActive && ctx.canManageScope
  // シフト管理（CMP-261125-2114）: ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ。
  if (item.access === 'shift-manage') return !ctx.memberLensActive && (ctx.isScopeAdmin || (ctx.roleName === 'DEPUTY_ADMIN' && ctx.can('MANAGE_SHIFTS')))
  // ブログ設定（CMP-261207-0833）: ADMIN、または MANAGE_CONTENT を持つ DEPUTY_ADMIN だけ（BE の BlogScopeSettingsAccessGuard と同じ）。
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
  // レンズが「メンバー」プレビュー中は素通しも効かせない（プレビューとして機能させる）。
  if (ctx.operatorBypass && !ctx.memberLensActive) return true
  // MEMBER 以上（SUPPORTER / GUEST / 未所属は除外）
  const isMember = ctx.roleName !== null && ctx.roleName !== 'SUPPORTER' && ctx.roleName !== 'GUEST'
  if (!isMember) return false
  if (item.moduleSlug !== null && !ctx.enabledModuleSlugs.has(item.moduleSlug)) return false
  if (ctx.memberLensActive) {
    // レンズ=メンバー: 実ロールに関わらず ADMIN/DEPUTY_ADMIN 項目は隠す（狭める方向のみ）。
    return item.requiredRole !== 'DEPUTY_ADMIN' && item.requiredRole !== 'ADMIN'
  }
  if (item.requiredRole === 'DEPUTY_ADMIN' && !ctx.isAdminOrDeputy) return false
  if (item.requiredRole === 'ADMIN' && !ctx.isAdmin) return false
  return true
}
