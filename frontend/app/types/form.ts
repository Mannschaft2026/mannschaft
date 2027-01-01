import type { components } from '~/types/generated'

/**
 * F05.7 フォームの API の型。
 *
 * 生成型（OpenAPI）は全項目が省略可能で null を表さないため、応答は生成型を土台に
 * BE が必ず返す項目を必須にし、null になりうる項目を明示する。要求は生成型をそのまま使い、
 * BE の @NotBlank / @NotNull の項目だけ必須にする。
 */
type Schemas = components['schemas']

export type FormTemplateStatus = 'DRAFT' | 'PUBLISHED' | 'CLOSED' | 'ARCHIVED'
export type SubmissionStatus = 'DRAFT' | 'SUBMITTED' | 'APPROVED' | 'REJECTED' | 'RETURNED'
export type FormFieldType =
  | 'TEXT'
  | 'TEXTAREA'
  | 'NUMBER'
  | 'DATE'
  | 'SELECT'
  | 'MULTI_SELECT'
  | 'CHECKBOX'
  | 'RADIO'
  | 'FILE'
  | 'SIGNATURE'
  | 'SEAL'
  | 'LABEL'

export type FormScopeDto = Required<Schemas['FormScopeDto']>

// === Form Template ===
export type FormTemplateContentDto = Required<Pick<Schemas['FormContentDto'], 'name' | 'sortOrder'>> & {
  description: string | null
  icon: string | null
  color: string | null
}
export type FormTemplateWorkflowDto = Required<
  Pick<Schemas['FormWorkflowDto'], 'requiresApproval' | 'isSealOnPdf'>
> & { workflowTemplateId: number | null }
/** maxSubmissionsPerUser は 0 が無制限。 */
export type FormTemplateEditPolicyDto = Required<Schemas['FormEditPolicyDto']>
/** targetCount は 0 が未設定。 */
export type FormTemplateStatsDto = Required<Pick<Schemas['FormStatsDto'], 'submissionCount' | 'targetCount'>> & {
  presetId: number | null
}
export interface FormTemplateTimelineDto {
  deadline: string | null
  publishedAt: string | null
  closedAt: string | null
}
export type FormTemplateAuditDto = Required<
  Pick<Schemas['FormAuditDto'], 'version' | 'createdAt' | 'updatedAt'>
> & { createdBy: number | null }

export type FormFieldResponse = Required<
  Pick<Schemas['FormFieldResponse'], 'id' | 'templateId' | 'fieldKey' | 'fieldLabel' | 'isRequired' | 'sortOrder'>
> & {
  fieldType: FormFieldType
  autoFillKey: string | null
  optionsJson: string | null
  placeholder: string | null
}

export interface FormTemplateResponse {
  id: number
  status: FormTemplateStatus
  scope: FormScopeDto
  content: FormTemplateContentDto
  workflow: FormTemplateWorkflowDto
  editPolicy: FormTemplateEditPolicyDto
  stats: FormTemplateStatsDto
  timeline: FormTemplateTimelineDto
  audit: FormTemplateAuditDto
  fields: FormFieldResponse[]
}

export type FormFieldRequest = Schemas['FormFieldRequest'] & {
  fieldKey: string
  fieldLabel: string
  fieldType: string
}
export type CreateFormTemplateRequest = Omit<Schemas['CreateFormTemplateRequest'], 'fields'> & {
  name: string
  fields?: FormFieldRequest[]
}
/** clearDeadline=true で締切を解除する（deadline とは同時に指定できない）。 */
export type UpdateFormTemplateRequest = Omit<Schemas['UpdateFormTemplateRequest'], 'fields'> & {
  fields?: FormFieldRequest[]
}

// === Form Submission ===
export type FormSubmissionMetaDto = Required<
  Pick<Schemas['FormSubmissionMetaDto'], 'templateId' | 'submissionCountForUser' | 'version'>
> & {
  /** 退会して削除されたユーザーの提出は null。 */
  submittedBy: number | null
  workflowRequestId: number | null
  /** 削除されたテンプレートは null。 */
  templateName: string | null
}
export interface FormSubmissionPdfDto {
  pdfFileKey: string | null
}
export type FormSubmissionAuditDto = Required<Schemas['FormSubmissionAuditDto']>

export type SubmissionValueResponse = Required<
  Pick<Schemas['SubmissionValueResponse'], 'id' | 'submissionId' | 'fieldKey' | 'isAutoFilled' | 'createdAt'>
> & {
  fieldType: FormFieldType
  textValue: string | null
  numberValue: number | null
  dateValue: string | null
  fileKey: string | null
}

export interface FormSubmissionResponse {
  id: number
  status: SubmissionStatus
  scope: FormScopeDto
  meta: FormSubmissionMetaDto
  pdf: FormSubmissionPdfDto
  audit: FormSubmissionAuditDto
  values: SubmissionValueResponse[]
}

export type SubmissionValueRequest = Schemas['SubmissionValueRequest'] & {
  fieldKey: string
  fieldType: FormFieldType
}
export type CreateFormSubmissionRequest = Omit<Schemas['CreateFormSubmissionRequest'], 'values'> & {
  values?: SubmissionValueRequest[]
}
export type UpdateFormSubmissionRequest = Omit<Schemas['UpdateFormSubmissionRequest'], 'values'> & {
  values?: SubmissionValueRequest[]
}

// === 添付 ===
export type FormUploadUrlRequest = Required<Schemas['FormUploadUrlRequest']>
export type FormUploadUrlResponse = Required<Schemas['FormUploadUrlResponse']>
