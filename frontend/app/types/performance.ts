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

/** チーム統計の指標 1 件（BE の TeamStatsResponse.MetricStats）。 */
export interface TeamMetricStats {
  metricId: number
  name: string
  unit: string | null
  aggregationType: string
  teamTotal: number
  /** 記録が無いとき 0 */
  teamAvg: number
  targetValue: number | null
  achievementRate: number | null
  /** 期間内の最高記録（MIN の指標は最小値）。LATEST の指標と記録が無いときは null */
  teamBest: number | null
  recordCount: number
  ranking: Array<{ rank: number; userId: number; displayName: string; value: number }>
}

/** チーム統計（BE の TeamStatsResponse）。 */
export interface TeamPerformanceStats {
  metrics: TeamMetricStats[]
  period: { from: string; to: string }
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
