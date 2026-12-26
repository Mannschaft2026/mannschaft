export type OnboardingTemplateStatus = 'DRAFT' | 'ACTIVE' | 'ARCHIVED'
export type OnboardingProgressStatus = 'IN_PROGRESS' | 'COMPLETED' | 'SKIPPED'
export type OnboardingStepType = 'MANUAL' | 'URL' | 'FORM' | 'KNOWLEDGE_BASE' | 'PROFILE_COMPLETION'
export type OnboardingCompletionType = 'MANUAL' | 'AUTO_FORM' | 'AUTO_KB_VIEW' | 'AUTO_PROFILE' | 'ADMIN_OVERRIDE'
export type OnboardingScopeType = 'TEAM' | 'ORGANIZATION'
export type OnboardingPresetCategory = 'SPORTS' | 'RESIDENTIAL' | 'BUSINESS' | 'MEDICAL' | 'EDUCATION' | 'OTHER'

export interface OnboardingTemplate {
  id: number
  scopeType: OnboardingScopeType
  scopeId: number
  name: string
  description: string | null
  welcomeMessage: string | null
  status: OnboardingTemplateStatus
  deadlineDays: number | null
  reminderDaysBefore: number | null
  isOrderEnforced: boolean
  isAdminNotifiedOnComplete: boolean
  isTimelinePostedOnComplete: boolean
  steps: OnboardingTemplateStep[]
  version: number
  createdAt: string
}

export interface OnboardingTemplateStep {
  id: number
  title: string
  description: string | null
  stepType: OnboardingStepType
  referenceId: number | null
  referenceUrl: string | null
  deadlineOffsetDays: number | null
  sortOrder: number
}

/** 管理者の進捗一覧の 1 件（BE: OnboardingProgressResponse）。 */
export interface OnboardingProgressSummary {
  id: number
  /** displayName は退会等で解決できない利用者だと null */
  user: { id: number, displayName: string | null, avatarUrl: string | null }
  templateName: string | null
  status: OnboardingProgressStatus
  totalSteps: number
  completedSteps: number
  completionRate: number
  deadlineAt: string | null
  startedAt: string
  completedAt: string | null
}

/** 進捗の詳細（BE: OnboardingProgressDetailResponse）。自分の一覧もこの形。 */
export interface OnboardingProgressDetail {
  id: number
  scopeType: OnboardingScopeType
  scopeId: number
  scopeName: string
  /** テンプレートが削除済みなら null（このとき steps は空） */
  templateName: string | null
  welcomeMessage: string | null
  status: OnboardingProgressStatus
  totalSteps: number
  completedSteps: number
  completionRate: number
  deadlineAt: string | null
  startedAt: string
  completedAt: string | null
  steps: OnboardingStepProgress[]
}

export interface OnboardingStepProgress {
  stepId: number
  title: string
  description: string | null
  stepType: OnboardingStepType
  referenceId: number | null
  referenceUrl: string | null
  isCompleted: boolean
  completedAt: string | null
  completionType: OnboardingCompletionType | null
  deadlineAt: string | null
  canComplete: boolean
  isLocked: boolean
}

export interface OnboardingPreset {
  id: number
  name: string
  description: string | null
  category: OnboardingPresetCategory
  welcomeMessage: string | null
  isOrderEnforced: boolean
  deadlineDays: number | null
  steps: OnboardingPresetStep[]
}

export interface OnboardingPresetStep {
  title: string
  description: string | null
  stepType: OnboardingStepType
  referenceUrl: string | null
  deadlineOffsetDays: number | null
  sortOrder: number
}

/** テンプレート更新（全置換。未設定の項目は null で送る）。 */
export interface UpdateTemplateRequest {
  name: string
  description: string | null
  welcomeMessage: string | null
  isOrderEnforced: boolean
  deadlineDays: number | null
  reminderDaysBefore: number | null
  isAdminNotifiedOnComplete: boolean
  isTimelinePostedOnComplete: boolean
  steps: CreateStepRequest[]
}

export interface CreateTemplateRequest extends UpdateTemplateRequest {
  presetId?: number
}

export interface CreateStepRequest {
  title: string
  description: string | null
  stepType: OnboardingStepType
  referenceId: number | null
  referenceUrl: string | null
  deadlineOffsetDays: number | null
  sortOrder: number
}
