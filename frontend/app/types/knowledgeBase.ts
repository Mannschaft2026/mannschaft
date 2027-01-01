export type KbAccessLevel = 'ALL_MEMBERS' | 'ADMIN_ONLY' | 'CUSTOM'
export type KbPageStatus = 'DRAFT' | 'PUBLISHED' | 'ARCHIVED'

export interface KbPageSummaryResponse {
  id: number
  parentId: number | null
  path: string
  depth: number
  title: string
  slug: string
  icon: string | null
  accessLevel: KbAccessLevel
  status: KbPageStatus
  viewCount: number
  version: number
  updatedAt: string
}

export interface KbPageResponse {
  id: number
  scopeType: string
  scopeId: string
  parentId: number | null
  path: string
  depth: number
  title: string
  slug: string
  body: string | null
  icon: string | null
  accessLevel: KbAccessLevel
  status: KbPageStatus
  viewCount: number
  createdBy: number | null
  lastEditedBy: number | null
  version: number
  createdAt: string
  updatedAt: string
  /** 詳細の取得でだけ使う。ほかの操作の応答では null のことがある。 */
  pinned?: boolean | null
  favorited?: boolean | null
}

/** 更新履歴の 1 件（更新前の内容。現行版は含まれない）。 */
export interface KbPageRevisionSummaryResponse {
  id: number
  revisionNumber: number
  editorId: number | null
  changeSummary: string | null
  createdAt: string
}

export interface CreateKbPageRequest {
  title: string
  slug?: string
  body?: string
  icon?: string
  accessLevel?: KbAccessLevel
  parentId?: number
  templateId?: number
}

export interface UpdateKbPageRequest {
  title?: string
  body?: string
  icon?: string
  accessLevel?: KbAccessLevel
  version: number
}

export interface MoveKbPageRequest {
  newParentId?: number | null
}
