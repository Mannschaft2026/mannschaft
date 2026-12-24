export type ServiceRecordStatus = 'DRAFT' | 'CONFIRMED'

/** BE の ServiceRecordResponse と同じ項目（省かれうる項目は null）。 */
export interface ServiceRecordResponse {
  id: number
  teamId: number
  teamName: string | null
  memberUserId: number
  /** 対象者の表示名。退会などで引けないときは null */
  memberDisplayName: string | null
  staffUserId: number | null
  serviceDate: string
  title: string
  note: string | null
  durationMinutes: number | null
  status: ServiceRecordStatus
  customFields: Array<{ fieldId: number; fieldName: string; fieldType: string; value: string | null }>
  attachments: Array<{
    id: number
    fileName: string
    contentType: string
    fileSize: number
    sortOrder: number | null
    downloadUrl: string | null
    createdAt: string
  }>
  duplicatedFrom: number | null
  /** リアクションの項目は自分の履歴（/service-records/me）でだけ値が入る */
  myReaction: string | null
  reactionSummary: Record<string, number> | null
  isReactionEnabled: boolean | null
  createdAt: string
}

/** BE の CreateServiceRecordRequest と同じ項目。 */
export interface CreateServiceRecordRequest {
  memberUserId: number
  staffUserId?: number
  serviceDate: string
  title: string
  note?: string
  durationMinutes?: number
  status?: ServiceRecordStatus
  customFields?: Array<{ fieldId: number; value: string }>
}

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
