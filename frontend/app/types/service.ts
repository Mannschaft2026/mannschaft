import type { components } from '~/types/generated'

export type ServiceRecordStatus = 'DRAFT' | 'CONFIRMED'

type ServiceRecordWire = components['schemas']['ServiceRecordResponse']

/** 記録の応答（生成型から導く）。BE は氏名などを引けないとき null を返すので、その項目だけ null を許す。 */
export interface ServiceRecordResponse {
  id: NonNullable<ServiceRecordWire['id']>
  teamId: NonNullable<ServiceRecordWire['teamId']>
  teamName: ServiceRecordWire['teamName'] | null
  memberUserId: NonNullable<ServiceRecordWire['memberUserId']>
  /** 対象者の表示名。引けないときは null */
  memberName: ServiceRecordWire['memberName'] | null
  staffUserId: ServiceRecordWire['staffUserId'] | null
  serviceDate: NonNullable<ServiceRecordWire['serviceDate']>
  title: NonNullable<ServiceRecordWire['title']>
  note: ServiceRecordWire['note'] | null
  durationMinutes: ServiceRecordWire['durationMinutes'] | null
  status: ServiceRecordStatus
  customFields: ServiceRecordWire['customFields'] | null
  attachments: ServiceRecordWire['attachments'] | null
  duplicatedFrom: ServiceRecordWire['duplicatedFrom'] | null
  myReaction: ServiceRecordWire['myReaction'] | null
  reactionSummary: ServiceRecordWire['reactionSummary'] | null
  isReactionEnabled: ServiceRecordWire['isReactionEnabled'] | null
  createdAt: NonNullable<ServiceRecordWire['createdAt']>
}

/** 記録の一覧の 1 ページ分。 */
export interface ServiceRecordPage {
  data: ServiceRecordResponse[]
  meta: Required<components['schemas']['PageMeta']>
}

export type CreateServiceRecordRequest = components['schemas']['CreateServiceRecordRequest'] & {
  title: string
  status: ServiceRecordStatus
}

type ServiceRecordSettingsWire = components['schemas']['SettingsResponse']

/** チームの機能設定の応答（生成型から導く）。BE は設定行が無くても全項目を返す。 */
export type ServiceRecordSettings = { [K in keyof ServiceRecordSettingsWire]-?: NonNullable<ServiceRecordSettingsWire[K]> }

/** 機能設定の更新。送った項目だけが変わる。 */
export type UpdateServiceRecordSettingsRequest = components['schemas']['UpdateSettingsRequest']

export interface ServiceRecordTemplate {
  id: number
  scopeType: 'TEAM' | 'ORGANIZATION'
  scopeId: string
  name: string
  description: string | null
  fields: Array<{ id: number; fieldName: string; fieldType: string; isRequired: boolean; sortOrder: number }>
  createdAt: string
}

export interface ServiceHistorySummary {
  totalRecords: number
  dateRange: { from: string; to: string }
  recordsByMonth: Array<{ month: string; count: number }>
}
