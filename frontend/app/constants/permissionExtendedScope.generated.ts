/**
 * 先行リリースの範囲外の機能に属する権限名（閉鎖中は新しく選べない）。
 *
 * 自動生成ファイル。手書き禁止（手で直しても番人 docs/features/early_release/scripts/test_permission_scope.py が赤になる）。
 * 正本は BE の role/PermissionExtendedScope.java の OUT_OF_SCOPE。再生成コマンド（リポジトリルートで）:
 *   python3 docs/features/early_release/scripts/permission_scope.py --write
 */
export const OUT_OF_SCOPE_PERMISSION_NAMES: readonly string[] = [
  'BUDGET_ADMIN',
  'BUDGET_MANAGE',
  'BUDGET_VIEW',
  'MANAGE_ADS',
  'MANAGE_CHARTS',
  'MANAGE_COMMITTEE',
  'MANAGE_FILES',
  'MANAGE_MEMBER',
  'MANAGE_ORGANIZATION_BILLING',
  'MANAGE_PARKING',
  'MANAGE_RECRUITMENTS',
  'MANAGE_RECRUITMENT_PENALTIES',
  'MANAGE_RESERVATIONS',
  'MANAGE_RESIDENCE_STATUS',
  'MANAGE_SHIFTS',
  'MANAGE_SUCCESSION_UNSEAL',
  'MANAGE_TEAM_BILLING',
  'MANAGE_TODO',
  'MANAGE_TOURNAMENT',
  'POINT_CARD_BALANCE_OPERATE',
  'POINT_CARD_BALANCE_REFUND',
  'POINT_CARD_STAMP_ISSUE',
  'PROPERTY_HISTORY_MANAGE',
  'PROPERTY_HISTORY_VIEW',
  'RECEIPT_MANAGE',
  'SEND_PAID_TIMELINE',
  'SERVE_AS_STAFF',
  'TEAM_BUDGET_MANAGE',
  'TEAM_BUDGET_VIEW',
  'TEAM_LOYALTY_OPERATE',
  'VIEW_ATTENDANCE',
  'VIEW_OWN_HOURLY_RATE',
  'VIEW_TIMELINE_COST',
  'jobs.manage',
]
