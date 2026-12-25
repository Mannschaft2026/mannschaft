export type FeedbackStatus = 'OPEN' | 'IN_PROGRESS' | 'RESPONDED' | 'CLOSED'

export interface FeedbackResponse {
  id: number
  scopeType: string
  scopeId: number | null
  category: string
  title: string
  body: string
  isAnonymous: boolean
  submittedBy: number
  status: FeedbackStatus
  adminResponse: string | null
  respondedBy: number | null
  respondedAt: string | null
  isPublicResponse: boolean
  voteCount: number
  createdAt: string
  updatedAt: string
}

export interface CreateFeedbackRequest {
  scopeType: string
  scopeId?: number | null
  category: string
  title?: string
  body: string
  isAnonymous?: boolean
}
