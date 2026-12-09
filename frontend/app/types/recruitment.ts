import type { components } from '~/types/generated'

/**
 * F03.11 募集型予約の型定義 (Phase 1+5a)。
 * Backend DTO と 1:1 で対応。手動管理 (frontend/app/types/ 規約)。
 */

export type RecruitmentScopeType = 'PERSONAL' | 'TEAM' | 'ORGANIZATION'

/** F22.1 市 謝礼決済: 受領主体種別（BE ConnectPaymentErrorCode PAYEE_REQUIRED 参照） */
export type RecruitmentPayeeKind = 'USER' | 'TEAM' | 'ORG'

export type RecruitmentManagementScope = 'TEAM' | 'ORGANIZATION'
export type RecruitmentTemplate = components['schemas']['RecruitmentTemplateResponse']
export type RecruitmentTemplateCreate = components['schemas']['RecruitmentTemplateCreateRequest']
export type RecruitmentTemplateUpdate = components['schemas']['RecruitmentTemplateUpdateRequest'] & {
  clearDefaultCancellationPolicy?: boolean
}
export type CreateRecruitmentFromTemplate = components['schemas']['CreateFromTemplateRequest']

export type RecruitmentParticipationType = 'INDIVIDUAL' | 'TEAM'

export type RecruitmentVisibility =
  | 'PUBLIC'
  | 'SCOPE_ONLY'
  | 'SELECTED_SCOPES'
  | 'SUPPORTERS_ONLY'
  | 'FRIEND_TEAMS_ONLY'

export type RecruitmentListingStatus =
  | 'DRAFT'
  | 'OPEN'
  | 'FULL'
  | 'CLOSED'
  | 'CANCELLED'
  | 'AUTO_CANCELLED'
  | 'COMPLETED'

export type RecruitmentParticipantType = 'USER' | 'TEAM'

export type RecruitmentParticipantStatus =
  | 'APPLIED'
  | 'CONFIRMED'
  | 'WAITLISTED'
  | 'CANCELLED'
  | 'NO_SHOW'
  | 'ATTENDED'

export type CancellationFeeType = 'PERCENTAGE' | 'FIXED'

// ===========================================
// Response (Backend → Frontend)
// ===========================================

export interface RecruitmentCategoryResponse {
  id: number
  code: string
  nameI18nKey: string
  icon: string | null
  defaultParticipationType: RecruitmentParticipationType
  displayOrder: number
  isActive: boolean
}

export interface RecruitmentSubcategoryResponse {
  id: number
  categoryId: number
  scopeType: RecruitmentScopeType
  scopeId: string
  name: string
  displayOrder: number
}

export interface RecruitmentListingResponse {
  id: number
  scopeType: RecruitmentScopeType
  scopeId: string
  categoryId: number
  categoryNameI18nKey: string | null
  subcategoryId: number | null
  subcategoryName: string | null
  title: string
  description: string | null
  participationType: RecruitmentParticipationType
  startAt: string
  endAt: string
  applicationDeadline: string
  autoCancelAt: string
  capacity: number
  minCapacity: number
  confirmedCount: number
  waitlistCount: number
  waitlistMax: number
  paymentEnabled: boolean
  price: number | null
  /** F22.1 市 謝礼決済: 受領主体種別（USER/TEAM/ORG）。決済無効札は null。 */
  payeeKind: RecruitmentPayeeKind | null
  /** F22.1 市 謝礼決済: payeeKind=USER の受領者ユーザーID。それ以外は null。 */
  payeeUserId: number | null
  visibility: RecruitmentVisibility
  audienceScopes?: import('~/types/market').MarketAudienceScope[]
  status: RecruitmentListingStatus
  location: string | null
  reservationLineId: number | null
  imageUrl: string | null
  cancellationPolicyId: number | null
  createdBy: number
  cancelledAt: string | null
  cancelledBy: number | null
  cancelledReason: string | null
  createdAt: string
  updatedAt: string
}

export interface RecruitmentListingSummaryResponse {
  id: number
  categoryId: number
  categoryNameI18nKey: string | null
  title: string
  participationType: RecruitmentParticipationType
  startAt: string
  endAt: string
  applicationDeadline: string
  capacity: number
  minCapacity: number
  confirmedCount: number
  waitlistCount: number
  status: RecruitmentListingStatus
  visibility: RecruitmentVisibility
  audienceScopes?: import('~/types/market').MarketAudienceScope[]
  location: string | null
  imageUrl: string | null
  paymentEnabled: boolean
  price: number | null
}

export interface RecruitmentParticipantResponse {
  id: number
  listingId: number
  participantType: RecruitmentParticipantType
  userId: number | null
  teamId: number | null
  appliedBy: number
  status: RecruitmentParticipantStatus
  waitlistPosition: number | null
  note: string | null
  appliedAt: string
  statusChangedAt: string
}

export interface CancellationPolicyTierResponse {
  id: number
  policyId: number
  tierOrder: number
  appliesAtOrBeforeHours: number
  feeType: CancellationFeeType
  feeValue: number
}

export interface CancellationPolicyResponse {
  id: number
  scopeType: RecruitmentScopeType
  scopeId: string
  policyName: string | null
  freeUntilHoursBefore: number
  isTemplatePolicy: boolean
  isInUse?: boolean
  createdBy: number
  createdAt: string
  updatedAt: string
  tiers: CancellationPolicyTierResponse[]
}

export interface CancellationFeeEstimateResponse {
  listingId: number
  policyId: number | null
  feeAmount: number
  appliedTierId: number | null
  tierOrder: number | null
  feeType: CancellationFeeType | null
  freeUntilApplied: boolean
  hoursBeforeStart: number
  calculatedAt: string
}

// Phase 2 追加型

export type RecruitmentDistributionTargetType =
  | 'MEMBERS'
  | 'SUPPORTERS'
  | 'FOLLOWERS'
  | 'PUBLIC_FEED'

export interface RecruitmentDistributionTargetResponse {
  id: number
  listingId: number
  targetType: RecruitmentDistributionTargetType
  createdAt: string
}

export interface RecruitmentMyListingItem {
  id: number
  listingId: number
  participantType: RecruitmentParticipantType
  userId: number | null
  teamId: number | null
  appliedBy: number
  status: RecruitmentParticipantStatus
  waitlistPosition: number | null
  note: string | null
  appliedAt: string
  statusChangedAt: string
}

export interface RecruitmentFeedItem {
  id: number
  categoryId: number
  categoryNameI18nKey: string | null
  scopeId: string
  scopeType: RecruitmentScopeType
  title: string
  description: string | null
  participationType: RecruitmentParticipationType
  startAt: string
  endAt: string
  applicationDeadline: string
  capacity: number
  confirmedCount: number
  status: RecruitmentListingStatus
  visibility: RecruitmentVisibility
  location: string | null
  imageUrl: string | null
  paymentEnabled: boolean
  price: number | null
  /** F22.1 市 謝礼決済: 受領主体種別。決済無効札は null。 */
  payeeKind: RecruitmentPayeeKind | null
  /** F22.1 市 謝礼決済: payeeKind=USER の受領者ユーザーID。それ以外は null。 */
  payeeUserId: number | null
  createdAt: string
}

export interface SetDistributionTargetsRequest {
  targetTypes: RecruitmentDistributionTargetType[]
}

// ===========================================
// Request (Frontend → Backend)
// ===========================================

export interface CreateRecruitmentListingRequest {
  categoryId: number
  subcategoryId?: number | null
  title: string
  description?: string | null
  participationType: RecruitmentParticipationType
  startAt: string
  endAt: string
  applicationDeadline: string
  autoCancelAt: string
  capacity: number
  minCapacity: number
  paymentEnabled: boolean
  price?: number | null
  visibility: RecruitmentVisibility
  location?: string | null
  reservationLineId?: number | null
  imageUrl?: string | null
  cancellationPolicyId?: number | null
  /** F22.1 市（Market）— 都道府県コード（任意） */
  prefectureCode?: string | null
  /** F22.1 市（Market）— 市区町村コード（任意・prefectureCodeと整合必須） */
  cityCode?: string | null
  /**
   * F22.1 市（Market）Phase2 D — 複数地域募集（N:N）。
   * 指定時は BE が中間表へ全置換する。代表（先頭）は prefectureCode/cityCode に同期される。
   */
  regions?: import('~/types/market').RegionInput[]
  /** F22.1 市（Market）— フレンド宛先（visibility=FRIEND_TEAMS_ONLY のとき1件以上必須） */
  friendTargets?: import('~/types/market').FriendTargetInput[]
  /** PERSONAL + SELECTED_SCOPES の公開先。本人が現在所属するスコープのみ指定可能。 */
  audienceScopes?: import('~/types/market').MarketAudienceScope[]
  /**
   * F22.1 市 謝礼決済: 受領主体種別（USER/TEAM/ORG）。
   * paymentEnabled=true のとき必須（未指定は BE が PAYMENT_C011 を返す）。
   * USER は札主 scope の所属メンバーが受領（payeeUserId 必須）。
   * TEAM/ORG は札主自身の scope が受領（payeeUserId 不要）。
   */
  payeeKind?: RecruitmentPayeeKind | null
  /**
   * F22.1 市 謝礼決済: payeeKind=USER の受領者ユーザーID（users.id）。
   * payeeKind=USER のとき必須（未指定は BE が PAYMENT_C012 を返す）。
   * payeeKind=TEAM/ORG のときは null を送る（BE が強制 null 化）。
   */
  payeeUserId?: number | null
}

export interface UpdateRecruitmentListingRequest {
  title?: string
  description?: string | null
  subcategoryId?: number | null
  startAt?: string
  endAt?: string
  applicationDeadline?: string
  autoCancelAt?: string
  capacity?: number
  minCapacity?: number
  paymentEnabled?: boolean
  price?: number | null
  visibility?: RecruitmentVisibility
  location?: string | null
  reservationLineId?: number | null
  imageUrl?: string | null
  cancellationPolicyId?: number | null
  audienceScopes?: import('~/types/market').MarketAudienceScope[]
  /** F22.1 市 謝礼決済: 受領主体種別（編集時に変更可）。null は変更なし。 */
  payeeKind?: RecruitmentPayeeKind | null
  /** F22.1 市 謝礼決済: payeeKind=USER の受領者ユーザーID（編集時に変更可）。null は変更なし。 */
  payeeUserId?: number | null
}

export interface CancelRecruitmentListingRequest {
  reason?: string
}

export interface CreateRecruitmentSubcategoryRequest {
  categoryId: number
  name: string
  displayOrder?: number
}

export interface ApplyToRecruitmentRequest {
  participantType: RecruitmentParticipantType
  teamId?: number | null
  note?: string | null
}

export interface CancelMyApplicationRequest {
  acknowledgedFee: boolean
  feeAmountAtRequest?: number | null
}

export interface CancellationPolicyTierRequest {
  tierOrder: number
  appliesAtOrBeforeHours: number
  feeType: CancellationFeeType
  feeValue: number
}

export interface CreateCancellationPolicyRequest {
  policyName?: string
  freeUntilHoursBefore: number
  isTemplatePolicy: boolean
  tiers?: CancellationPolicyTierRequest[]
}

export interface UpdateCancellationPolicyRequest {
  policyName?: string
  freeUntilHoursBefore?: number
  tiers?: CancellationPolicyTierRequest[]
}

// ===========================================
// 全体検索 (§Phase4)
// ===========================================

export interface RecruitmentSearchParams {
  categoryId?: number
  subcategoryId?: number
  startFrom?: string
  startTo?: string
  participationType?: string
  keyword?: string
  location?: string
  page?: number
  size?: number
}

// ===========================================
// Phase 5b: NO_SHOW・ペナルティ
// ===========================================

export interface RecruitmentNoShowRecordResponse {
  id: number
  participantId: number
  listingId: number
  userId: number | null
  reason: string | null
  confirmed: boolean
  recordedAt: string | null
  disputeDeadlineAt: string | null
  recordedBy: number | null
  disputed: boolean
  disputeReason: string | null
  disputeResolution: string | null
  createdAt: string
}

export interface RecruitmentPenaltySettingResponse {
  id: number
  scopeType: RecruitmentScopeType
  scopeId: string
  isEnabled: boolean
  thresholdCount: number
  thresholdPeriodDays: number
  penaltyDurationDays: number
  applyScope: string
  autoNoShowDetection: boolean
  disputeAllowedDays: number
  createdAt: string
  updatedAt: string
}

export interface RecruitmentUserPenaltyResponse {
  id: number
  userId: number
  scopeType: RecruitmentScopeType
  scopeId: string
  penaltyType: string
  startedAt: string
  expiresAt: string | null
  liftedAt: string | null
  liftReason: string | null
  active: boolean
  createdAt: string
}

export interface DisputeNoShowRequest {
  reason: string
}

export interface ResolveDisputeRequest {
  resolution: 'REVOKED' | 'UPHELD'
  adminNote?: string
}

export interface UpsertPenaltySettingRequest {
  isEnabled?: boolean
  thresholdCount?: number
  thresholdPeriodDays?: number
  penaltyDurationDays?: number
  applyScope?: string
  autoNoShowDetection?: boolean
  disputeAllowedDays?: number
}

// F03.11.1 キャンセル料の免除

export type CancellationPaymentStatus =
  | 'NOT_REQUIRED'
  | 'PENDING'
  | 'PAID'
  | 'WAIVED'
  | 'FAILED'
  | 'UNCOLLECTIBLE'

export interface RecruitmentCancellationRecordSummary {
  id: number
  listingId: number
  listingTitle: string
  /**
   * 参加者 ID。DB 上 nullable（参加者行が消えると ON DELETE SET NULL で NULL になる）ため
   * null を取りうる。必須の number と宣言すると型の嘘になり、画面が null を弾かなくなる。
   */
  participantId: number | null
  /** 対象ユーザー ID。participantId と同じ理由で null を取りうる。 */
  userId: number | null
  feeAmount: number
  paymentStatus: CancellationPaymentStatus
  cancelledAt: string
  hoursBeforeStart: number
}

/** キャンセル料記録一覧のレスポンス（キーセットページング）。 */
export interface RecruitmentCancellationRecordSlice {
  data: RecruitmentCancellationRecordSummary[]
  meta: {
    /** 続きを取るためのカーソル。続きが無ければ null。 */
    nextCursor: string | null
    hasNext: boolean
    limit: number
  }
}

export interface WaiveCancellationFeeRequest {
  reason: string
}
