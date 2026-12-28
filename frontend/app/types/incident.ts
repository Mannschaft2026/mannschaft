export type IncidentStatus =
  | 'REPORTED'
  | 'ACKNOWLEDGED'
  | 'IN_PROGRESS'
  | 'RESOLVED'
  | 'CONFIRMED'
  | 'REOPENED'
  | 'CLOSED'
export type IncidentPriority = 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL'

export interface IncidentSummaryResponse {
  id: number
  title: string
  status: IncidentStatus
  priority: IncidentPriority
  slaDeadline: string | null
  isSlaBreached: boolean
  reportedBy: number
  createdAt: string
}

export interface IncidentResponse {
  id: number
  scopeType: string
  scopeId: string
  categoryId: number | null
  title: string
  description: string | null
  status: IncidentStatus
  priority: IncidentPriority
  slaDeadline: string | null
  isSlaBreached: boolean
  reportedBy: number
  workflowRequestId: number | null
  createdAt: string
  updatedAt: string
  /** 閲覧者が今選べる状態遷移 */
  allowedTransitions: IncidentStatus[]
  canEdit: boolean
  assignees: IncidentAssignee[]
}

export interface IncidentAssignee {
  userId: number
  /** 退会などで名前を引けないときは null */
  displayName: string | null
}

export interface IncidentUser {
  id: number
  displayName: string
}

export interface IncidentStatusHistoryResponse {
  id: number
  fromStatus: IncidentStatus | null
  toStatus: IncidentStatus
  comment: string | null
  user: IncidentUser
  createdAt: string
}

export interface IncidentCategoryResponse {
  id: number
  scopeType: string
  scopeId: string
  name: string
  description: string | null
  icon: string | null
  color: string | null
  slaHours: number | null
  isActive: boolean
  sortOrder: number
}

export interface ReportIncidentRequest {
  scopeType: string
  scopeId: string
  categoryId?: number
  title: string
  description?: string
  priority?: IncidentPriority
}

export interface UpdateIncidentRequest {
  title?: string
  description?: string
  priority?: IncidentPriority
}

export interface AssignIncidentRequest {
  assigneeId: number
  assigneeType: string
}

export interface CreateIncidentCategoryRequest {
  scopeType: string
  scopeId: string
  name: string
  description?: string
  icon?: string
  color?: string
  slaHours?: number
  sortOrder?: number
}

export interface UpdateIncidentCategoryRequest {
  name?: string
  description?: string
  icon?: string
  color?: string
  slaHours?: number
  isActive?: boolean
  sortOrder?: number
}

export interface ChangeStatusRequest {
  status: IncidentStatus
  comment?: string
}

export interface IncidentCommentResponse {
  id: number
  incidentId: number
  userId: number
  user: IncidentUser
  body: string
  isInternal: boolean
  createdAt: string
}

export interface PagedResponseIncidentSummaryResponse {
  data: IncidentSummaryResponse[]
  meta: {
    page: number
    size: number
    total: number
    totalPages: number
  }
}
