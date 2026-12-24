/**
 * F08.7 シフト予算管理 — 型定義（Phase 10-γ）。
 *
 * 設計書 docs/features/F08.7_shift_budget_integration.md (v1.3) §6.2 に準拠。
 * バックエンド DTO の JSON 形状と完全一致させる（snake_case を維持）。
 */
import type { components, operations } from '~/types/generated'

// ===== 共通 =====

/** 平均時給算出モード */
export type ShiftBudgetRateMode = 'MEMBER_AVG' | 'POSITION_AVG' | 'EXPLICIT'

/** 消化サマリのステータス（4 段階） */
export type ConsumptionStatus = 'OK' | 'WARN' | 'EXCEEDED' | 'SEVERE_EXCEEDED'

/** 失敗イベントのステータス */
export type FailedEventStatus = 'PENDING' | 'RETRYING' | 'SUCCEEDED' | 'EXHAUSTED' | 'MANUAL_RESOLVED'

// ===== 逆算 API（§6.2.2 / Phase 9-α） =====

/**
 * POSITION_AVG モードのポジション別必要人数指定。
 */
export interface PositionRequiredCount {
  position_id: number
  required_count: number
}

/**
 * シフト予算逆算リクエスト。
 */
export interface RequiredSlotsRequest {
  team_id?: number | null
  budget_amount: number
  slot_hours: number
  rate_mode: ShiftBudgetRateMode
  avg_hourly_rate?: number | null
  position_required_counts?: PositionRequiredCount[]
}

/**
 * POSITION_AVG モードのポジション別寄与度内訳。
 */
export interface PositionBreakdown {
  position_id: number
  avg_rate: number | null
  member_count: number
  required_count: number
}

/**
 * シフト予算逆算レスポンス。
 */
export interface RequiredSlotsResponse {
  budget_amount: number
  avg_hourly_rate: number
  slot_hours: number
  required_slots: number
  calculation: string
  warnings: string[]
  position_breakdown?: PositionBreakdown[] | null
}

// ===== 予算割当 CRUD（§6.2.1 / Phase 9-β） =====

/**
 * シフト予算割当 作成リクエスト。
 */
export interface AllocationCreateRequest {
  team_id?: number | null
  project_id?: number | null
  fiscal_year_id: number
  budget_category_id: number
  period_start: string
  period_end: string
  allocated_amount: number
  currency?: string | null
  note?: string | null
}

/**
 * シフト予算割当 更新リクエスト。
 */
export interface AllocationUpdateRequest {
  allocated_amount: number
  note?: string | null
  version: number
}

/**
 * シフト予算割当 レスポンス。
 */
export interface AllocationResponse {
  id: number
  organization_id: number
  team_id: number | null
  project_id: number | null
  fiscal_year_id: number
  budget_category_id: number
  period_start: string
  period_end: string
  allocated_amount: number | null
  consumed_amount: number | null
  /** 確定額 = 生存 CONFIRMED 消化の合計（割当削除の可否判定と同じ定義。CMP-260910-1558） */
  confirmed_amount: number | null
  /** 月次締め後の訂正による確定額の増減（訂正が無ければ 0）。consumed / confirmed は訂正後の値。 */
  correction_delta_total?: number
  /** 生存 CONFIRMED 消化の件数。1 件以上なら割当は削除できない（CMP-260910-1558） */
  confirmed_consumption_count?: number | null
  currency: string
  note: string | null
  created_by: number | null
  version: number
  created_at: string
  updated_at: string
}

/**
 * シフト予算割当 一覧レスポンス。
 */
export interface AllocationListResponse {
  items: AllocationResponse[]
  page: number
  size: number
  total: number
}

/** 作成モーダル用の候補取得 API。 */
type AllocationOptionsQuery = operations['options']['parameters']['query']
export type AllocationOptionKind = AllocationOptionsQuery['kind']
export type AllocationProjectScope = NonNullable<AllocationOptionsQuery['projectScope']>
export type AllocationOptionStatus = NonNullable<AllocationOptionsQuery['status']>
export type AllocationOption = components['schemas']['ShiftBudgetAllocationOptionItem']
export type AllocationOptionsResponse = components['schemas']['ShiftBudgetAllocationOptionsResponse']

// ===== 確定済み消化の一覧・解除（CMP-260910-1558） =====

/** 確定済み消化 1 件（BUDGET_ADMIN のみ取得可）。 */
export type ConfirmedConsumptionItem =
  Omit<components['schemas']['ConfirmedConsumptionItem'], 'close_period_key'> & {
    /** どの締め期間のものか（YYYY-MM）。特定できない旧明細は null（生成型には null が付かないため広げる）。 */
    close_period_key?: string | null
  }
/** 割当の確定済み消化の一覧と、確定合計・会計計上額・解除可否。 */
export type ConfirmedConsumptionListResponse =
  Omit<components['schemas']['ConfirmedConsumptionListResponse'], 'items'> & { items?: ConfirmedConsumptionItem[] }
/** 確定済み消化の解除リクエスト（理由必須）。 */
export type ConfirmedConsumptionReleaseRequest = components['schemas']['ConfirmedConsumptionReleaseRequest']
/** 確定済み消化の解除結果。 */
export type ConfirmedConsumptionReleaseResponse = components['schemas']['ConfirmedConsumptionReleaseResponse']

// ===== 消化サマリ（§6.2.3） =====

/**
 * 保存済みの記録時給ごとの消化内訳。
 */
export interface HourlyRateConsumption {
  /** 消化記録に保存された通貨（割当の通貨ではない） */
  currency: string
  hourly_rate_snapshot: number
  hours: number
  amount: number
  /** 同じ時給の、締め後に追加した有効な明細の件数・金額（hours / amount に含まれる）。 */
  added_count?: number
  added_amount?: number
}

/** 利用者1名の勤務日・通貨別の消化内訳。 */
export interface WorkDateConsumption {
  work_date: string
  currency: string
  hours: number
  amount: number
}

/** 利用者別の消化内訳。予算管理者（BUDGET_ADMIN）への応答にだけ入る。 */
export interface UserConsumption {
  user_id: number
  /** 内訳の通貨。内訳に複数の通貨が混在するときは null（異なる通貨の和に通貨を付けない） */
  currency: string | null
  amount: number
  hours: number
  work_date_breakdown?: WorkDateConsumption[]
  /** 記録時給別の内訳。 */
  rate_breakdown?: HourlyRateConsumption[]
  /** 締め後に追加した有効な明細の件数・金額（amount に含まれる）。 */
  added_count?: number
  added_amount?: number
}

/**
 * 警告レスポンス。
 */
export interface AlertResponse {
  id: number
  allocation_id: number
  threshold_percent: number
  triggered_at: string
  consumed_amount_at_trigger: number
  workflow_request_id: number | null
  acknowledged_at: string | null
  acknowledged_by: number | null
}

/**
 * 消化サマリレスポンス。
 */
export interface ConsumptionSummaryResponse {
  allocation_id: number
  allocated_amount: number | null
  consumed_amount: number | null
  confirmed_amount: number | null
  correction_delta_total?: number
  planned_amount: number | null
  remaining_amount: number | null
  consumption_rate: number | null
  status: ConsumptionStatus
  flags: string[]
  alerts?: AlertResponse[]
  /** 予算管理者でない閲覧者には空配列（flags に BY_USER_HIDDEN が付く）。 */
  by_user: UserConsumption[]
}

// ===== TODO 紐付（§6.2.4 / Phase 9-γ） =====

export interface TodoBudgetLinkCreateRequest {
  project_id?: number | null
  todo_id?: number | null
  allocation_id: number
  link_amount?: number | null
  link_percentage?: number | null
  currency?: string | null
}

export interface TodoBudgetLinkResponse {
  id: number
  project_id: number | null
  todo_id: number | null
  allocation_id: number
  link_amount: number | null
  link_percentage: number | null
  currency: string
  created_by: number | null
  created_at: string
  updated_at: string
}

// ===== 警告承認（§6.2.5 / Phase 9-δ 第2段） =====

export interface AlertAcknowledgeRequest {
  comment?: string | null
  /** true なら確認済みの警告でも確認者・時刻を上書きする（未指定・false は確認済みで 409）。 */
  overwrite?: boolean
}

// ===== 月次締め（§6.1 #11 / Phase 9-δ 第2段 + 10-β 拡張） =====

export interface MonthlyCloseRequest {
  organization_id: number
  /** YYYY-MM 形式 */
  year_month: string
  /** 確認ダイアログが表示した期間の開始日（YYYY-MM-DD）。BE が確定する境界と照合し、食い違えば 409 SHIFT_BUDGET_040 */
  expected_period_start: string
  /** 確認ダイアログが表示した期間の終了日（YYYY-MM-DD） */
  expected_period_end: string
}

export interface MonthlyCloseResponse {
  organization_id?: number | null
  year_month: string
  closed_allocations: number
  already_closed_allocations: number
  /** 失敗（Post 失敗・ABORTED・例外）した割当×期間の件数。1件以上なら未締めの割当が残る */
  failed_allocations: number
  closed_consumptions: number
  processed_organization_ids: number[]
  failed_organization_ids: number[]
  already_closed_organization_ids: number[]
}

// ===== 締め日・締め期間（CMP-260909-2152 PR-α。BE 由来の生成型を参照する） =====
// 生成型（openapi-typescript）は springdoc が required を出さず全項目 optional になるため、
// BE が常に値を返す応答は Required で必須化する。リクエストの closing_day は BE が
// JsonNode（整数／文字列を自前検証）で受けるため、生成型では Record<string, never> となる。
// 画面は整数のみ送るので number に上書きする。

type ApiSchemas = components['schemas']

/** 締め日の変更履歴 1 件。closing_day は 1〜28、0 は末日。 */
export type ClosingSettingChange = Required<ApiSchemas['Change']>

/** GET /closing-settings の応答。 */
export type ClosingSettingsResponse = Required<Omit<ApiSchemas['ClosingSettingResponse'], 'changes'>> & {
  changes: ClosingSettingChange[]
}

/** POST /closing-settings/changes のリクエスト（組織は X-Organization-Id で渡す）。 */
export type ClosingSettingChangeRequest = Required<Omit<ApiSchemas['ClosingDayChangeRequest'], 'closing_day'>> & {
  closing_day: number
}

/** 締め期間 1 件。period_key は締め日が属する月（YYYY-MM）。 */
export type ClosePeriodResponse = Required<ApiSchemas['ClosePeriodItem']>

export interface ClosePeriodListResponse {
  items: ClosePeriodResponse[]
}

/** 割当の締め期間 1 件。組織の一覧の項目に、この割当で締め済みか（closed）を足した形（CMP-260909-2152）。 */
export type AllocationClosePeriodResponse = Required<ApiSchemas['AllocationClosePeriodItem']>

export interface AllocationClosePeriodListResponse {
  items: AllocationClosePeriodResponse[]
}

// ===== 失敗イベント（Phase 10-β） =====

export interface FailedEventResponse {
  id: number
  organization_id: number
  event_type: string
  source_id: number | null
  error_message: string | null
  retry_count: number
  last_retried_at: string | null
  status: FailedEventStatus
  created_at: string
  updated_at: string
}

// ===== 月次締め後の訂正（CMP-260909-2152） =====

/** 締め後に未計上の勤務（ワンクリック追加の候補）。 */
export interface UncountedShift {
  slot_id: number
  shift_id: number
  user_id: number
  work_date: string
  /** 時間の初期値。BUDGET_ADMIN の閲覧者にだけ返る（BUDGET_VIEW のみは null／項目なし）。 */
  hours?: number | null
  /** 勤務日に有効な時給。未設定は null（追加ボタンを無効にする）。BUDGET_ADMIN の閲覧者にだけ返る。 */
  hourly_rate?: number | null
  /** 締め後追加（ADD）できるか。BUDGET_VIEW のみの閲覧者には常に偽。 */
  add_available?: boolean
  /** 追加できない理由コード（HOURLY_RATE_MISSING / PLANNED_EXISTS）。 */
  unavailable_reason?: string | null
}

export interface UncountedShiftsResponse {
  items: UncountedShift[]
  /** 追加（ADD）を送るときの expected_revision。 */
  revision?: number
}

/** 締め後訂正の登録リクエスト（画面からは ADD のみ送る）。 */
export interface MonthlyCloseCorrectionRequest {
  command_id: string
  expected_revision: number
  kind: 'ADD' | 'MODIFY' | 'CANCEL'
  line_kind?: 'ORIGINAL' | 'ADDED'
  consumption_id?: number | null
  added_line_id?: string | null
  user_id?: number | null
  work_date?: string | null
  slot_id?: number | null
  shift_id?: number | null
  hours?: number | null
  hourly_rate?: number | null
  content?: string | null
  reason: string
}

/** 締め後訂正の登録結果（訂正行）。 */
export interface MonthlyCloseCorrectionResponse {
  id: string
  revision: number
  kind: 'ADD' | 'MODIFY' | 'CANCEL' | 'REVERSAL'
  line_kind: 'ORIGINAL' | 'ADDED'
  posted_delta: number | null
  after_amount: number
}

/** 訂正の取消（REVERSAL）の登録リクエスト。 */
export interface MonthlyCloseReversalRequest {
  command_id: string
  expected_revision: number
  reason: string
}
