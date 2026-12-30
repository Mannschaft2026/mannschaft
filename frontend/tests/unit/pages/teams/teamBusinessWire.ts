import type { components, paths } from '~/types/generated'

/**
 * チーム業務画面（サービス履歴・パフォーマンス・ポイント・備品ランキング）のテストで使う BE の応答。
 * 画面側の型ではなく OpenAPI から生成した型に結び付ける。項目の過不足（BE に無い項目・書き漏らし）は型検査で落ちる。
 * 生成型は null を表さないので、Java 側で null になり得る値のために null だけを足す。
 */
type Schemas = components['schemas']
type Wire<T> = { [K in keyof T]-?: T[K] | null }
type MyBadgesBody = paths['/api/v1/teams/{teamId}/gamification/badges/me']['get']['responses'][200]['content']['*/*']
type EarnedBadge = NonNullable<MyBadgesBody['data']>[number]

export const serviceRecordWire = {
  id: 1,
  teamId: 42,
  teamName: 'テストチーム',
  memberUserId: 10,
  memberName: '田中太郎',
  staffUserId: null,
  serviceDate: '2026-04-10',
  title: 'カット・カラー',
  note: '初回来店',
  durationMinutes: null,
  status: 'CONFIRMED',
  customFields: [],
  attachments: [],
  duplicatedFrom: null,
  myReaction: null,
  reactionSummary: {},
  isReactionEnabled: false,
  createdAt: '2026-04-10T10:00:00',
} satisfies Wire<Schemas['ServiceRecordResponse']>

/** サービス履歴の機能設定。BE の初期値（本人への共有は無効）。 */
export const serviceRecordSettingsWire = {
  teamId: 42,
  isDashboardEnabled: false,
  isReactionEnabled: false,
} satisfies Wire<Schemas['SettingsResponse']>

export const metricWire = {
  metricId: 1,
  name: '走行距離',
  unit: 'km',
  aggregationType: 'SUM',
  teamTotal: 34,
  teamAvg: 8.5,
  teamBest: 12.3,
  recordCount: 4,
  targetValue: null,
  achievementRate: null,
  ranking: [{ rank: 1, userId: 10, displayName: '田中太郎', value: 12.3 }],
} satisfies Wire<Schemas['MetricStats']>

export const teamStatsWire = {
  metrics: [metricWire],
  period: { from: '2026-04-01', to: '2026-04-30' },
} satisfies Omit<Wire<Schemas['TeamStatsResponse']>, 'metrics'> & { metrics: Wire<Schemas['MetricStats']>[] }

export const pointSummaryWire = {
  totalPoints: 1250,
  weeklyPoints: 45,
  monthlyPoints: 180,
  yearlyPoints: 900,
  badgeCount: 3,
} satisfies Wire<Schemas['PointSummaryResponse']>

export const earnedBadgeWire = {
  id: 5,
  name: '皆勤賞',
  badgeType: 'STANDARD',
  conditionType: 'ATTENDANCE_RATE',
  conditionValue: 100,
  conditionPeriod: 'MONTHLY',
  iconEmoji: '🏅',
  iconKey: null,
  isSystem: true,
  isRepeatable: true,
  isActive: true,
  version: 0,
  earnedOn: '2026-03-01',
} satisfies Wire<EarnedBadge>

export const rankingWire = {
  userId: 15,
  displayName: '佐藤花子',
  totalPoints: 1320,
  rankPosition: 1,
} satisfies Wire<Schemas['RankingResponse']>

export const trendingItemWire = {
  rank: 1,
  itemName: 'サッカーボール',
  category: 'ボール',
  teamCount: 15,
  consumeEventCount: 30,
  amazonAsin: null,
  replenishUrl: null,
} satisfies Wire<Schemas['EquipmentTrendingItemResponse']>

/** 集計済みで、データ提供中のチーム。 */
export const trendingWire = {
  teamTemplate: 'soccer_youth',
  category: null,
  optOut: false,
  ranking: [trendingItemWire],
  totalTemplatesTeams: 50,
  calculatedAt: '2026-04-14T03:00:00',
} satisfies Omit<Wire<Schemas['EquipmentTrendingResponse']>, 'ranking'> & { ranking: Wire<Schemas['EquipmentTrendingItemResponse']>[] }
