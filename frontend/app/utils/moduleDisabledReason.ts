import type { ModuleCatalogItem } from '~/composables/useAdminDashboardApi'

/**
 * 機能カタログの項目を切り替えられない理由（切り替えられるなら null）。
 * 優先順位: レベル制限 → 有料プラン → 上限到達。
 */
export function moduleDisabledReason(
  item: ModuleCatalogItem,
  scope: { hasPaidPlan: boolean; enabledCount: number; planLimit: number },
): 'level' | 'paid' | 'limit' | null {
  if (item.levelAvailable === false) return 'level'
  if (item.requiresPaidPlan && !scope.hasPaidPlan) return 'paid'
  if (!item.isEnabled && scope.enabledCount >= scope.planLimit) return 'limit'
  return null
}
