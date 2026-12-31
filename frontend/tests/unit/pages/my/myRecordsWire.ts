import type { components } from '~/types/generated'

/**
 * マイサービス履歴・マイパフォーマンスのテストで使う BE の応答。OpenAPI から生成した型に結び付け、項目の過不足を型検査で落とす。
 * 生成型は null を表さないので、Java 側で null になり得る値のために null だけを足す。
 */
type Schemas = components['schemas']
type Wire<T> = { [K in keyof T]-?: T[K] | null }

export const customFieldWire = {
  fieldId: 1,
  fieldName: '施術内容',
  fieldType: 'SELECT',
  value: 'カラー',
} satisfies Wire<Schemas['CustomFieldValueResponse']>

export const attachmentWire = {
  id: 1,
  fileName: 'before.jpg',
  contentType: 'image/jpeg',
  fileSize: 1024,
  sortOrder: 0,
  downloadUrl: 'https://files.example.test/before.jpg',
  createdAt: '2026-04-10T10:00:00',
} satisfies Wire<Schemas['AttachmentResponse']>

export const latestRecordWire = {
  recordedDate: '2026-04-01',
  value: 9.25,
  note: '向かい風',
} satisfies Wire<Schemas['LatestRecord']>

/** 目標のある指標。合計と集計済みの値は、集計方法が平均なので異なる。 */
export const myMetricWire = {
  metricId: 1,
  name: '走行距離',
  unit: 'km',
  aggregationType: 'AVG',
  total: 26.1,
  aggregatedValue: 8.7,
  recordCount: 3,
  targetValue: 10,
  achievementRate: 0.87,
  previousValue: 8,
  latestValue: 9.25,
  changeRate: 0.1563,
  latestRecord: latestRecordWire,
} satisfies Wire<Schemas['MetricSummary']>

export const myPerformanceWire = {
  teamId: 42,
  teamName: 'テストチーム',
  metrics: [myMetricWire],
} satisfies Omit<Wire<Schemas['MyPerformanceResponse']>, 'metrics'> & { metrics: Wire<Schemas['MetricSummary']>[] }
