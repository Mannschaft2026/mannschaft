import type { SidebarItem } from '~/types/sidebar'

/**
 * スコープ（チーム・組織）の管理メニュー項目の共通定義（CMP-260902-1016）。
 *
 * 設定ハブ（AdminSettingsHub）と TeamSidebar / OrganizationSidebar の /admin/* 項目は、ここ 1 か所から組み立てる。
 * 項目の追加・権限・モジュール条件の変更を 1 か所にして、サイドバーとメニューの食い違いを構造的に防ぐ。
 * 新しいスコープ管理者向け /admin/* 画面を作ったら、ここに載せるか、番人
 * （tests/unit/guards/admin-menu-coverage-guard.spec.ts）の除外リストへ理由付きで載せる。
 *
 * この定義は権限・モジュールでは絞らない（出しうる項目の一覧）。可視判定は isSidebarItemVisible（useSidebarItemVisibility）。
 * 外部依存を持たない純関数にしてある（番人が node 環境で直接読む）。
 */
export type ScopeAdminMenuKey =
  | 'shift' | 'faq-settings' | 'public-settings' | 'todo-status-labels' | 'notification-credits'
  | 'line-settings' | 'sns-settings' | 'schedule-settings' | 'bulletin-categories'
  | 'receipts' | 'receipt-settings' | 'member-permissions' | 'vendors'

export type ScopeAdminMenuGroup = 'operations' | 'communication' | 'members' | 'money' | 'facility'

/** 表示順 */
export const SCOPE_ADMIN_MENU_GROUPS: readonly ScopeAdminMenuGroup[] = ['operations', 'communication', 'members', 'money', 'facility']

export interface ScopeAdminMenuScope {
  scopeType: 'team' | 'organization'
  slug: string
  /** 解決済みの数値スコープ ID（正の安全整数）。未確定・解決失敗は null */
  numericScopeId: number | null
}

export interface ScopeAdminMenuItem extends SidebarItem {
  key: ScopeAdminMenuKey
  group: ScopeAdminMenuGroup
  /** 遷移先が useScopeStore().current（数値 ID）か数値 scopeId クエリで動く画面か（/admin/* は true） */
  requiresNumericScopeId: boolean
}

type Role = SidebarItem['requiredRole']

function isValidNumericId(id: number | null): id is number {
  return id !== null && Number.isSafeInteger(id) && id > 0
}

function settingsItem(
  key: ScopeAdminMenuKey,
  group: ScopeAdminMenuGroup,
  labelKey: string,
  icon: string,
  requiredRole: Role,
): ScopeAdminMenuItem {
  return { key, group, labelKey, icon, path: `settings/${key}`, moduleSlug: null, requiredRole, requiresNumericScopeId: false }
}

function adminPageItem(
  key: ScopeAdminMenuKey,
  group: ScopeAdminMenuGroup,
  labelKey: string,
  icon: string,
  absolutePath: string,
  moduleSlug: string | null,
  requiredRole: Role,
  access?: SidebarItem['access'],
): ScopeAdminMenuItem {
  return { key, group, labelKey, icon, path: '', absolutePath, moduleSlug, requiredRole, access, requiresNumericScopeId: true }
}

/**
 * スコープで出しうる管理メニュー項目。numericScopeId が null のときは requiresNumericScopeId の項目を返さない
 * （/admin/* 画面は現在スコープの数値 ID で動くため、slug を数値 ID の代わりに流さない）。
 */
export function getScopeAdminMenuItems(scope: ScopeAdminMenuScope): ScopeAdminMenuItem[] {
  const isTeam = scope.scopeType === 'team'
  // サイドバーの既存ラベルをそのまま使う（チームと組織でキーの接頭辞が違う）。
  const sidebarKey = (name: string) => (isTeam ? `teamSidebar.item.${name}` : `orgSidebar.${name}`)

  const items: ScopeAdminMenuItem[] = []

  // ── settings/*（スコープ相対。slug で動く）。既存の設定ハブ 5 項目の導線・権限は不変 ──
  // シフト設定は設定ハブでは DEPUTY_ADMIN にも出す（現ハブ挙動の維持）。サイドバーの同項目は access 'shift-manage'
  // （MANAGE_SHIFTS 必須）でより厳しい。差はここで明文化したもので、画面側の BE 認可が最終判断をする。
  if (isTeam) items.push(settingsItem('shift', 'operations', 'teamShiftSettings.title', 'pi pi-sliders-h', 'DEPUTY_ADMIN'))
  items.push(settingsItem('faq-settings', 'communication', 'faq.settings.title', 'pi pi-question-circle', 'ADMIN'))
  // 公開設定・TODO ラベルはサイドバーに項目が無い（設定ハブだけの導線）。
  items.push(settingsItem('public-settings', 'communication', 'public.publicSettings.title', 'pi pi-globe', 'DEPUTY_ADMIN'))
  // TODO ラベルはチームでは副管理者にも閲覧のみで出す（設定ハブが「閲覧のみ」注記を付ける）。組織は ADMIN 限定。
  items.push(settingsItem('todo-status-labels', 'operations', 'todo.statusLabel.management.title', 'pi pi-list', isTeam ? 'DEPUTY_ADMIN' : 'ADMIN'))
  if (!isTeam) items.push(settingsItem('notification-credits', 'communication', 'notificationCredit.title', 'pi pi-bell', 'ADMIN'))

  // ── /admin/*（スコープ横断ルート。現在スコープの数値 ID で動く）。権限・モジュールはサイドバーの現行値 ──
  if (isValidNumericId(scope.numericScopeId)) {
    // LineBotConfigService / SnsFeedConfigService は checkAdminOrAbove。モジュール定義に対応スラッグが無いため moduleSlug は null。
    items.push(adminPageItem('line-settings', 'communication', sidebarKey('lineSettings'), 'pi pi-comment', '/admin/line-settings', null, 'DEPUTY_ADMIN'))
    items.push(adminPageItem('sns-settings', 'communication', sidebarKey('snsSettings'), 'pi pi-share-alt', '/admin/sns-settings', null, 'DEPUTY_ADMIN'))
    items.push(adminPageItem('schedule-settings', 'operations', sidebarKey('scheduleSettings'), 'pi pi-calendar-times', '/admin/schedule-settings', null, 'DEPUTY_ADMIN'))
    // カテゴリ CRUD は requireManageContent を要求する。
    items.push(adminPageItem('bulletin-categories', 'communication', sidebarKey('bulletinCategories'), 'pi pi-tags', '/admin/bulletin-categories', 'bulletin', 'DEPUTY_ADMIN'))
    // 領収書は ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ（CMP-261208-1107）。発行者設定は DEPUTY_ADMIN 以上。
    items.push(adminPageItem('receipts', 'money', sidebarKey('receipts'), 'pi pi-receipt', '/admin/receipts', 'payment', 'DEPUTY_ADMIN', 'receipt-manage'))
    items.push(adminPageItem('receipt-settings', 'money', sidebarKey('receiptSettings'), 'pi pi-id-card', '/admin/receipt-settings', 'payment', 'DEPUTY_ADMIN'))
    items.push(adminPageItem('member-permissions', 'members', sidebarKey('memberPermissions'), 'pi pi-user-edit', '/admin/member-permissions', null, 'ADMIN'))
    // 業者マスタはクエリで数値 scopeId を受ける（API へ slug を送らない）。
    const vendorScope = isTeam ? 'teams' : 'organizations'
    items.push(adminPageItem('vendors', 'facility', sidebarKey('vendors'), 'pi pi-briefcase', `/admin/vendors?scope=${vendorScope}&scopeId=${scope.numericScopeId}`, 'repair_longterm_plan', 'DEPUTY_ADMIN'))
  }
  return items
}

/** 項目のリンク先。absolutePath があればそれ、無ければスコープ配下の相対パス。 */
export function resolveScopeAdminMenuLink(item: ScopeAdminMenuItem, scope: ScopeAdminMenuScope): string {
  if (item.absolutePath !== undefined) return item.absolutePath
  return `/${scope.scopeType === 'team' ? 'teams' : 'organizations'}/${scope.slug}/${item.path}`
}
