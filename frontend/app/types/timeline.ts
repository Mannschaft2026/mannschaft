import type { components } from '~/types/generated'

/** 努力由来の投稿の共有内容（生成型。API §4.2 の SharedRecord）。 */
export type EffortSharedRecord = components['schemas']['EffortSharedRecord']
/** 投稿の由来。努力由来だけ非 null。 */
export type EffortTimelineSourceType = 'PERSONAL_EFFORT_SHARE'

export type TimelineScopeType = 'TEAM' | 'ORGANIZATION' | 'PUBLIC' | 'VILLAGE'
export type TimelinePostStatus = 'PUBLISHED' | 'DRAFT' | 'SCHEDULED'
export type TimelineAttachmentType = 'IMAGE' | 'VIDEO_FILE' | 'VIDEO_LINK' | 'LINK_PREVIEW'
export type VideoProcessingStatus = 'PENDING' | 'PROCESSING' | 'READY' | 'FAILED'
export type PostedAsType = 'USER' | 'TEAM' | 'ORGANIZATION' | 'SOCIAL_PROFILE'

/**
 * 村行事の自動投稿種別（F17.2 Wave2 ①フィード還流・§3.2）。
 * 非 null なら村の行事案内名義のシステム投稿。通常投稿は null/undefined。
 */
export type SystemPostType = 'EVENT_CREATED' | 'EVENT_UPCOMING' | 'MEETUP_CONFIRMED' | 'FESTIVAL_STARTED'

/**
 * 組織タイムラインの配下配信範囲（CMP-058 / BE PR #2846・#2849）。
 *
 * - `DIRECT`      … その組織のメンバーだけに配信（既定）
 * - `CHILDREN`    … 直下の子組織まで配信
 * - `DESCENDANTS` … 配下すべての組織へ配信
 *
 * `scopeType === 'ORGANIZATION'` のときだけ配信範囲に寄与する。
 * `CHILDREN` / `DESCENDANTS` の指定は組織の ADMIN / DEPUTY_ADMIN のみ許され、
 * それ以外が指定すると BE が `COMMON_002`（403）で拒否する。
 * 返信は親投稿から継承するためクライアントは指定しない。
 */
export type TimelineDeliveryScope = 'DIRECT' | 'CHILDREN' | 'DESCENDANTS'

/** 配信範囲の既定値（何も選ばなければこの値で送られる）。 */
export const DEFAULT_DELIVERY_SCOPE: TimelineDeliveryScope = 'DIRECT'

/** 選択肢の並び順（UI の表示順の正本）。 */
export const DELIVERY_SCOPE_OPTIONS: readonly TimelineDeliveryScope[] = [
  'DIRECT',
  'CHILDREN',
  'DESCENDANTS',
] as const

/** ミュート対象の種別（BE `MuteRequest.mutedType`）。 */
export type TimelineMutedType = 'TEAM' | 'ORGANIZATION'

/** ミュート登録の上限件数（BE 超過時は `TIMELINE_017`）。 */
export const MAX_TIMELINE_MUTES = 200

/** ミュート1件（BE `MuteResponse`）。 */
export interface TimelineMute {
  id: number
  userId: number
  mutedType: TimelineMutedType
  mutedId: number
  createdAt: string
}

export const CONTENT_TRUNCATE_LENGTH = 500

export interface TimelineUser {
  /** 名無しの行（`anonymous: true`）は null */
  id: number | null
  displayName: string | null
  avatarUrl: string | null
  anonymous?: boolean
}

export interface PostedAs {
  type: PostedAsType
  id: number
  name?: string
  logoUrl?: string
  handle?: string
  displayName?: string
  avatarUrl?: string
}

/** 添付ファイル本体（file_key はR2生キー。表示URLは image/video 側の署名URLを使う）。 */
export interface TimelineAttachmentFile {
  fileKey?: string
  originalFilename?: string
  fileSize?: number
  mimeType?: string
}

/**
 * 画像添付。url/thumbnailUrl はBEが StorageAccessService でACL照合後に解決した署名付き表示URL。
 * DBには生キーしか無いためBEが署名して返す（FEはR2を署名できない）。画像は別サムネイルを
 * 持たないため thumbnailUrl は url と同一値。
 */
export interface TimelineAttachmentImage {
  imageWidth?: number
  imageHeight?: number
  url?: string
  thumbnailUrl?: string
}

/** 動画添付（videoUrl/videoThumbnailUrl は署名URLまたは外部URL）。 */
export interface TimelineAttachmentVideo {
  videoUrl?: string
  videoThumbnailUrl?: string
  videoTitle?: string
  videoThumbnailKey?: string
  videoDurationSeconds?: number
  videoCodec?: string
  videoWidth?: number
  videoHeight?: number
  videoProcessingStatus?: VideoProcessingStatus
}

/** リンクプレビュー添付（OGP）。 */
export interface TimelineAttachmentLink {
  linkUrl?: string
  ogTitle?: string
  ogDescription?: string
  ogImageUrl?: string
  ogSiteName?: string
}

/**
 * タイムライン投稿の添付。BE の {@code TimelineAttachmentResponse}（ネスト形 file/image/video/link）と
 * 1:1 対応する。生成型 {@code components['schemas']['TimelineAttachmentResponse']} と同形。
 */
export interface TimelineAttachment {
  id: number
  attachmentType: TimelineAttachmentType
  sortOrder?: number
  file?: TimelineAttachmentFile
  image?: TimelineAttachmentImage
  video?: TimelineAttachmentVideo
  link?: TimelineAttachmentLink
}

export interface TimelinePollOption {
  id: number
  optionText: string
  voteCount: number
  sortOrder: number
}

export interface TimelinePoll {
  id: number
  question: string
  options: TimelinePollOption[]
  totalVoteCount: number
  myVoteOptionId: number | null
  isClosed: boolean
  expiresAt: string | null
}

export interface RepostOf {
  id: number | null
  deleted?: boolean
  contentPreview?: string
  user?: TimelineUser
  postedAs?: PostedAs | null
}

export interface PostScopeDto {
  scopeType: TimelineScopeType
  scopeId: string
  /** VILLAGE スコープの UUID。既存の数値 scopeId（常に 0）と併存する。 */
  scopeVillageId?: string | null
  /** 投稿元スコープ名（個人集約タイムラインで BE から enrich。TEAM/ORGANIZATION/VILLAGE、その他は null） */
  name?: string | null
  /** 投稿元スコープ slug（TEAM/ORGANIZATION の遷移先生成、村は UUID 遷移で補助表示。null 可） */
  slug?: string | null
}

export interface PostAuthorDto {
  /** 名無しの行は null */
  userId: number | null
  socialProfileId: number | null
  postedAsType: string | null
  postedAsId: number | null
}

export interface PostContentDto {
  content: string | null
  parentId: number | null
  repostOfId: number | null
  status: TimelinePostStatus
  scheduledAt: string | null
  isPinned: boolean
}

export interface PostStatsDto {
  repostCount: number
  reactionCount: number
  replyCount: number
  attachmentCount: number
  editCount: number
}

/** 詳細APIでは「みたよ！」の状態と件数が stats に含まれる。 */
export interface PostDetailStatsDto extends PostStatsDto {
  mitayo: boolean
  mitayoCount: number
}

export interface PostAuditDto {
  createdAt: string
  updatedAt: string
}

export interface TimelinePostResponse {
  id: number
  scope: PostScopeDto
  author: PostAuthorDto
  content: PostContentDto
  stats: PostStatsDto
  audit: PostAuditDto
  /**
   * 村行事のシステム自動投稿種別（F17.2 Wave2 §3.9(b)）。BE: `PostResponse.systemPostType`。
   * 非 null/undefined のときは `user`/`postedAs` とも null（投稿者不在）なので、
   * 表示名・アバターは i18n の固定表示（`village.systemPost.authorName`）にフォールバックする。
   */
  systemPostType?: SystemPostType | null
  /** 投稿の由来。努力由来（頑張り記録のチーム共有）だけ `PERSONAL_EFFORT_SHARE`。通常の投稿は null/未設定（F06.4.1 API §4.2）。 */
  sourceType?: EffortTimelineSourceType | null
  /** 努力由来の投稿の共有内容。`sourceType` が非 null のときだけ載る。 */
  effortShare?: EffortSharedRecord | null
  // --- フィード固有の enrichment フィールド（バックエンドから付加されるが PostResponse 外） ---
  user: TimelineUser | null
  postedAs: PostedAs | null
  isBookmarked: boolean
  isEdited: boolean
  isTruncated: boolean
  mitayo: boolean
  mitayoCount: number
  attachments: TimelineAttachment[]
  repostOf: RepostOf | null
  poll: TimelinePoll | null
  /** 閲覧者ごとのサーバー判定（CMP-261222-2300）。FE は ID を比べない。 */
  isMine?: boolean
  canEdit?: boolean
  canDelete?: boolean
}

export interface TimelineFeedResponse {
  data: {
    pinned: TimelinePostResponse[]
    posts: TimelinePostResponse[]
  }
  meta: {
    nextCursor: number | null
    limit: number
    hasNext: boolean
  }
}

export interface TimelinePostDetailResponse {
  data: Omit<TimelinePostResponse, 'stats' | 'mitayo' | 'mitayoCount'> & {
    stats: PostDetailStatsDto
    recentReplies: TimelinePostResponse[]
  }
}

export interface CreateTimelinePostRequest {
  scopeType: TimelineScopeType
  scopeId?: number
  /** 配下配信範囲。省略時は BE 側で `DIRECT` 扱い（`scopeType === 'ORGANIZATION'` のみ有効）。 */
  deliveryScope?: TimelineDeliveryScope
  postedAsType?: PostedAsType
  postedAsId?: number
  socialProfileId?: number
  content?: string
  status?: TimelinePostStatus
  scheduledAt?: string
  videoUrls?: string[]
  poll?: {
    question: string
    options: string[]
    expiresAt?: string
  }
}

export interface UpdateTimelinePostRequest {
  content?: string
  status?: TimelinePostStatus
  scheduledAt?: string
}

export interface TimelineReplyRequest {
  content: string
}

export interface RepostRequest {
  content?: string
}

export interface TimelineEditHistory {
  id: number
  contentBefore: string
  editedAt: string
}

