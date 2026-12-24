import type { components, paths } from '~/types/generated'

export type BadgeConditionType = 'PERFECT_ATTENDANCE' | 'MVP' | 'POST_MASTER' | 'STREAK' | 'CUSTOM'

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

export interface Badge {
  id: number
  name: string
  description: string
  iconUrl: string | null
  conditionType: BadgeConditionType
  conditionValue: number | null
  isSystemBadge: boolean
  createdAt: string
}

type MyBadgesBody = paths['/api/v1/teams/{teamId}/gamification/badges/me']['get']['responses'][200]['content']['*/*']
type EarnedBadgeWire = NonNullable<MyBadgesBody['data']>[number]

/** 自分が獲得したバッジ（badges/me の 1 件）。繰り返し獲得したバッジも 1 件で、earnedOn は最新の日。 */
export type EarnedBadge = Omit<EarnedBadgeWire, 'id' | 'name' | 'iconEmoji' | 'earnedOn'> & {
  id: NonNullable<EarnedBadgeWire['id']>
  name: NonNullable<EarnedBadgeWire['name']>
  iconEmoji: EarnedBadgeWire['iconEmoji'] | null
  /** 獲得日（YYYY-MM-DD） */
  earnedOn: NonNullable<EarnedBadgeWire['earnedOn']>
}

type PointSummaryWire = components['schemas']['PointSummaryResponse']
export type PointSummary = Required<PointSummaryWire> & {
  /** 獲得バッジの数 */
  badgeCount: NonNullable<PointSummaryWire['badgeCount']>
}

export interface PointHistory {
  id: number
  actionType: string
  points: number
  description: string
  createdAt: string
}

export type RankingEntry = Required<components['schemas']['RankingResponse']>

type RankingQuery = NonNullable<paths['/api/v1/teams/{teamId}/gamification/rankings']['get']['parameters']['query']>
export type RankingPeriodType = NonNullable<RankingQuery['periodType']>

export interface GamificationPrivacy {
  showInRanking: boolean
  showBadges: boolean
}
