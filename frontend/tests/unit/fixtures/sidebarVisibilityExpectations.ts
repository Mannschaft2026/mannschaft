/**
 * CMP-261020-1531 AC-1531-01: チーム・組織サイドバーの期待可視表（fixture）。
 *
 * 陣立て書 §4.1 ①（メニュー表示）を、項目（labelKey）× 利用者の類型（ペルソナ）で書き下したもの。
 * 判定の実体（isSidebarItemVisible）や項目定義（TeamSidebar / OrganizationSidebar）からは導かず、手で書く。
 * 定義に無い項目・表に無い項目は、試験（tests/unit/components/SidebarVisibilityMatrix.spec.ts）が赤にする。
 *
 * 前提（基準の状態）: 全モジュール有効・機能の表示設定は全表示・全ルート利用可能・メンバーレンズ OFF・
 * 数値スコープ ID 解決済み・学校テンプレートで学校の閲覧と時限記録の資格あり。
 *
 * クイック確認（PR-A2・AC-1531-05）: 資格は /me/permissions の canManageConfirmable（BE の判定値。V216 の既定付与で全 DEPUTY_ADMIN が
 * SEND_NOTIFICATION を持つので、新 BE では委任なしの DEPUTY も true、MEMBER は SEND_NOTIFICATION があっても false）。
 * 値の無い旧 BE の類型（*-old）は代用の式（isScopeAdmin || (DEPUTY_ADMIN && SEND_NOTIFICATION)）で判定し、委任なしの DEPUTY は false
 * （既知の制約）。新 BE の明示的な false（D+N-false）は代用の式で上書きしない。
 */

/** 利用者の類型。API（/me/permissions）の応答の形で定義する。 */
export interface PersonaPermission {
  roleName: string | null
  permissions: string[]
  scopeAdmin?: boolean
  scopeAdminOrDeputy?: boolean
  /** チームのシフト設定「他メンバーの時給の閲覧を許可」（MANAGE_SHIFTS の無い副管理者だけが取得する） */
  deputyHourlyRateViewEnabled?: boolean
  /** クイック確認の資格（BE の hasAdminOrPermissionInScope(…, SEND_NOTIFICATION)。旧 BE は返さない） */
  canManageConfirmable?: boolean
}

export const PERSONAS = {
  /** ADMIN */
  'A': { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true, canManageConfirmable: true },
  /** 委任なしの DEPUTY_ADMIN（新 BE。クイック確認は V216 の既定付与で true） */
  'D-': { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true },
  /** 委任なしの DEPUTY_ADMIN（旧 BE: scopeAdmin 等・canManageConfirmable を返さない。クイック確認は既知の制約で false） */
  'D-old': { roleName: 'DEPUTY_ADMIN', permissions: [] },
  /** 権限グループが空の DEPUTY_ADMIN（新 BE。D- と同じ結果になるべき。AC-07a） */
  'D0': { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true },
  /** MANAGE_CONTENT を委任された DEPUTY_ADMIN */
  'D+C': { roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_CONTENT'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true },
  /** MANAGE_SHIFTS を委任された DEPUTY_ADMIN */
  'D+S': { roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_SHIFTS'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true },
  /** RECEIPT_MANAGE を委任された DEPUTY_ADMIN */
  'D+R': { roleName: 'DEPUTY_ADMIN', permissions: ['RECEIPT_MANAGE'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true },
  /** SEND_NOTIFICATION を委任された DEPUTY_ADMIN */
  'D+N': { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true },
  /** SEND_NOTIFICATION を持つ DEPUTY_ADMIN（旧 BE。代用の式で true） */
  'D+N-old': { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'] },
  /** permissions に SEND_NOTIFICATION があるが BE の判定値が false の DEPUTY_ADMIN（新 BE の明示 false。代用の式で上書きしない） */
  'D+N-false': { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: false },
  /** TEAM_LOYALTY_OPERATE だけを委任された DEPUTY_ADMIN */
  'D+L': { roleName: 'DEPUTY_ADMIN', permissions: ['TEAM_LOYALTY_OPERATE'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true },
  /** 委任なしで、時給の閲覧切替が ON の DEPUTY_ADMIN */
  'D+HR': { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, deputyHourlyRateViewEnabled: true, canManageConfirmable: true },
  /** MEMBER */
  'M': { roleName: 'MEMBER', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false },
  /** MANAGE_CONTENT 付きの MEMBER */
  'M+C': { roleName: 'MEMBER', permissions: ['MANAGE_CONTENT'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false },
  /** SEND_NOTIFICATION 付きの MEMBER */
  'M+N': { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false },
  /** SEND_NOTIFICATION 付きの MEMBER（旧 BE。代用の式は MEMBER を通さない） */
  'M+N-old': { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'] },
  /** BUDGET_VIEW 付きの MEMBER（組織のシフト予算） */
  'M+B': { roleName: 'MEMBER', permissions: ['BUDGET_VIEW'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false },
  /** SUPPORTER */
  'S': { roleName: 'SUPPORTER', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false },
  /** GUEST */
  'G': { roleName: 'GUEST', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false },
  /** 非所属（roleName=null） */
  'X': { roleName: null, permissions: [] },
  /** スコープ外の SYSTEM_ADMIN（単独） */
  'SA': { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false },
  /** roleName=SYSTEM_ADMIN で scopeAdmin=true（兼任は発生しない前提。許可リストで 0 件。03 §3.6） */
  'SA+': { roleName: 'SYSTEM_ADMIN', permissions: ['MANAGE_CONTENT', 'MANAGE_SHIFTS', 'RECEIPT_MANAGE', 'SEND_NOTIFICATION', 'TEAM_LOYALTY_OPERATE', 'BUDGET_VIEW'], scopeAdmin: true, scopeAdminOrDeputy: true, deputyHourlyRateViewEnabled: true, canManageConfirmable: true },
  /** 未知のロール。判定材料がすべて真でも出さない */
  'UNKNOWN': { roleName: 'OWNER', permissions: ['MANAGE_CONTENT', 'MANAGE_SHIFTS', 'RECEIPT_MANAGE', 'SEND_NOTIFICATION', 'TEAM_LOYALTY_OPERATE', 'BUDGET_VIEW'], scopeAdmin: true, scopeAdminOrDeputy: true, deputyHourlyRateViewEnabled: true, canManageConfirmable: true },
} as const satisfies Record<string, PersonaPermission>

export type PersonaKey = keyof typeof PERSONAS

export const ALL_PERSONAS = Object.keys(PERSONAS) as PersonaKey[]

const DEPUTIES: PersonaKey[] = ['D-', 'D-old', 'D0', 'D+C', 'D+S', 'D+R', 'D+N', 'D+N-old', 'D+N-false', 'D+L', 'D+HR']
const MEMBERS: PersonaKey[] = ['M', 'M+C', 'M+N', 'M+N-old', 'M+B']

/**
 * クイック確認の資格がある類型（AC-1531-05）。新 BE は canManageConfirmable=true の ADMIN・全 DEPUTY_ADMIN（V216 の既定付与）、
 * 旧 BE は SEND_NOTIFICATION を持つ DEPUTY_ADMIN だけ（委任なしの D-old は既知の制約で false）。明示 false の D+N-false、MEMBER は false。
 */
export const CONFIRMABLE_MANAGERS: readonly PersonaKey[] = ['A', 'D-', 'D0', 'D+C', 'D+S', 'D+R', 'D+N', 'D+N-old', 'D+L', 'D+HR']

/** 可視の範囲。'MEMBER_UP' はメンバーレンズ中も出る一般項目（レンズは MEMBER_UP の項目だけを残す）。 */
export type VisibleTo = 'MEMBER_UP' | 'DEPUTY_UP' | 'ADMIN' | readonly PersonaKey[]

export function personasOf(visibleTo: VisibleTo): ReadonlySet<PersonaKey> {
  if (visibleTo === 'MEMBER_UP') return new Set<PersonaKey>(['A', ...DEPUTIES, ...MEMBERS])
  if (visibleTo === 'DEPUTY_UP') return new Set<PersonaKey>(['A', ...DEPUTIES])
  if (visibleTo === 'ADMIN') return new Set<PersonaKey>(['A'])
  return new Set(visibleTo)
}

export interface SidebarExpectation {
  labelKey: string
  moduleSlug: string | null
  visibleTo: VisibleTo
  /** 全体閉鎖（closureState='closed'）で全類型に出さない、先行リリースの範囲外の画面への項目。無印は範囲内（開のときと同じ） */
  closedByScope?: true
  /** 数値スコープ ID で動く /admin/* 項目（数値 ID の解決前・失敗時は定義に現れない） */
  numeric?: true
  /** サポーターにも出す項目（CMP-261226-0029。安否確認だけの例外）。メンバーレンズ・閉鎖・モジュール・表示設定の判定は他の類型と同じ */
  supporter?: true
}

/** 項目を出してよい類型。visibleTo に、サポーターにも出す項目（supporter）だけ SUPPORTER を加える。 */
export function allowedPersonasOf(expectation: SidebarExpectation): ReadonlySet<PersonaKey> {
  const allowed = new Set(personasOf(expectation.visibleTo))
  if (expectation.supporter === true) allowed.add('S')
  return allowed
}

/** チーム（学校テンプレートで最大 60 項目） */
export const TEAM_EXPECTATIONS: readonly SidebarExpectation[] = [
  // 学校（資格がある場合だけ現れる）
  { labelKey: 'school.attendance.dailyRollCall.title', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'school.attendance.period.title', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'school.transitionAlert.title', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'school.statistics.title', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'school.familyNotice.title', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  // ホーム
  { labelKey: 'teamSidebar.item.dashboard', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  { labelKey: 'teamSidebar.item.announcements', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  { labelKey: 'teamSidebar.item.chat', moduleSlug: 'chat', visibleTo: 'MEMBER_UP' },
  { labelKey: 'teamSidebar.item.bulletin', moduleSlug: 'bulletin', visibleTo: 'MEMBER_UP' },
  // スケジュール
  { labelKey: 'teamSidebar.item.schedule', moduleSlug: 'schedule', visibleTo: 'MEMBER_UP' },
  { labelKey: 'teamSidebar.item.shifts', moduleSlug: 'shift', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.timetable', moduleSlug: 'timetable', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.duties', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.annual_plan', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  // 試合
  { labelKey: 'teamSidebar.item.matches', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.matchAnalytics', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  // マーケット
  { labelKey: 'teamSidebar.item.market', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  // メンバー
  { labelKey: 'teamSidebar.item.member_profiles', moduleSlug: 'member_intro', visibleTo: 'MEMBER_UP' },
  { labelKey: 'teamSidebar.item.skills', moduleSlug: 'member_intro', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.serviceRecords', moduleSlug: 'service_record', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.circulation', moduleSlug: 'circular', visibleTo: 'MEMBER_UP' },
  // クイック確認（AC-1531-05）: BE の判定値 canManageConfirmable（旧 BE は代用の式）
  { labelKey: 'teamSidebar.item.confirmableNotifications', moduleSlug: null, visibleTo: CONFIRMABLE_MANAGERS },
  { labelKey: 'teamSidebar.item.safety_check', moduleSlug: 'safety_check', visibleTo: 'MEMBER_UP', supporter: true },
  { labelKey: 'teamSidebar.item.onboarding', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  // タスク・進行
  { labelKey: 'teamSidebar.item.todos', moduleSlug: 'todo', visibleTo: 'MEMBER_UP' },
  { labelKey: 'teamSidebar.item.workflows', moduleSlug: 'workflow', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.forms', moduleSlug: 'form', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'corkboard.listTitle', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.voting', moduleSlug: 'voting', visibleTo: 'MEMBER_UP' },
  { labelKey: 'teamSidebar.item.projects', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  // 運営・予算
  { labelKey: 'jobmatching.list.teamTitle', moduleSlug: null, visibleTo: ['A'], closedByScope: true },
  { labelKey: 'loyalty.scan.title', moduleSlug: null, visibleTo: ['A', 'D+L'], closedByScope: true },
  { labelKey: 'teamSidebar.item.budget', moduleSlug: 'budget', visibleTo: 'DEPUTY_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.receipts', moduleSlug: 'payment', visibleTo: ['A', 'D+R'], numeric: true, closedByScope: true },
  { labelKey: 'teamSidebar.item.receiptSettings', moduleSlug: 'payment', visibleTo: 'DEPUTY_UP', numeric: true, closedByScope: true },
  { labelKey: 'teamSidebar.item.advertiser', moduleSlug: 'ad_display', visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'teamSidebar.item.webhooks', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  // 施設
  { labelKey: 'teamSidebar.item.repair_plan', moduleSlug: 'repair_longterm_plan', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.incidents', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.equipment', moduleSlug: 'equipment', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.parking', moduleSlug: 'parking', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.signage', moduleSlug: 'digital_signage', visibleTo: 'DEPUTY_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.vendors', moduleSlug: 'repair_longterm_plan', visibleTo: 'DEPUTY_UP', numeric: true, closedByScope: true },
  // データ
  { labelKey: 'teamSidebar.item.files', moduleSlug: 'file_sharing', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.kb', moduleSlug: 'knowledge_base', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.analytics', moduleSlug: 'analytics', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.audit_logs', moduleSlug: 'audit_log', visibleTo: 'ADMIN' },
  { labelKey: 'teamSidebar.item.leagueTransfers', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  // 設定
  { labelKey: 'loyalty.settings.title', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'teamSidebar.item.guide', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  { labelKey: 'teamSidebar.item.adminConsole', moduleSlug: null, visibleTo: 'DEPUTY_UP' },
  { labelKey: 'teamSidebar.item.memberPermissions', moduleSlug: null, visibleTo: 'ADMIN', numeric: true },
  { labelKey: 'teamSidebar.item.shiftSettings', moduleSlug: null, visibleTo: ['A', 'D+S'], closedByScope: true },
  { labelKey: 'teamSidebar.item.hourlyRate', moduleSlug: null, visibleTo: ['A', 'D+S', 'D+HR'], closedByScope: true },
  { labelKey: 'teamSidebar.item.faqSettings', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'teamSidebar.item.blogSettings', moduleSlug: null, visibleTo: ['A', 'D+C'] },
  { labelKey: 'teamSidebar.item.billing', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'teamSidebar.item.lineSettings', moduleSlug: null, visibleTo: 'DEPUTY_UP', numeric: true, closedByScope: true },
  { labelKey: 'teamSidebar.item.snsSettings', moduleSlug: null, visibleTo: 'DEPUTY_UP', numeric: true, closedByScope: true },
  { labelKey: 'teamSidebar.item.scheduleSettings', moduleSlug: null, visibleTo: 'DEPUTY_UP', numeric: true },
  // 掲示板カテゴリ（AC-1531-04）: ADMIN と MANAGE_CONTENT を委任された DEPUTY_ADMIN だけ
  { labelKey: 'teamSidebar.item.bulletinCategories', moduleSlug: 'bulletin', visibleTo: ['A', 'D+C'], numeric: true },
]

/** 組織（61 項目） */
export const ORGANIZATION_EXPECTATIONS: readonly SidebarExpectation[] = [
  // ホーム
  { labelKey: 'orgSidebar.timeline', moduleSlug: 'timeline', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.chat', moduleSlug: 'chat', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.bulletin', moduleSlug: 'bulletin', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.blog', moduleSlug: 'blog_cms', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.circulation', moduleSlug: 'circular', visibleTo: 'MEMBER_UP' },
  // クイック確認（AC-1531-05）: BE の判定値 canManageConfirmable（旧 BE は代用の式）
  { labelKey: 'orgSidebar.confirmableNotifications', moduleSlug: null, visibleTo: CONFIRMABLE_MANAGERS },
  // スケジュール
  { labelKey: 'orgSidebar.schedule', moduleSlug: 'schedule', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.events', moduleSlug: 'schedule', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.timetable', moduleSlug: 'timetable', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.annualPlan', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  // メンバー
  { labelKey: 'orgSidebar.memberList', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.memberProfiles', moduleSlug: 'member_intro', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.invite', moduleSlug: null, visibleTo: 'DEPUTY_UP' },
  { labelKey: 'orgSidebar.permissionGroups', moduleSlug: null, visibleTo: 'DEPUTY_UP' },
  { labelKey: 'orgSidebar.onboarding', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  // 運営
  { labelKey: 'orgSidebar.todos', moduleSlug: 'todo', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.workflows', moduleSlug: 'workflow', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.forms', moduleSlug: 'form', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'corkboard.listTitle', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.surveys', moduleSlug: 'survey', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.voting', moduleSlug: 'voting', visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.safety', moduleSlug: 'safety_check', visibleTo: 'MEMBER_UP', supporter: true },
  { labelKey: 'orgSidebar.incidents', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.committees', moduleSlug: 'committee', visibleTo: 'MEMBER_UP', closedByScope: true },
  // マーケット
  { labelKey: 'orgSidebar.market', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  // 施設
  { labelKey: 'orgSidebar.facilities', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.equipment', moduleSlug: 'equipment', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.parking', moduleSlug: 'parking', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.signage', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'orgSidebar.vendors', moduleSlug: 'repair_longterm_plan', visibleTo: 'DEPUTY_UP', numeric: true, closedByScope: true },
  // 住民
  // 居室の一覧は管理者・副管理者だけ（CMP-261226-0545。access 'scope-admin-or-deputy'）
  { labelKey: 'orgSidebar.residents', moduleSlug: 'resident_register', visibleTo: 'DEPUTY_UP', closedByScope: true },
  // データ
  { labelKey: 'orgSidebar.files', moduleSlug: 'file_sharing', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.kb', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.analytics', moduleSlug: 'analytics', visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'orgSidebar.budget', moduleSlug: 'budget', visibleTo: 'ADMIN', closedByScope: true },
  // シフト予算: 組織で BUDGET_VIEW を付与された MEMBER（数値 ID は不要）
  { labelKey: 'admin.quickLinks.shiftBudget', moduleSlug: null, visibleTo: ['M+B'], closedByScope: true },
  { labelKey: 'orgSidebar.auditLogs', moduleSlug: 'audit_log', visibleTo: 'ADMIN' },
  // その他
  { labelKey: 'orgSidebar.tournaments', moduleSlug: 'tournament', visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.leagueTransfers', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'orgSidebar.queue', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.timelineDigest', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.translations', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  // 収益
  // 支払い管理（AC-1531-06）: 画面は ADMIN 限定（payments.vue）。payment が無効なら出さない。
  { labelKey: 'orgSidebar.payments', moduleSlug: 'payment', visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'orgSidebar.receipts', moduleSlug: 'payment', visibleTo: ['A', 'D+R'], numeric: true, closedByScope: true },
  { labelKey: 'orgSidebar.receiptSettings', moduleSlug: 'payment', visibleTo: 'DEPUTY_UP', numeric: true, closedByScope: true },
  { labelKey: 'orgSidebar.directMail', moduleSlug: 'direct_mail', visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'orgSidebar.advertiser', moduleSlug: 'ad_display', visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'orgSidebar.webhooks', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  // 設定
  { labelKey: 'orgSidebar.guide', moduleSlug: null, visibleTo: 'MEMBER_UP' },
  { labelKey: 'orgSidebar.adminConsole', moduleSlug: null, visibleTo: 'DEPUTY_UP' },
  { labelKey: 'orgSidebar.memberPermissions', moduleSlug: null, visibleTo: 'ADMIN', numeric: true },
  { labelKey: 'orgSidebar.settingsModules', moduleSlug: null, visibleTo: 'ADMIN' },
  { labelKey: 'orgSidebar.notificationCredits', moduleSlug: null, visibleTo: 'ADMIN' },
  { labelKey: 'orgSidebar.todoStatusLabels', moduleSlug: null, visibleTo: 'ADMIN' },
  { labelKey: 'orgSidebar.faqSettings', moduleSlug: null, visibleTo: 'ADMIN', closedByScope: true },
  { labelKey: 'orgSidebar.blogSettings', moduleSlug: null, visibleTo: ['A', 'D+C'] },
  { labelKey: 'orgSidebar.billing', moduleSlug: null, visibleTo: 'MEMBER_UP', closedByScope: true },
  { labelKey: 'orgSidebar.lineSettings', moduleSlug: null, visibleTo: 'DEPUTY_UP', numeric: true, closedByScope: true },
  { labelKey: 'orgSidebar.snsSettings', moduleSlug: null, visibleTo: 'DEPUTY_UP', numeric: true, closedByScope: true },
  { labelKey: 'orgSidebar.scheduleSettings', moduleSlug: null, visibleTo: 'DEPUTY_UP', numeric: true },
  // 掲示板カテゴリ（AC-1531-04）: ADMIN と MANAGE_CONTENT を委任された DEPUTY_ADMIN だけ
  { labelKey: 'orgSidebar.bulletinCategories', moduleSlug: 'bulletin', visibleTo: ['A', 'D+C'], numeric: true },
]
