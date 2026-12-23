export type BlogPostStatus =
  | 'DRAFT'
  | 'PUBLISHED'
  | 'SCHEDULED'
  | 'PENDING_REVIEW'
  | 'PENDING_SELF_REVIEW'
  | 'REJECTED'
  | 'ARCHIVED'
  /** 公開後に作者・管理者が公開面から下げた非公開（下書きとは別。CMP-261202-1047） */
  | 'UNPUBLISHED'
export type BlogPostScope = 'TEAM' | 'ORGANIZATION' | 'PUBLIC' | 'PERSONAL'

export interface BlogPostContent {
  title: string
  slug: string
  body: string | null
  excerpt: string | null
  coverImageUrl: string | null
}

export interface BlogPostMeta {
  status: BlogPostStatus
  visibility: string | null
  postType: string | null
  publicVisible: boolean
}

export interface BlogPostAudit {
  publishedAt: string | null
  /** 楽観ロック用バージョン番号（BE の audit.version）。PUT・自動保存の必須項目 */
  version?: number | null
  createdAt: string
  updatedAt: string
  createdBy: { id: number; displayName: string; avatarUrl: string | null } | null
}

export interface BlogPostScope2 {
  teamId: number | null
  organizationId: number | null
  /**
   * 個人記事の持ち主のユーザー ID。個人記事以外、または持ち主が退会者（users 行なし・論理削除済み・ID 0）のときは null
   * （CMP-261218-1621。DB には孤児 ID が残るが API は返さない）。
   */
  userId: number | null
  /** 投稿者のユーザー ID。投稿者が退会者のときは null（CMP-261218-1621）。null を前提に表示・導線を作ること。 */
  authorId?: number | null
  /**
   * チーム記事のチーム slug（BE が記事応答に常に含める。チーム記事以外・論理削除済みチームは null）。
   * チームページの URL は slug 前提のため、遷移先はこれから作る（数値 teamId で URL を作らない）。
   */
  teamSlug: string | null
  /** 組織記事の組織 slug（BE が記事応答に常に含める。組織記事以外・論理削除済み組織は null）。 */
  organizationSlug: string | null
}

export interface BlogPostStats {
  viewCount: number
  readingTimeMinutes: number | null
  mitayo: boolean
  mitayoCount: number
}

export interface BlogPostResponse {
  id: number
  /** 記事の名義（REAL_NAME / SOCIAL_PROFILE）。作者専用 API（edit-source・マイ記事取得）だけが返す（CMP-261008-1704）。 */
  identity?: string | null
  content?: BlogPostContent
  meta?: BlogPostMeta
  audit?: BlogPostAudit
  scope?: BlogPostScope2
  stats?: BlogPostStats
  /** @deprecated 現行APIの著者IDは scope.authorId。旧レスポンスの表示情報のみ。 */
  author?: { id: number; displayName: string; avatarUrl: string | null }
  tags: BlogTag[]
  seriesId: number | null
  seriesName: string | null
  seriesOrder: number | null
  scheduledAt: string | null
  /** @deprecated scopeType は scope?.organizationId / scope?.teamId / scope?.userId で判定 */
  scopeType?: BlogPostScope
  /** @deprecated scopeId は scope?.organizationId / scope?.teamId / scope?.userId で判定 */
  scopeId?: number | null
}

export interface BlogReactionResponse {
  blogPostId: number
  mitayo: boolean
  mitayoCount: number
}

export interface BlogTag {
  id: number
  name: string
  postCount: number
}

export interface BlogSeries {
  id: number
  title: string
  description: string | null
  postCount: number
  createdAt: string
}

export interface BlogRevision {
  id: number
  title: string
  editedAt: string
  editedBy: { id: number; displayName: string }
}
