/**
 * CMP-260909-2152 締め後訂正の画面で使う、画面から切り離した判定（試練段階の骨格）。
 * 中身は出陣で実装する。仕様は shiftBudgetCorrection.spec.ts。
 */

export type CorrectionLineKind = 'ORIGINAL' | 'ADDED'
export type CorrectionKind = 'ADD' | 'MODIFY' | 'CANCEL' | 'REVERSAL'
export type LineStatus = 'ABSENT' | 'CONFIRMED' | 'CANCELLED'

/** GET .../corrections の close。 */
export interface CorrectionClose {
  original_amount: number
  original_line_count: number
  closed_at: string
  close_actor_kind: string
  close_actor_user_id: number | null
  revision: number
  posted_total: number
  added_count: number
  added_amount: number
  correction_delta_total: number
}

/** 訂正行。BUDGET_VIEW のみの閲覧者には時間・時給・金額・exact_delta が null。 */
export interface CorrectionRow {
  id: string
  revision: number
  kind: CorrectionKind
  line_kind: CorrectionLineKind
  consumption_id: number | null
  added_line_id: string | null
  reverses_correction_id: string | null
  user_id: number
  work_date: string
  slot_id: number | null
  shift_id: number | null
  before_hours: number | null
  before_hourly_rate: number | null
  before_amount: number | null
  before_line_status: LineStatus
  after_hours: number | null
  after_hourly_rate: number | null
  after_amount: number | null
  after_line_status: LineStatus
  exact_delta: number | null
  posted_delta: number
  content: string | null
  reason: string
  actor_user_id: number
  created_at: string
  budget_transaction_id: number | null
}

export interface CorrectionHistoryPage {
  close: CorrectionClose
  items: CorrectionRow[]
  page: number
  size: number
  total: number
}

/** 確定済み消化の明細（work_date・close_period_key は BE が追加する項目）。 */
export interface OriginalLineSource {
  id: number
  user_id: number
  hours: number
  hourly_rate_snapshot: number
  amount: number
  currency: string
  work_date: string
  close_period_key: string | null
}

/** 画面に並べる明細の現在値。 */
export interface CorrectionLine {
  /** `original-{consumptionId}` または `added-{addedLineId}` */
  key: string
  lineKind: CorrectionLineKind
  consumptionId: number | null
  addedLineId: string | null
  userId: number
  workDate: string
  hours: number
  hourlyRate: number
  amount: number
  status: 'CONFIRMED' | 'CANCELLED'
  /** どの締め期間のものか特定できない（操作不可）。 */
  periodUnknown: boolean
  /** この明細の最新の訂正（「この訂正を取り消す」の対象）。訂正が無ければ null。 */
  latestCorrectionId: string | null
}

export type ClosePeriodSelection =
  | { kind: 'selected'; periodKey: string }
  | { kind: 'notClosed' }
  | { kind: 'invalid' }

export interface CorrectionInput {
  hours: string
  hourlyRate: string
  reason: string
}

export type CorrectionInputError =
  | 'HOURS_INVALID'
  | 'RATE_INVALID'
  | 'REASON_REQUIRED'
  | 'REASON_TOO_LONG'
  | 'UNCHANGED'

export type CorrectionInputResult =
  | { ok: true; value: { hours: number; hourlyRate: number; reason: string } }
  | { ok: false; errors: CorrectionInputError[] }

export type CorrectionErrorAction = 'refetch' | 'block' | 'reason' | 'notClosed' | 'unknown'

/** 取得の途中で revision・total が揃わず、上限まで取り直しても確定できなかった。 */
export class CorrectionHistoryUnstableError extends Error {}

function notImplemented(): never {
  throw new Error('not implemented')
}

export function buildCorrectionLines(
  _originals: OriginalLineSource[],
  _corrections: CorrectionRow[],
  _periodKey: string,
): CorrectionLine[] {
  return notImplemented()
}

export function selectClosePeriod(
  _periods: { period_key: string; closed: boolean }[],
  _month: string | null | undefined,
): ClosePeriodSelection {
  return notImplemented()
}

export function validateCorrectionInput(
  _input: CorrectionInput,
  _current: { status: 'CONFIRMED' | 'CANCELLED'; hours: number; hourlyRate: number },
): CorrectionInputResult {
  return notImplemented()
}

export async function fetchAllCorrections(
  _fetchPage: (page: number, size: number) => Promise<CorrectionHistoryPage>,
): Promise<{ close: CorrectionClose; items: CorrectionRow[] }> {
  return notImplemented()
}

export function createCorrectionCommandTracker(_generateId: () => string): {
  prepare: <T extends object>(intent: T, revision: number) => T & { command_id: string; expected_revision: number }
  settle: (outcome: 'success' | 'rejected' | 'unknown') => void
} {
  return { prepare: () => notImplemented(), settle: () => notImplemented() }
}

export function classifyCorrectionError(_error: unknown): { action: CorrectionErrorAction; message?: string } {
  return notImplemented()
}
