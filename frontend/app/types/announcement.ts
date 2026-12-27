/**
 * F02.6 お知らせウィジェット — 型定義
 */
import type { components } from '~/types/generated'
import type { BroadcastTargetAudience } from '~/types/announcement_broadcast'

export type AnnouncementFeedDto = components['schemas']['AnnouncementFeedItemDto']

export type AnnouncementScopeType = 'TEAM' | 'ORGANIZATION'

export type AnnouncementSourceType =
  | 'BLOG_POST'
  | 'BULLETIN_THREAD'
  | 'TIMELINE_POST'
  | 'CIRCULATION_DOCUMENT'
  /** 旧クライアント表示との互換用。BEの返却値はCIRCULATION_DOCUMENT。 */
  | 'CIRCULATION'
  | 'SURVEY'
  | 'TODO'
  | 'SCHEDULE'
  | 'COMMITTEE_DECISION'
  | 'COMMITTEE_MINUTES'
  | 'ADVERTISER_CAMPAIGN'

export type AnnouncementPriority = 'URGENT' | 'IMPORTANT' | 'NORMAL'

export type AnnouncementVisibility = 'PUBLIC' | 'MEMBERS_AND_ABOVE' | 'SUPPORTERS_AND_ABOVE'

/** BE の一覧 API は authorId（数値）しか返さないため、id 以外は任意。 */
export interface AnnouncementAuthor {
  id: number
  displayName?: string
  avatarUrl?: string | null
}

export interface AnnouncementSourceMeta {
  // BLOG_POST
  postType?: string
  coverImageUrl?: string
  // BULLETIN_THREAD
  categoryName?: string
  replyCount?: number
  // TIMELINE_POST
  attachmentCount?: number
  reactionCount?: number
  // CIRCULATION
  circulationMode?: string
  dueDate?: string
  stampedCount?: number
  totalRecipientCount?: number
  // SURVEY
  responseCount?: number
  targetCount?: number
  expiresAt?: string
}

export interface AnnouncementFeedItem {
  id: number
  scopeType: AnnouncementScopeType
  scopeId: string | number
  sourceType: string | null
  sourceId: number | null
  sourceUrl: string | null
  accessState?: 'FULL' | 'LOCKED'
  contentPreviewAvailable?: boolean
  title: string
  excerpt: string | null
  priority: AnnouncementPriority
  isPinned: boolean
  pinnedAt: string | null
  visibility: AnnouncementVisibility
  author: AnnouncementAuthor | null
  /** 閲覧者がお知らせの登録者か。ダッシュボード応答だけが返す（作者 ID は返さない。CMP-261224-0722） */
  mine?: boolean
  sourceMeta: AnnouncementSourceMeta | null
  /** 送信時の宛先指定の記録（チームグループ宛ての告知のみ。F01.2.1 AC-H17） */
  targetAudience?: BroadcastTargetAudience | null
  isRead: boolean
  startsAt: string | null
  expiresAt: string | null
  createdAt: string
  /**
   * F09.17: 広告由来のお知らせかどうか。
   * true の場合は <AdLabelBadge /> の表示と景品表示法対応の挙動を有効化する。
   */
  isAdvertisement?: boolean
  /** F09.17: 広告主アカウント ID（{@link isAdvertisement} が true の場合のみ） */
  advertiserAccountId?: number
  /** F09.17: メッセージ型キャンペーン ID（UUID 文字列、{@link isAdvertisement} が true の場合のみ） */
  messagingCampaignId?: string
  /** F09.17: お知らせ枠経由の広告であることを明示する固定値 */
  channelType?: 'ANNOUNCEMENT'
}

export interface AnnouncementFeedMeta {
  nextCursor: number | null
  limit: number
  unreadCount: number
  totalCount: number
  hasNext: boolean
}

export interface AnnouncementFeedResponse {
  data: AnnouncementFeedItem[]
  meta: AnnouncementFeedMeta
}

export interface CreateAnnouncementRequest {
  sourceType: AnnouncementSourceType
  sourceId: number
  priority?: AnnouncementPriority
  startsAt?: string | null
  expiresAt?: string | null
}

export interface CreateAnnouncementResponse {
  id: number
  sourceType: AnnouncementSourceType
  sourceId: number
  priority: AnnouncementPriority
  isPinned: boolean
  createdAt: string
}

export interface TogglePinRequest {
  pinned: boolean
}

export interface TogglePinResponse {
  id: number
  isPinned: boolean
  pinnedAt: string | null
  pinnedBy: number | null
}

export interface MarkReadResponse {
  id: number
  isRead: boolean
  readAt: string
}

export interface MarkAllReadResponse {
  /** このリクエストで新たに既読化した件数（既読済みだったものは含まない） */
  markedCount: number
  /**
   * 1 リクエストの防御上限（500 件 × 20 チャンク = 10,000 件）に到達して打ち切り、
   * 未読が残っているか。true のとき「未読 0」と表示してはならない（#2530 ①）。
   */
  hasMoreUnread: boolean
}

/** POST /api/v1/organizations/{orgId}/announcements/read-batch の要求（feedIds は 1〜50 件）。 */
export interface ReadBatchRequest {
  feedIds: number[]
}

/** read-batch の応答。宛先外などで通らなかった ID は黙って飛ばされ、件数だけが返る。 */
export interface ReadBatchResponse {
  markedCount: number
}

export interface AnnouncementFeedParams {
  cursor?: number
  limit?: number
  includeRead?: boolean
  sourceType?: AnnouncementSourceType
}
