export type BadgeType = 'STANDARD' | 'MILESTONE' | 'SPECIAL'
export type BadgeConditionType = 'ATTENDANCE_RATE' | 'MONTHLY_RANK' | 'CUMULATIVE_COUNT' | 'CONSECUTIVE_DAYS' | 'MANUAL'

export interface GamificationConfig {
  enabled: boolean
  pointsEnabled: boolean
  badgesEnabled: boolean
  rankingEnabled: boolean
}

export interface PointRule {
  id: number
  actionType: string
  points: number
  description: string
  isActive: boolean
}

/** BE の BadgeResponse と同じ項目。自分の獲得バッジ（badges/me）もこの形で返る（獲得日・説明は無い）。 */
export interface Badge {
  id: number
  name: string
  badgeType: BadgeType
  conditionType: BadgeConditionType | null
  conditionValue: number | null
  conditionPeriod: string | null
  iconEmoji: string | null
  iconKey: string | null
  isSystem: boolean
  isRepeatable: boolean
  isActive: boolean
  version: number
}

export interface PointSummary {
  totalPoints: number
  weeklyPoints: number
  monthlyPoints: number
  yearlyPoints: number
  /** 獲得バッジの種類数（badges/me の件数と同じ） */
  badgeCount: number
}

export interface PointHistory {
  id: number
  actionType: string
  points: number
  description: string
  createdAt: string
}

/** BE の RankingResponse と同じ項目。 */
export interface RankingEntry {
  userId: number
  /** 利用者が見つからないときは null */
  displayName: string | null
  totalPoints: number
  rankPosition: number
}

export interface GamificationPrivacy {
  showInRanking: boolean
  showBadges: boolean
}
