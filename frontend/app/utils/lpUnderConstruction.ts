/**
 * LP（公開の紹介面: `/`・`/product`・`/use-cases/*`）で、先行リリースの閉鎖中に「工事中」の札を付ける項目の棚卸し表
 * （先行リリース A4-5 T10。CMP-261201-2347。マスター判断 2026-12-17）。
 *
 * LP では範囲外の機能を隠さず、札を付けて押せなくする（アプリ画面は従来どおり隠す）。札を付けるかどうかは
 * `/features/{slug}` の閉鎖ではなく、**その機能の BE パッケージが範囲内か**（`docs/features/early_release/scope-in.txt`）で決める。
 * - 札あり: シフト・会費/決済・マッチング・ウォレット・カルテ・ビレッジ・予約・ファイル共有（と、それらに触れる文）
 * - 札なし: アンケート・投票（survey）・回覧板・電子印鑑（閉鎖中も使える）
 *
 * 札を出すかどうかの状態判定は `useExtendedScopeOpen()`（`open` 以外＝閉鎖中・未取得・取得失敗で札を出す。fail-closed）。
 * 配列ロケールの項目は「パス＋index」で指す。ロケールの並びがずれると札の位置もずれるので、
 * `tests/unit/utils/lpUnderConstruction.spec.ts` が 6 言語の配列長と ja のキーワードで固める。
 */

/** v2 の機能チップ（`landing.v2.features.items.{key}`）のうち範囲外の 8 件。閉鎖中は札付きで押せない。 */
export const LP_UNDER_CONSTRUCTION_CHIP_KEYS: readonly string[] = [
  'reservation',
  'shift',
  'files',
  'billing',
  'matching',
  'wallet',
  'karte',
  'village',
]

/** 配列ロケールの 1 項目。`jaKeyword` は ja の該当文に含まれる語（並びのずれを単体テストで検出するため）。 */
export interface LpUnderConstructionItem {
  path: string
  index: number
  jaKeyword: string
}

export const LP_UNDER_CONSTRUCTION_ITEMS: readonly LpUnderConstructionItem[] = [
  // 範囲内チップのダイアログの「できること」
  { path: 'landing.v2.features.items.schedule.points', index: 2, jaKeyword: 'Googleカレンダー' },
  // v2 の範囲内の用途 5 件（LP 内のモーダルと /use-cases/{slug} で共用）
  { path: 'landing.v2.usecase_pages.sports_team.story', index: 1, jaKeyword: '会費' },
  { path: 'landing.v2.usecase_pages.sports_team.story', index: 2, jaKeyword: 'マッチング' },
  { path: 'landing.v2.usecase_pages.sports_team.story', index: 4, jaKeyword: '立替精算' },
  { path: 'landing.v2.usecase_pages.sports_team.chips', index: 1, jaKeyword: '会費' },
  { path: 'landing.v2.usecase_pages.sports_team.chips', index: 2, jaKeyword: 'マッチング' },
  { path: 'landing.v2.usecase_pages.school.story', index: 2, jaKeyword: 'PTA会費' },
  { path: 'landing.v2.usecase_pages.school.story', index: 3, jaKeyword: 'フォーム' },
  { path: 'landing.v2.usecase_pages.school.story', index: 4, jaKeyword: '時間割' },
  { path: 'landing.v2.usecase_pages.school.chips', index: 2, jaKeyword: '会費' },
  { path: 'landing.v2.usecase_pages.school.chips', index: 4, jaKeyword: '時間割' },
  { path: 'landing.v2.usecase_pages.alumni.story', index: 2, jaKeyword: '会費' },
  { path: 'landing.v2.usecase_pages.alumni.chips', index: 2, jaKeyword: '会費' },
  { path: 'landing.v2.usecase_pages.neighborhood.story', index: 2, jaKeyword: '町内会費' },
  { path: 'landing.v2.usecase_pages.neighborhood.chips', index: 3, jaKeyword: '会費' },
  { path: 'landing.v2.usecase_pages.circle.story', index: 1, jaKeyword: '立替精算' },
  { path: 'landing.v2.usecase_pages.circle.story', index: 4, jaKeyword: 'フォーム' },
  { path: 'landing.v2.usecase_pages.circle.chips', index: 1, jaKeyword: '会費' },
  { path: 'landing.v2.usecase_pages.circle.chips', index: 4, jaKeyword: 'フォーム' },
  // 旧 4 用途（/use-cases/{sports,community,business,education}）
  { path: 'landing.useCases.items.0.benefits', index: 2, jaKeyword: '会費' },
  { path: 'landing.useCases.items.0.features_used', index: 2, jaKeyword: '会費管理' },
  { path: 'landing.useCases.items.0.features_used', index: 3, jaKeyword: 'シフト管理' },
  { path: 'landing.useCases.items.1.benefits', index: 2, jaKeyword: '費用精算' },
  { path: 'landing.useCases.items.1.features_used', index: 2, jaKeyword: '会費管理' },
  { path: 'landing.useCases.items.2.benefits', index: 1, jaKeyword: 'シフト' },
  { path: 'landing.useCases.items.2.benefits', index: 2, jaKeyword: '申請フォーム' },
  { path: 'landing.useCases.items.2.features_used', index: 2, jaKeyword: 'シフト管理' },
  { path: 'landing.useCases.items.2.features_used', index: 3, jaKeyword: 'フォーム' },
  { path: 'landing.useCases.items.3.benefits', index: 2, jaKeyword: 'PTA会費' },
  { path: 'landing.useCases.items.3.features_used', index: 2, jaKeyword: '会費管理' },
]

/** 範囲別タブ（`landing.v2.scope.{scope}.f{index}`）のうち範囲外の 4 項目。 */
export interface LpUnderConstructionScopeItem {
  scope: 'personal' | 'team' | 'org'
  index: number
  jaKeyword: string
}

export const LP_UNDER_CONSTRUCTION_SCOPE_ITEMS: readonly LpUnderConstructionScopeItem[] = [
  { scope: 'personal', index: 0, jaKeyword: 'ポイントカード' },
  { scope: 'team', index: 0, jaKeyword: 'シフト' },
  { scope: 'team', index: 2, jaKeyword: '会費' },
  { scope: 'org', index: 2, jaKeyword: '住民台帳' },
]

/** v2 の FAQ（`landing.v2.cta.faq.{id}`）のうち、閉鎖中は `a_closed`（工事中の文言）を使うもの。 */
export const LP_CLOSED_VARIANT_FAQ_IDS: readonly number[] = [0, 8, 9]

/** 旧 4 用途の散文のうち、閉鎖中は `{field}_closed`（工事中の文言）を使うもの（`landing.useCases.items.{index}`）。 */
export const LP_LEGACY_USE_CASE_CLOSED_PROSE: Readonly<Record<number, readonly ('desc' | 'detail')[]>> = {
  0: ['desc', 'detail'],
  1: ['desc'],
  2: ['desc', 'detail'],
}

/** 機能チップに札を付けるか（範囲外か）。状態判定は呼び出し側で `useExtendedScopeOpen()` と組み合わせる。 */
export function isLpUnderConstructionChip(key: string): boolean {
  return LP_UNDER_CONSTRUCTION_CHIP_KEYS.includes(key)
}

/** 配列ロケール `path` の `index` 番目に札を付けるか（範囲外に触れる項目か）。 */
export function isLpUnderConstructionItem(path: string, index: number): boolean {
  return LP_UNDER_CONSTRUCTION_ITEMS.some((i) => i.path === path && i.index === index)
}

/** 範囲別タブの項目に札を付けるか。 */
export function isLpUnderConstructionScopeItem(scope: string, index: number): boolean {
  return LP_UNDER_CONSTRUCTION_SCOPE_ITEMS.some((s) => s.scope === scope && s.index === index)
}

/** 旧 4 用途の散文に閉鎖中の文言があるか。 */
export function hasLpLegacyUseCaseClosedProse(index: number, field: 'desc' | 'detail'): boolean {
  return LP_LEGACY_USE_CASE_CLOSED_PROSE[index]?.includes(field) ?? false
}
