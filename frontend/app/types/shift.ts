/**
 * F03.5 シフト管理 — フロントエンド型定義
 *
 * v2 対応: 5段階 ShiftPreference / 任意勤務制約 / v1 互換 unavailableCount
 */

import type { components } from '~/types/generated'

// =====================================================
// Enum 型
// =====================================================

/** シフト希望強度 5段階（v2 新規。v1 互換: UNAVAILABLE は STRONG_REST に変換済み） */
export type ShiftPreference =
  | 'PREFERRED'
  | 'AVAILABLE'
  | 'WEAK_REST'
  | 'STRONG_REST'
  | 'ABSOLUTE_REST'

/** シフトスケジュールのライフサイクルステータス */
export type ShiftScheduleStatus = 'DRAFT' | 'COLLECTING' | 'ADJUSTING' | 'PUBLISHED' | 'ARCHIVED'

/** シフト交代リクエストのステータス（v2.1 拡張含む） */
export type SwapRequestStatus =
  | 'PENDING'
  | 'OPEN_CALL'
  | 'CLAIMED'
  | 'ACCEPTED'
  | 'APPROVED'
  | 'REJECTED'
  | 'CANCELLED'

/** ポジション期間タイプ */
export type ShiftPeriodType = 'WEEKLY' | 'MONTHLY' | 'CUSTOM'

// =====================================================
// レスポンス DTO 型
// =====================================================

/**
 * シフトスケジュールレスポンス。
 *
 * BE（`ShiftScheduleResponse`）は Wave 2-C-B（PR #3019）以降、
 * `content` / `period` / `status` / `audit` の 4 グループにネストして返す。
 * ここはその実際の応答形と 1:1 で対応させること（フラットに書き直すと
 * 型検査が通るまま画面が空欄になる）。
 */
export interface ShiftScheduleResponse {
  id: number
  teamId: number
  /** 版を返さない旧応答は、自動割当確定には利用できない。 */
  version?: number
  content: {
    title: string
    periodType: ShiftPeriodType | null
    note: string | null
  }
  period: {
    startDate: string
    endDate: string
    requestDeadline: string | null
  }
  status: {
    status: ShiftScheduleStatus
    publishedAt: string | null
    publishedBy: number | null
  }
  audit: {
    createdBy: number | null
    createdAt: string
    updatedAt: string
  }
}

/** アーカイブ／アーカイブ解除の影響件数の照会対象（生成型）。 */
export type ShiftStatusImpactAction = NonNullable<components['schemas']['ShiftStatusImpactResponse']['action']>

/** アーカイブ／アーカイブ解除の影響件数（生成型。ToDo の取消・再開件数の見込み値）。 */
export type ShiftStatusImpactResponse = components['schemas']['ShiftStatusImpactResponse']

/** 手動の未提出者リマインド送信結果。 */
export interface ManualRemindResponse {
  scheduleId: number
  remindedCount: number
  remindedUserIds: number[]
}

/** シフトポジションレスポンス */
export interface ShiftPositionResponse {
  id: number
  teamId: number
  name: string
  color: string | null
  displayOrder: number
  isActive: boolean
  createdAt: string
}

/**
 * シフト枠レスポンス。
 *
 * BE（`ShiftSlotResponse`）は Wave 2-C-B（PR #3019）以降、
 * 日時を `time`、ポジションを `position` にネストして返す。
 * `assignedUserIds` / `assignmentMasked` / `note` はトップレベルのまま。
 */
export interface ShiftSlotResponse {
  version: number
  /** 割当更新の警告。参照応答では未判定。 */
  warnings?: { code: string; conflictingSlotIds: number[] }[] | null
  id: number
  scheduleId: number
  time: {
    slotDate: string
    startTime: string
    endTime: string
    /** 翌日終了（日跨ぎ）か。BE は明示フラグで返す（`endTime < startTime` から推測しないこと） */
    endsNextDay: boolean
  }
  position: {
    positionId: number | null
    positionName: string | null
    requiredCount: number
  }
  assignedUserIds: number[]
  /**
   * 割当内容をサーバー側で伏せたか（CMP-260826-2127 / AC-4）。
   *
   * 非管理者が COLLECTING / ADJUSTING のシフト表の枠を取得したときだけ true になり、
   * そのとき assignedUserIds は必ず空配列になる。
   * 「本当に誰も割り当たっていない枠」と区別するために使う（人数バッジの出し分け）。
   * 表示の判定に schedule.status を使ってはならない（BE と規則が二重化するため）。
   */
  assignmentMasked: boolean
  note: string | null
}

/** シフト希望レスポンス */
export interface ShiftRequestResponse {
  id: number
  scheduleId: number
  userId: number
  slotId: number | null
  slotDate: string
  preference: ShiftPreference
  note: string | null
  submittedAt: string
  /**
   * 誰が入力したか（CMP-261204-2259）。`ADMIN` はシフト管理者が入力・変更した希望（「管理者入力」）。
   * 本人が更新し直すと `SELF` に戻る。
   */
  inputSource?: ShiftRequestInputSource
  /** 最後に管理者入力したシフト管理者のユーザー ID（`SELF` のときは null） */
  adminInputBy?: number | null
  /** 最後に管理者入力した日時（`SELF` のときは null） */
  adminInputAt?: string | null
  /** 親シフト表が削除済みでも、本人の提出履歴として返された行。 */
  scheduleDeleted?: boolean
}

/** シフト希望の入力者の区分（CMP-261204-2259） */
export type ShiftRequestInputSource = 'SELF' | 'ADMIN'

/** シフト管理者がメンバーの希望を新規入力するリクエスト（CMP-261204-2259） */
export interface AdminShiftRequestInputRequest {
  scheduleId: number
  /** 希望を入力する対象メンバー */
  userId: number
  /** 枠 ID（日単位の希望は省略） */
  slotId?: number
  slotDate: string
  preference: ShiftPreference
  note?: string
}

/**
 * シフト希望提出サマリーレスポンス（v2 対応）
 *
 * v1 互換フィールド: `unavailableCount` = `strongRestCount + absoluteRestCount`
 */
export interface ShiftRequestSummaryResponse {
  scheduleId: number
  totalMembers: number
  submittedCount: number
  pendingCount: number
  /** v2 新規: PREFERRED 希望の件数 */
  preferredCount: number
  /** v2 新規: AVAILABLE 希望の件数 */
  availableCount: number
  /** v2 新規: WEAK_REST 希望の件数 */
  weakRestCount: number
  /** v2 新規: STRONG_REST 希望の件数 */
  strongRestCount: number
  /** v2 新規: ABSOLUTE_REST 希望の件数 */
  absoluteRestCount: number
  /** v1 互換: strongRestCount + absoluteRestCount の合計 */
  unavailableCount: number
  /** シフト管理者が入力した希望の件数（上の5段階の件数に含まれる内訳。CMP-261204-2259） */
  adminInputCount?: number
}

/** シフト交代リクエストレスポンス */
export interface SwapRequestResponse {
  id: number
  slotId: number
  requesterId: number
  requesterName?: string | null
  accepterId: number | null
  accepterName?: string | null
  slotDate?: string | null
  startTime?: string | null
  endTime?: string | null
  endsNextDay?: boolean | null
  status: SwapRequestStatus
  reason: string | null
  adminNote: string | null
  resolvedBy: number | null
  resolvedAt: string | null
  createdAt: string
  /** v2.1: 手挙げしたユーザー ID */
  claimedBy?: number | null
  /**
   * v2.2: 送信先モード（'SPECIFIC' | 'OPEN_CALL'）
   * 部隊Aが実装した SwapRequest 拡張に対応
   */
  recipientMode?: 'SPECIFIC' | 'OPEN_CALL'
  /** v2.2: 交代候補者として指定されたユーザー ID リスト */
  targetUserIds?: number[]
  /** v2.2: 手挙げした日時 */
  claimedAt?: string | null
}

/**
 * 確定シフト枠レスポンス
 *
 * `GET /api/v1/shifts/my/confirmed-slots` のレスポンス型。
 * 部隊A が実装したマイシフトページ刷新 API に対応（F03.5 Phase 3）。
 */
export interface MyConfirmedSlotResponse {
  /** シフト枠 ID */
  slotId: number
  /** シフト日（YYYY-MM-DD） */
  slotDate: string
  /** 開始時刻（HH:mm:ss） */
  startTime: string
  /** 終了時刻（HH:mm:ss） */
  endTime: string
  /** チーム ID */
  teamId: number
  /** チーム名 */
  teamName: string
  /** スケジュール ID */
  scheduleId: number
  /** スケジュール名 */
  scheduleName: string
  /** ポジション名（未設定の場合は null） */
  positionName: string | null
}

/** デフォルト勤務可能時間レスポンス */
export interface AvailabilityDefaultResponse {
  id: number
  userId: number
  teamId: number
  dayOfWeek: number
  startTime: string | null
  endTime: string | null
  preference: ShiftPreference
  note: string | null
}

/** 時給設定レスポンス */
export interface ShiftHourlyRateResponse {
  id: number
  userId: number
  teamId: number
  hourlyRate: string
  effectiveFrom: string
  createdAt: string
}

/**
 * メンバー勤務制約レスポンス（v2 新規）
 *
 * `userId` が null の場合はチームデフォルト（全メンバー適用）を示す。
 */
export interface MemberWorkConstraintResponse {
  id: number
  teamId: number
  /** null = チームデフォルト */
  userId: number | null
  maxMonthlyHours: string | null
  maxMonthlyDays: number | null
  maxConsecutiveDays: number | null
  maxNightShiftsPerMonth: number | null
  minRestHoursBetweenShifts: string | null
  note: string | null
}

// =====================================================
// リクエスト DTO 型
// =====================================================

/** シフトスケジュール作成リクエスト */
export interface CreateShiftScheduleRequest {
  title: string
  periodType?: ShiftPeriodType
  startDate: string
  endDate: string
  requestDeadline?: string
  note?: string
  copyFromScheduleId?: number
}

/** シフトスケジュール更新リクエスト */
export interface UpdateShiftScheduleRequest {
  title?: string
  periodType?: ShiftPeriodType
  startDate?: string
  endDate?: string
  requestDeadline?: string
  note?: string
}

/** シフト枠作成リクエスト */
export interface CreateShiftSlotRequest {
  slotDate: string
  startTime: string
  endTime: string
  positionId?: number
  requiredCount?: number
  note?: string
  /** 翌日終了（日跨ぎ）。省略時は false。日跨ぎは必ずこのフラグで明示する */
  endsNextDay?: boolean
}

/** シフト枠一括作成リクエスト */
export interface BulkCreateShiftSlotRequest {
  slots: CreateShiftSlotRequest[]
}

/** シフト枠更新リクエスト */
export interface UpdateShiftSlotRequest {
  slotDate?: string
  startTime?: string
  endTime?: string
  positionId?: number
  requiredCount?: number
  assignedUserIds?: number[]
  note?: string
  /** 翌日終了（日跨ぎ）。未指定は現値維持（部分更新） */
  endsNextDay?: boolean
  /** 日付変更時に提出済みの枠指定希望も移動することを確認済みか。未指定は未確認。 */
  moveRequestsConfirmed?: boolean
}

/** シフト希望提出リクエスト */
export interface CreateShiftRequestRequest {
  scheduleId: number
  slotId?: number
  slotDate: string
  preference: ShiftPreference
  note?: string
}

/** シフト希望更新リクエスト */
export interface UpdateShiftRequestRequest {
  preference: ShiftPreference
  note?: string
}

/** シフト交代リクエスト作成 */
export interface CreateSwapRequestRequest {
  slotId: number
  reason?: string
  /**
   * v2.2: オープンコールフラグ。true の場合、全メンバーに公開募集する。
   * false または未指定の場合は `targetUserIds` を優先する。
   */
  openCall?: boolean
  /**
   * v2.2: 交代候補者として指定するユーザー ID リスト。
   * `openCall` が false のとき有効（SPECIFIC モード）。
   */
  targetUserIds?: number[]
}

/** シフト交代リクエスト承認・却下 */
export interface ResolveSwapRequestRequest {
  /**
   * 承認・却下の指示。BE（`ShiftSwapService#resolveSwapRequest`）は
   * **大文字**の `APPROVE` / `REJECT` と文字列比較する。小文字を送ると必ず失敗する。
   */
  action: 'APPROVE' | 'REJECT'
  adminNote?: string
}

/** ポジション作成リクエスト */
export interface CreatePositionRequest {
  name: string
  displayOrder?: number
}

/** ポジション更新リクエスト */
export interface UpdatePositionRequest {
  name?: string
  displayOrder?: number
  isActive?: boolean
}

/** デフォルト勤務可能時間設定リクエスト */
export interface AvailabilityDefaultRequest {
  dayOfWeek: number
  startTime: string
  endTime: string
  preference: ShiftPreference
  note?: string
}

/** デフォルト勤務可能時間一括設定リクエスト */
export interface BulkAvailabilityDefaultRequest {
  availabilities: AvailabilityDefaultRequest[]
}

/** 時給設定作成リクエスト */
export interface CreateHourlyRateRequest {
  userId: number
  hourlyRate: number
  effectiveFrom: string
}

/**
 * メンバー勤務制約作成・更新リクエスト（v2 新規）
 *
 * 全項目 NULL 可能（オプトイン方式）。ただし全項目 null は 400 エラー。
 */
export interface MemberWorkConstraintRequest {
  maxMonthlyHours?: number
  maxMonthlyDays?: number
  maxConsecutiveDays?: number
  maxNightShiftsPerMonth?: number
  minRestHoursBetweenShifts?: number
  note?: string
}

// 自動割当
export type AssignmentStrategyType = 'MANUAL' | 'GREEDY_V1' | 'CSP_V1'
export type ShiftAssignmentStatus = 'PROPOSED' | 'CONFIRMED' | 'REVOKED'
export type ShiftAssignmentRunStatus = 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CONFIRMED' | 'REVOKED'

export interface AssignmentParameters {
  preferenceWeight?: number
  fairnessWeight?: number
  consecutivePenaltyWeight?: number
  respectWorkConstraints?: boolean
  overwriteExisting?: boolean
}

export interface AssignmentWarning {
  code: string
  message: string
  slotId?: number
  userId?: number
}

export interface ProposedAssignment {
  id: number
  slotId: number
  userId: number
  status: ShiftAssignmentStatus
  score?: number
  note?: string
}

export interface AssignmentRun {
  id: number
  scheduleId: number
  strategy: AssignmentStrategyType
  status: ShiftAssignmentRunStatus
  triggeredBy: number
  slotsTotal: number
  slotsFilled: number
  warnings?: AssignmentWarning[]
  parameters?: AssignmentParameters
  errorMessage?: string
  visualReviewConfirmedBy?: number
  visualReviewConfirmedAt?: string
  visualReviewNote?: string
  startedAt: string
  completedAt?: string
  assignments?: ProposedAssignment[]
}

// 勤務制約
export interface WorkConstraint {
  id?: number
  teamId: number
  userId?: number
  maxMonthlyHours?: number
  maxMonthlyDays?: number
  maxConsecutiveDays?: number
  maxNightShiftsPerMonth?: number
  minRestHoursBetweenShifts?: number
  note?: string
}

// 変更依頼
export type ChangeRequestType = 'PRE_CONFIRM_EDIT' | 'INDIVIDUAL_SWAP' | 'OPEN_CALL'
export type ChangeRequestStatus = 'OPEN' | 'ACCEPTED' | 'REJECTED' | 'WITHDRAWN' | 'EXPIRED'

/**
 * シフト変更依頼レスポンス。
 *
 * BE（`ChangeRequestResponse`）は Wave 2-C-B（PR #3019）以降、
 * `requestInfo` / `reviewInfo` / `timing` の 3 グループにネストして返す。
 */
export interface ChangeRequest {
  id: number
  scheduleId: number
  slotId: number | null
  requestInfo: {
    requestType: ChangeRequestType
    reason: string | null
    requestedBy: number
  }
  /**
   * 依頼者の表示名（BE が ChangeRequestResponse のトップレベルに足す契約）。
   * 名前を解決できない（退会者等）ときは null。BE 反映前の応答では未定義。
   */
  requesterName?: string | null
  reviewInfo: {
    status: ChangeRequestStatus
    reviewerId: number | null
    reviewComment: string | null
    reviewedAt: string | null
  }
  timing: {
    expiresAt: string | null
    createdAt: string
  }
  /** 楽観ロック用バージョン（審査時にそのまま送る。BE は不一致を 409 SHIFT_018 にする） */
  version: number
}

/** 審査の結果。conflict の latest は 409 後に再取得した最新の依頼（消えていれば null） */
export type ReviewOutcome =
  | { status: 'ok' }
  | { status: 'conflict'; latest: ChangeRequest | null }
  | { status: 'error' }

export interface CreateChangeRequestPayload {
  scheduleId: number
  slotId?: number
  requestType: ChangeRequestType
  reason?: string
}

export interface ReviewChangeRequestPayload {
  decision: 'ACCEPTED' | 'REJECTED'
  reviewComment?: string
  version: number
}

// オープンコール
// SwapRequestStatus は上部（行28付近）で定義済み（重複削除）

/** 枠間移動リクエスト（POST /shifts/slots/{slotId}/assignments/move。パスの slotId が移動元）。生成型を使う。CMP-261125-2115 */
export type SlotAssignmentMoveRequest = components['schemas']['SlotAssignmentMoveRequest']

/** 枠間移動レスポンス（両枠とも更新後）。 */
export interface SlotAssignmentMoveResponse {
  source: ShiftSlotResponse
  target: ShiftSlotResponse
}

/** 409 SHIFT_042（時間が重なる割当）の details.conflicts の 1 件（生成型。BE は全項目を必ず返すので必須化）。startTime/endTime は秒付きの場合がある。 */
export type ShiftOverlapConflict = Required<components['schemas']['ShiftAssignmentOverlapConflict']>

/**
 * 労働基準法34条の休憩不足の警告（GET /shifts/schedules/{id}/break-warnings。CMP-260909-2155）。
 * 生成型。BE は全項目を必ず返すので必須化する。警告のみで、保存・公開は止めない。
 * workDate は勤務日（始業日。YYYY-MM-DD）、workMinutes は実労働、breakMinutes は同じ勤務日の枠どうしの隙間の合計。
 */
export type ShiftBreakWarning = Required<components['schemas']['ShiftBreakWarningResponse']>
