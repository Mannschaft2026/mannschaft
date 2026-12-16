/**
 * F07.4 カルテ — 型エイリアス（生成型優先・CLAUDE.md）
 *
 * カルテ本体・写真・作成／更新リクエストは、生成型 `app/types/generated/index.ts`（openapi-typescript 自動生成）の
 * `components['schemas']['*']` を薄く再エクスポートする（生成型が正本。手本は types/match.ts）。
 * かつての手書き型（clientName・staffName・status・notes・sections・photoUrl など）は BE の DTO と食い違い、
 * 作成 400・ピン 400・写真 400・詳細の例外を招いていた（CMP-261204-1816）。
 * 生成型は全項目 optional なので、表示側は `??` で欠損を扱うこと。
 *
 * BE API パス（ChartRecordController / ChartPhotoController / ChartMyController）:
 *   GET    /api/v1/teams/{teamId}/charts                 listCharts（PagedResponse<ChartRecordSummaryResponse>）
 *   POST   /api/v1/teams/{teamId}/charts                 createChart
 *   GET    /api/v1/teams/{teamId}/charts/{id}            getChart（ChartRecordResponse）
 *   PUT    /api/v1/teams/{teamId}/charts/{id}            updateChart（visitDate・version 必須）
 *   GET    /api/v1/teams/{teamId}/charts/staff-candidates listStaffCandidates（担当者候補。CMP-261207-0105）
 *   PATCH  /api/v1/teams/{teamId}/charts/{id}/pin        { isPinned }
 *   PATCH  /api/v1/teams/{teamId}/charts/{id}/share      { isSharedToCustomer }
 *   POST   /api/v1/teams/{teamId}/charts/{id}/photos     multipart（file・photo_type・note・is_shared_to_customer）
 *   GET    /api/v1/charts/me                             listMyCharts
 *   GET    /api/v1/charts/me/{id}                        getMyChart（MyChartDetailResponse。顧客本人・共有済みのみ）
 *
 * チームのカルテ API（/api/v1/teams/{teamId}/charts/**）はチームの管理者（ADMIN、または MANAGE_CHARTS を持つ
 * DEPUTY_ADMIN）専用（CMP-261205-2113）。顧客本人のマイカルテは /api/v1/charts/me 系だけを使う。
 */
import type { components } from '~/types/generated'

type Schemas = components['schemas']

/** カルテ一覧の 1 行（listCharts / listMyCharts / listCustomerCharts）。写真・version は持たない */
export type ChartRecordSummary = Schemas['ChartRecordSummaryResponse']
/** カルテ詳細（getChart / createChart / updateChart / copyChart の応答） */
export type ChartRecordDetail = Schemas['ChartRecordResponse']
/** カルテ写真（表示は signedUrl、説明は note） */
export type ChartPhoto = Schemas['ChartPhotoResponse']
/** カルテ作成リクエスト（customerUserId・visitDate が必須） */
export type CreateChartRecordRequest = Schemas['CreateChartRecordRequest']
/** カルテ更新リクエスト（visitDate・version が必須。未送信の項目は BE で null に上書きされる） */
export type UpdateChartRecordRequest = Schemas['UpdateChartRecordRequest']
/** ピン留めリクエスト（isPinned は @NotNull） */
export type PinChartRequest = Schemas['PinChartRequest']
/** カルテ複製リクエスト */
export type CopyChartRequest = Schemas['CopyChartRequest']
/**
 * マイカルテ詳細（顧客本人向け。CMP-261205-2113 M-3）。薬剤レシピ・身体チャート・カスタム項目・ピン・version・
 * 担当者 ID・セクション設定は持たない。写真は顧客へ共有済みのものだけ
 */
export type MyChartDetail = Schemas['MyChartDetailResponse']
/** マイカルテの写真（共有済みのみ。元のファイル名・メモは持たない） */
export type MyChartPhoto = Schemas['MyChartPhotoResponse']
/** マイカルテ詳細の応答本体 */
export type MyChartDetailApiResponse = Schemas['ApiResponseMyChartDetailResponse']
/** ページング付きカルテ一覧 */
export type ChartRecordPage = Schemas['PagedResponseChartRecordSummaryResponse']
/** カルテ詳細の応答本体 */
export type ChartRecordDetailResponse = Schemas['ApiResponseChartRecordResponse']
/** 写真アップロードの応答本体 */
export type ChartPhotoUploadResponse = Schemas['ApiResponseChartPhotoResponse']
/** 共有設定の応答本体 */
export type ChartShareResponse = Schemas['ApiResponseShareResponse']
/** カルテの担当者候補（userId・displayName。BE の担当者の検証と同じ判定で真の人。CMP-261207-0105） */
export type ChartStaffCandidate = Schemas['ChartStaffCandidateResponse']
/** 担当者候補の応答本体 */
export type ChartStaffCandidatesResponse = Schemas['ApiResponseListChartStaffCandidateResponse']

/**
 * ピン留めの応答本体（BE: ApiResponse<chart.dto.PinResponse>）。
 * 生成型の `PinResponse` は別ドメイン（村のピン）と OpenAPI スキーマ名が衝突しており、カルテの形を表していないため手書きで持つ。
 */
export interface ChartPinResponse {
  data?: { id?: number; isPinned?: boolean }
}

/** カルテセクション種別（BE: chart.SectionType）。sectionsEnabled のキー。生成型は Record<string, boolean> のため UX 用に手書きで持つ */
export type ChartSectionType =
  | 'INTAKE_FORM'
  | 'ALLERGY'
  | 'PHOTOS'
  | 'STAFF'
  | 'BODY_CHART'
  | 'FORMULA'
  | 'PATCH_TEST'
  | 'PROGRESS_GRAPH'
  | 'NEXT_MEMO'

/** 写真種別（BE: chart.PhotoType）。アップロード時の photo_type */
export type ChartPhotoType = 'BEFORE' | 'AFTER' | 'DURING' | 'REFERENCE'

/** カルテ一覧の検索条件（BE: listCharts の @RequestParam 名） */
export interface ChartListParams {
  page?: number
  size?: number
  customerUserId?: number
  staffUserId?: number
  visitDateFrom?: string
  visitDateTo?: string
  isSharedToCustomer?: boolean
  keyword?: string
}

/** 旧テンプレート（legacy chart-templates）のセクション設定。ChartTemplate が参照するため残す */
export interface ChartSectionConfig {
  bodyChart: boolean
  colorRecipe: boolean
  beforeAfter: boolean
  questionnaire: boolean
  consent: boolean
}

export interface ChartTemplate {
  id: number
  teamId: number
  name: string
  sections: ChartSectionConfig
  questionnaireJson: QuestionnaireItem[] | null
  createdAt: string
}

export interface QuestionnaireItem {
  question: string
  type: 'TEXT' | 'SELECT' | 'CHECKBOX'
  options?: string[]
  required: boolean
}

export interface ChartFormula {
  id: number
  chartId: number
  name: string
  description: string | null
  ingredients: string | null
  instructions: string | null
  sortOrder: number
  createdAt: string
  updatedAt: string
}

export interface ChartIntakeForm {
  id: number
  chartId: number
  formData: Record<string, unknown>
  submittedAt: string | null
  createdAt: string
  updatedAt: string
}

export interface ChartBodyMark {
  markType: string
  x: number
  y: number
  label: string | null
}

export interface ChartCustomField {
  id: number
  teamId: number
  fieldName: string
  fieldType: string
  options: string[] | null
  required: boolean
  sortOrder: number
  createdAt: string
}

export interface ChartRecordTemplate {
  id: number
  teamId: number
  name: string
  templateData: Record<string, unknown>
  createdAt: string
  updatedAt: string
}

export interface ChartSectionSettings {
  sections: Array<{
    key: string
    label: string
    enabled: boolean
    sortOrder: number
  }>
}

export interface ChartCustomerProgress {
  fieldId: number
  fieldName: string
  dataPoints: Array<{
    visitDate: string
    value: string | number | null
  }>
}
