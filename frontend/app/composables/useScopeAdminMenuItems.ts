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
  /** 遷移先が数値スコープ ID で動く画面か（/admin/* は true。リンクは対象スコープをクエリ scope / scopeId で運ぶ） */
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
export function getScopeAdminMenuItems(
  scope: ScopeAdminMenuScope,
  // 閉鎖先・機能別キー OFF の画面の項目は出さない（先行リリース AC-8。呼び出し側が useRouteAvailability().isRouteAvailable を渡す）。
  // 既定は全開（権限判定など、表示以外の用途で定義を引く呼び出し用）。
  isRouteAvailable: (to: string) => boolean = () => true,
): ScopeAdminMenuItem[] {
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

  // ── /admin/*（スコープ横断ルート）。権限・モジュールはサイドバーの現行値 ──
  // リンクは対象スコープ（種別＋数値 ID）をクエリで運ぶ（AC-7 Codex再検分P1）。/admin/* 画面の多くは
  // useScopeStore().current で動き、current は新しいタブでは共有 localStorage（＝別タブで最後に開いた団体）から
  // 復元される。リンクにスコープが無いと「A のメニューから開いた画面が B を操作する」ため、遷移先のミドルウェア
  // （middleware/admin-scope-query.ts）がクエリのスコープの所属・ロールを確かめてから current をそれに揃える。
  if (isValidNumericId(scope.numericScopeId)) {
    const query = buildAdminScopeQuery(scope.scopeType, scope.numericScopeId)
    const page = (path: string) => `${path}?${query}`
    // LineBotConfigService / SnsFeedConfigService は checkAdminOrAbove。モジュール定義に対応スラッグが無いため moduleSlug は null。
    const adminPages: ScopeAdminMenuItem[] = [
      adminPageItem('line-settings', 'communication', sidebarKey('lineSettings'), 'pi pi-comment', page('/admin/line-settings'), null, 'DEPUTY_ADMIN'),
      adminPageItem('sns-settings', 'communication', sidebarKey('snsSettings'), 'pi pi-share-alt', page('/admin/sns-settings'), null, 'DEPUTY_ADMIN'),
      adminPageItem('schedule-settings', 'operations', sidebarKey('scheduleSettings'), 'pi pi-calendar-times', page('/admin/schedule-settings'), null, 'DEPUTY_ADMIN'),
      // カテゴリ CRUD は requireManageContent を要求するので、ADMIN と MANAGE_CONTENT の DEPUTY_ADMIN だけに出す。
      // requiredRole（admin-scope-query の入口）は DEPUTY_ADMIN のまま（委任なしでも一覧の閲覧はできる）。
      adminPageItem('bulletin-categories', 'communication', sidebarKey('bulletinCategories'), 'pi pi-tags', page('/admin/bulletin-categories'), 'bulletin', 'DEPUTY_ADMIN', 'content-manage'),
      // 領収書は ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ（CMP-261208-1107）。発行者設定は DEPUTY_ADMIN 以上。
      adminPageItem('receipts', 'money', sidebarKey('receipts'), 'pi pi-receipt', page('/admin/receipts'), 'payment', 'DEPUTY_ADMIN', 'receipt-manage'),
      adminPageItem('receipt-settings', 'money', sidebarKey('receiptSettings'), 'pi pi-id-card', page('/admin/receipt-settings'), 'payment', 'DEPUTY_ADMIN'),
      adminPageItem('member-permissions', 'members', sidebarKey('memberPermissions'), 'pi pi-user-edit', page('/admin/member-permissions'), null, 'ADMIN'),
      // 業者マスタは従来からクエリの数値 scopeId で動く（API へ slug を送らない）。他の項目もこの形式に揃えた。
      adminPageItem('vendors', 'facility', sidebarKey('vendors'), 'pi pi-briefcase', page('/admin/vendors'), 'repair_longterm_plan', 'DEPUTY_ADMIN'),
    ]
    items.push(...adminPages.filter(item => isRouteAvailable(item.absolutePath ?? '')))
  }
  return items
}

/** クエリ `scope` の値（業者マスタ `/admin/vendors` の既存形式に揃える）。 */
export type AdminScopeQueryName = 'teams' | 'organizations'

/** /admin/* へ対象スコープを運ぶクエリ（`scope=teams|organizations&scopeId=<数値 ID>`）。slug は運ばない。 */
export function buildAdminScopeQuery(scopeType: 'team' | 'organization', numericScopeId: number): string {
  return `scope=${scopeType === 'team' ? 'teams' : 'organizations'}&scopeId=${numericScopeId}`
}

export interface AdminScopeQuery {
  scopeType: 'team' | 'organization'
  numericScopeId: number
}

/**
 * クエリの 1 キーを読む。キーが無い（または値が undefined）なら undefined（＝指定なし）。
 * 値なしのキー（`?scope`。Vue Router は null を渡す）・空文字・配列（単要素を含む）・文字列以外は null（＝不正値）。
 * 「値なし」を指定なしに倒すと、拒否されずに復元済みの別団体で開いてしまう（AC-7 Codex3 P2-b）。
 * 配列は単要素でも受理しない: 画面側の解釈と食い違うと、所属確認したスコープと別のスコープの API を呼ぶため
 * （`{ scope: ['organizations'] }` を組織として確認し、画面がチームとして扱った。AC-7 Codex9 P2）。
 */
function singleQueryValue(query: Record<string, unknown>, key: string): string | null | undefined {
  if (!Object.prototype.hasOwnProperty.call(query, key)) return undefined
  const value = query[key]
  if (value === undefined) return undefined
  return typeof value === 'string' && value !== '' ? value : null
}

/**
 * ルートのクエリから対象スコープを読む。`scope` と `scopeId` がどちらも無ければ null（スコープ指定なし）、
 * 片方だけ・値なし（`?scope`）・空文字・種別が team/organization 以外・scopeId が正の安全整数の 10 進表記でない
 * （slug・0・負数・小数）なら 'invalid'。
 */
export function parseAdminScopeQuery(query: Record<string, unknown>): AdminScopeQuery | null | 'invalid' {
  const scope = singleQueryValue(query, 'scope')
  const scopeId = singleQueryValue(query, 'scopeId')
  if (scope === undefined && scopeId === undefined) return null
  if (scope !== 'teams' && scope !== 'organizations') return 'invalid'
  if (typeof scopeId !== 'string' || !/^[1-9]\d*$/.test(scopeId)) return 'invalid'
  const id = Number(scopeId)
  if (!isValidNumericId(id)) return 'invalid'
  return { scopeType: scope === 'teams' ? 'team' : 'organization', numericScopeId: id }
}

/**
 * ルーターと同じ規則でパスを正規化する（Vue Router の既定 `strict: false`・`sensitive: false` に揃える）。
 * 末尾スラッシュ 1 つを落とし、英字の大小を区別しない。`/admin/member-permissions/` や `/admin/Member-Permissions` は
 * ルーターでは同じ画面に解決されるため、必要ロールの引き当ても同じ項目にする（AC-6 Codex3 P2-a）。
 */
export function normalizeAdminPagePath(path: string): string {
  const pathname = path.split('?')[0]!.split('#')[0]!
  const trimmed = pathname.length > 1 && pathname.endsWith('/') ? pathname.slice(0, -1) : pathname
  return trimmed.toLowerCase()
}

/**
 * パスが共通定義のどの /admin/* 項目の遷移先か（ルーターと同じ正規化で比べる）。該当しなければ null。
 * 呼び出し側は null を「必要ロール不明」として拒否側に倒すこと（低い権限へフォールバックしない）。
 */
export function findScopeAdminPageItem(scopeType: 'team' | 'organization', path: string): ScopeAdminMenuItem | null {
  const normalized = normalizeAdminPagePath(path)
  const items = getScopeAdminMenuItems({ scopeType, slug: '', numericScopeId: 1 })
  return items.find(item => item.requiresNumericScopeId && normalizeAdminPagePath(item.absolutePath ?? '') === normalized) ?? null
}

/**
 * 管理メニュー（設定ハブ・サイドバー）には出さないが、クエリ付きリンクで開く /admin/* 画面と必要ロール。
 * 管理者ダッシュボードは管理コンソールのカードから開く。
 */
const UNLISTED_ADMIN_PAGE_ROLES: ReadonlyMap<string, Role> = new Map([['/admin/dashboard', 'DEPUTY_ADMIN']])

/**
 * クエリ付きリンクで開いた /admin/* 画面の必要ロール。どこにも定義の無いページは null
 * （呼び出し側は拒否する）。
 */
export function findAdminPageRequiredRole(scopeType: 'team' | 'organization', path: string): Role | null {
  return UNLISTED_ADMIN_PAGE_ROLES.get(normalizeAdminPagePath(path))
    ?? findScopeAdminPageItem(scopeType, path)?.requiredRole
    ?? null
}

/** 項目のリンク先。absolutePath があればそれ、無ければスコープ配下の相対パス。 */
export function resolveScopeAdminMenuLink(item: ScopeAdminMenuItem, scope: ScopeAdminMenuScope): string {
  if (item.absolutePath !== undefined) return item.absolutePath
  return `/${scope.scopeType === 'team' ? 'teams' : 'organizations'}/${scope.slug}/${item.path}`
}
