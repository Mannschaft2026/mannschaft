import type { components } from '~/types/generated'

export type ReportStatus = 'PENDING' | 'REVIEWING' | 'RESOLVED' | 'DISMISSED'
export type ViolationSeverity = 'WARNING' | 'MUTE' | 'SUSPENSION' | 'BAN'

export interface ContentReportResponse {
  id: number
  reporterUserId: number
  reporterName: string
  targetType: 'TIMELINE_POST' | 'CHAT_MESSAGE' | 'BLOG_POST' | 'BULLETIN_THREAD' | 'SOCIAL_PROFILE'
  targetId: number
  targetPreview: string | null
  reason: string
  category: string
  status: ReportStatus
  reviewedBy: { id: number; displayName: string } | null
  reviewNote: string | null
  actionTaken: string | null
  createdAt: string
  updatedAt: string
}

export interface UserViolation {
  id: number
  userId: number
  displayName: string
  severity: ViolationSeverity
  reason: string
  reportId: number | null
  expiresAt: string | null
  isActive: boolean
  createdBy: { id: number; displayName: string }
  createdAt: string
}

/**
 * 異議申立て（システム管理の一覧の各行）。生成型が正本。
 * displayName は退会者で null、appealReason は INVITED（申立て待ち）で null。
 */
export type ModerationAppeal = components['schemas']['AdminAppealResponse']
export type AppealStatus = ModerationAppeal['status']

export interface AuditLogResponse {
  id: number
  actorId: number
  actorName: string
  action: string
  targetType: string
  targetId: number | null
  details: Record<string, unknown> | null
  ipAddress: string | null
  createdAt: string
}
