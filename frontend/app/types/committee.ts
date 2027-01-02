import type { components } from '~/types/generated'

/**
 * 委員会一覧の全項目行（BE CommitteeSummaryResponse。現役委員・組織 ADMIN/DEPUTY_ADMIN 向け）。
 * `viewLevel` は BE が常に `FULL` で返す。縮小表示（{@link CommitteeLimited}）と見分けるための判別子。
 */
export interface CommitteeSummary {
  viewLevel: 'FULL'
  id: number
  organizationId: number
  name: string
  description: string | null
  purposeTag: string | null
  status: 'DRAFT' | 'ACTIVE' | 'CLOSED' | 'ARCHIVED' | 'CANCELLED_DRAFT'
  visibilityToOrg: 'HIDDEN' | 'NAME_ONLY' | 'NAME_AND_PURPOSE'
  /** 委員会の現役委員にだけ返る（委員でない管理者には null）。 */
  memberCount: number | null
  startDate: string | null
  endDate: string | null
  createdAt: string
}

/** 委員会詳細の全項目表示（BE CommitteeResponse。現役委員・組織 ADMIN/DEPUTY_ADMIN 向け）。 */
export interface CommitteeDetail extends CommitteeSummary {
  defaultConfirmationMode: 'NONE' | 'OPTIONAL' | 'REQUIRED'
  defaultAnnouncementEnabled: boolean
  defaultDistributionScope: 'COMMITTEE_ONLY' | 'PARENT_ORG' | 'PARENT_ORG_AND_CHILDREN'
  archivedAt: string | null
  /** 非委員の組織メンバーに状態を見せるか。 */
  discloseStatus: boolean
  /** 非委員の組織メンバーに活動期間を見せるか。 */
  disclosePeriod: boolean
  /** 非委員の組織メンバーに目的タグを見せるか（NAME_AND_PURPOSE では常に見える）。 */
  disclosePurposeTag: boolean
  /** 非委員の組織メンバーに説明文を見せるか（NAME_AND_PURPOSE では常に見える）。 */
  discloseDescription: boolean
  myRole: CommitteeRole | null
}

/**
 * 委員会の縮小表示（BE CommitteeLimitedResponse。委員でない組織メンバー向け。詳細・一覧の両方）。
 * 名前と、委員会が開示を選んだ項目だけが入り、隠された項目はキーごと無い（null ではなく欠落）。
 */
export interface CommitteeLimited {
  viewLevel: 'LIMITED'
  id: number
  organizationId: number
  name: string
  status?: CommitteeSummary['status']
  startDate?: string
  endDate?: string
  purposeTag?: string
  description?: string
}

/** 委員会詳細 API の応答。`viewLevel` で全項目表示と縮小表示を見分ける。 */
export type CommitteeDetailView = CommitteeDetail | CommitteeLimited

/** 委員会一覧 API の 1 行。`viewLevel` で全項目表示と縮小表示を見分ける。 */
export type CommitteeListItem = CommitteeSummary | CommitteeLimited

export type CommitteeRole = 'CHAIR' | 'VICE_CHAIR' | 'SECRETARY' | 'MEMBER'

export interface CommitteeMember {
  userId: number
  displayName: string
  avatarUrl: string | null
  role: CommitteeRole
  joinedAt: string
  leftAt: string | null
  invitedBy: number | null
}

type CommitteeInvitationWire = components['schemas']['CommitteeInvitationResponse']

/**
 * 招集状の 1 件（BE CommitteeInvitationResponse）。生成型を土台に、API が必ず返す項目を必須に絞る。
 * `inviteeDisplayName` は、宛先が親組織に在籍していなければ null（組織の外の人の実名は返らない）。
 */
export type CommitteeInvitation = Required<
  Pick<
    CommitteeInvitationWire,
    | 'id'
    | 'committeeId'
    | 'inviteeUserId'
    | 'inviteeDisplayName'
    | 'proposedRole'
    | 'expiresAt'
    | 'invitationStatus'
    | 'createdAt'
  >
> & {
  resolvedAt: string | null
  resolution: NonNullable<CommitteeInvitationWire['resolution']> | null
}

/**
 * 招集状の発行応答。平文の `inviteToken` を返すのは発行時の一度きり（DB にはハッシュしか残らず、
 * 一覧・詳細の {@link CommitteeInvitation} には含まれない）。
 */
export type CommitteeInvitationIssued = CommitteeInvitation &
  Required<Pick<components['schemas']['CommitteeInvitationIssuedResponse'], 'inviteToken'>>

export interface CommitteeDistributionLog {
  id: number
  committeeId: number
  contentType: string
  contentId: number | null
  targetScope: string
  announcementEnabled: boolean
  confirmationMode: 'NONE' | 'OPTIONAL' | 'REQUIRED'
  confirmableNotificationId: number | null
  announcementFeedIds: number[]
  customTitle: string | null
  customBody: string | null
  createdAt: string
}

export type CommitteeDistributionContentType = 'SURVEY_RESULT' | 'ACTIVITY_RECORD' | 'CIRCULATION_RESULT' | 'CUSTOM_MESSAGE'
export type CommitteeDistributionScope = 'COMMITTEE_ONLY' | 'PARENT_ORG' | 'PARENT_ORG_AND_CHILDREN'
export type CommitteeConfirmationMode = 'NONE' | 'OPTIONAL' | 'REQUIRED'

/** POST /api/v1/committees/{id}/distributions のリクエスト（BE CommitteeDistributeRequest）。 */
export interface CommitteeDistributeRequest {
  contentType: CommitteeDistributionContentType
  contentId?: number | null
  customTitle?: string | null
  customBody?: string | null
  targetScope: CommitteeDistributionScope
  announcementEnabled: boolean
  confirmationMode: CommitteeConfirmationMode
  confirmationDeadlineAt?: string | null
  customHeadline?: string | null
}
