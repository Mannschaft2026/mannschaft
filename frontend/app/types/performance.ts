import type { components } from '~/types/generated'

export type MetricType = 'NUMBER' | 'TIME' | 'PERCENTAGE' | 'RATING'
export type AggregationType = 'SUM' | 'AVERAGE' | 'MAX' | 'MIN' | 'COUNT'

export interface MetricDefinitionDto {
  name: string
  unit: string | null
  dataType: string
  aggregationType: string
  description: string | null
  groupName: string | null
}
export interface MetricValueRangeDto {
  targetValue: number | null
  minValue: number | null
  maxValue: number | null
}
export interface MetricAccessDto {
  isVisibleToMembers: boolean
  isSelfRecordable: boolean
  linkedActivityFieldId: number | null
  isActive: boolean
}
export interface MetricAuditDto {
  createdAt: string
  updatedAt: string
}

export interface PerformanceMetric {
  id: number
  definition: MetricDefinitionDto
  valueRange: MetricValueRangeDto
  access: MetricAccessDto
  sortOrder: number
  audit: MetricAuditDto
}

export interface RecordMetricDto {
  metricId: number
  metricName: string
}
export interface RecordActorDto {
  userId: number
  scheduleId: number | null
  activityResultId: number | null
}
export interface RecordValueDto {
  recordedDate: string
  value: number
  unit: string | null
  note: string | null
}
export interface RecordSourceDto {
  source: string
  recordedBy: number | null
}
export interface RecordAuditDto {
  createdAt: string
  updatedAt: string
}

export interface PerformanceRecord {
  id: number
  metric: RecordMetricDto
  actor: RecordActorDto
  record: RecordValueDto
  source: RecordSourceDto
  audit: RecordAuditDto
}

type MetricStatsWire = components['schemas']['MetricStats']

/** チーム統計の 1 指標（生成型から導く）。画面が使う値だけ必須にする。 */
export type TeamMetricStats = Omit<MetricStatsWire, 'metricId' | 'name' | 'unit' | 'teamAvg' | 'teamBest' | 'recordCount'> & {
  metricId: NonNullable<MetricStatsWire['metricId']>
  name: NonNullable<MetricStatsWire['name']>
  unit: MetricStatsWire['unit'] | null
  teamAvg: NonNullable<MetricStatsWire['teamAvg']>
  /** 最高記録。記録が 1 件も無いときは null */
  teamBest: MetricStatsWire['teamBest'] | null
  /** 期間内の記録の件数 */
  recordCount: NonNullable<MetricStatsWire['recordCount']>
}

export interface TeamPerformanceStats {
  metrics: TeamMetricStats[]
  period: Required<components['schemas']['Period']>
}

type MyMetricWire = components['schemas']['MetricSummary']
type LatestRecordWire = components['schemas']['LatestRecord']

/** 自分の成績の 1 指標（生成型から導く）。BE は記録のある指標だけを返す。画面が使う値だけ必須にする。 */
export type MyMetricPerformance = Omit<MyMetricWire, 'metricId' | 'name' | 'unit' | 'aggregatedValue' | 'achievementRate' | 'latestRecord'> & {
  metricId: NonNullable<MyMetricWire['metricId']>
  name: NonNullable<MyMetricWire['name']>
  unit: MyMetricWire['unit'] | null
  /** 指標の集計方法に合った自分の値 */
  aggregatedValue: NonNullable<MyMetricWire['aggregatedValue']>
  /** 目標に対する割合（1 で達成）。目標が無いときは null */
  achievementRate: MyMetricWire['achievementRate'] | null
  latestRecord: {
    recordedDate: NonNullable<LatestRecordWire['recordedDate']>
    value: NonNullable<LatestRecordWire['value']>
    note: LatestRecordWire['note'] | null
  } | null
}

/** 自分の成績の 1 チーム分。 */
export interface MyTeamPerformance {
  teamId: number
  teamName: string
  metrics: MyMetricPerformance[]
}

export interface MemberPerformance {
  userId: number
  displayName: string
  metrics: Array<{
    metricId: number
    metricName: string
    value: number
    rank: number
    percentile: number
    trend: 'UP' | 'DOWN' | 'STABLE'
  }>
}
