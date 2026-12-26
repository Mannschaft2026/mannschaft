/**
 * CMP-260909-2152 締め後訂正の画面で使う、画面から切り離した判定（F08.7 §6.8）。
 */
import { parseApiError } from '~/utils/apiError'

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
  posted_delta: number | null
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
  | 'AMOUNT_TOO_LARGE'

export type CorrectionInputResult =
  | { ok: true; value: { hours: number; hourlyRate: number; reason: string } }
  | { ok: false; errors: CorrectionInputError[] }

export type CorrectionErrorAction = 'refetch' | 'block' | 'reason' | 'notClosed' | 'unknown'

/** 取得の途中で revision・total が揃わず、上限まで取り直しても確定できなかった。 */
export class CorrectionHistoryUnstableError extends Error {}

const lineKeyOfRow = (row: CorrectionRow): string =>
  row.line_kind === 'ORIGINAL' ? `original-${row.consumption_id}` : `added-${row.added_line_id}`

/** 訂正行が指す明細のキー（`original-{consumptionId}` / `added-{addedLineId}`）。 */
export function correctionLineKey(row: CorrectionRow): string {
  return lineKeyOfRow(row)
}

/** 明細ごとの最新（revision が最大）の訂正。 */
export function latestCorrectionByLine(corrections: CorrectionRow[]): Map<string, CorrectionRow> {
  const latest = new Map<string, CorrectionRow>()
  for (const row of corrections) {
    const key = lineKeyOfRow(row)
    const held = latest.get(key)
    if (!held || held.revision < row.revision) latest.set(key, row)
  }
  return latest
}

/**
 * 画面に並べる明細。元明細は選んだ締め期間のもの（期間を特定できないものは操作不可の印つき）に最新の訂正の after を重ね、
 * 追加明細は履歴から組み立てる（追加自体を取り消した ABSENT は並べない）。
 */
export function buildCorrectionLines(
  originals: OriginalLineSource[],
  corrections: CorrectionRow[],
  periodKey: string,
): CorrectionLine[] {
  const latest = latestCorrectionByLine(corrections)
  const originalLines: CorrectionLine[] = originals
    .filter(o => o.close_period_key == null || o.close_period_key === periodKey)
    .map((o) => {
      const row = latest.get(`original-${o.id}`)
      return {
        key: `original-${o.id}`,
        lineKind: 'ORIGINAL',
        consumptionId: o.id,
        addedLineId: null,
        userId: o.user_id,
        workDate: o.work_date,
        hours: row?.after_hours ?? o.hours,
        hourlyRate: row?.after_hourly_rate ?? o.hourly_rate_snapshot,
        amount: row?.after_amount ?? o.amount,
        status: row?.after_line_status === 'CANCELLED' ? 'CANCELLED' : 'CONFIRMED',
        periodUnknown: o.close_period_key == null,
        latestCorrectionId: row?.id ?? null,
      }
    })
  const addedLines: CorrectionLine[] = [...latest.values()]
    .filter(row => row.line_kind === 'ADDED' && row.after_line_status !== 'ABSENT')
    .sort((a, b) => a.work_date.localeCompare(b.work_date) || a.user_id - b.user_id)
    .map(row => ({
      key: lineKeyOfRow(row),
      lineKind: 'ADDED',
      consumptionId: null,
      addedLineId: row.added_line_id,
      userId: row.user_id,
      workDate: row.work_date,
      hours: row.after_hours ?? 0,
      hourlyRate: row.after_hourly_rate ?? 0,
      amount: row.after_amount ?? 0,
      status: row.after_line_status === 'CANCELLED' ? 'CANCELLED' : 'CONFIRMED',
      periodUnknown: false,
      latestCorrectionId: row.id,
    }))
  return [...originalLines, ...addedLines]
}

/** month 省略時は締め済みの最新。指定した月は別の月へ振り替えない。 */
export function selectClosePeriod(
  periods: { period_key: string; closed: boolean }[],
  month: string | null | undefined,
): ClosePeriodSelection {
  if (month == null) {
    const latest = periods.filter(p => p.closed).map(p => p.period_key).sort().at(-1)
    return latest ? { kind: 'selected', periodKey: latest } : { kind: 'notClosed' }
  }
  const period = /^\d{4}-(0[1-9]|1[0-2])$/.test(month) ? periods.find(p => p.period_key === month) : undefined
  if (!period) return { kind: 'invalid' }
  return period.closed ? { kind: 'selected', periodKey: period.period_key } : { kind: 'notClosed' }
}

/** 0 以上の10進表記を小数2桁へ四捨五入する（BE と同じ。2進小数の誤差を避けて桁をずらす）。書式不正は null。 */
function roundDecimal2(raw: string): number | null {
  const text = raw.trim()
  if (!/^(\d+(\.\d*)?|\.\d+)$/.test(text)) return null
  return Math.round(Number(`${text}e2`)) / 100
}

const MAX_HOURS = 999.99
const MAX_HOURLY_RATE = 99_999_999.99
export const CORRECTION_REASON_MAX = 500
/** BE の明細金額の上限 9,999,999,999.99（銭単位の整数）。 */
const MAX_LINE_AMOUNT_CENTS = 999_999_999_999

/**
 * 時間×時給が BE の明細金額の上限を超えるか。引数は小数2桁に丸めた後の値。BE と同じく積を小数2桁へ HALF_UP する。
 * 小数の誤差を避けて整数で計算する（積は 1/10000 単位で最大約 1e15 なので、安全な整数の範囲に収まる）。
 */
function lineAmountCents(hours: number, hourlyRate: number): number {
  const product = Math.round(hours * 100) * Math.round(hourlyRate * 100)
  return Math.floor((product + 50) / 100)
}

/** 入力中の時間・時給から登録後の明細金額を出す（丸め・上限は送信時の判定と同じ）。不正な入力は null。 */
export function previewLineAmount(hoursRaw: string, hourlyRateRaw: string): number | null {
  const hours = roundDecimal2(hoursRaw)
  const hourlyRate = roundDecimal2(hourlyRateRaw)
  if (hours === null || hours <= 0 || hours > MAX_HOURS || hourlyRate === null || hourlyRate > MAX_HOURLY_RATE) return null
  const cents = lineAmountCents(hours, hourlyRate)
  return cents > MAX_LINE_AMOUNT_CENTS ? null : cents / 100
}

export function validateCorrectionInput(
  input: CorrectionInput,
  current: { status: 'CONFIRMED' | 'CANCELLED'; hours: number; hourlyRate: number },
): CorrectionInputResult {
  const errors: CorrectionInputError[] = []
  const hours = roundDecimal2(input.hours)
  if (hours === null || hours <= 0 || hours > MAX_HOURS) errors.push('HOURS_INVALID')
  const hourlyRate = roundDecimal2(input.hourlyRate)
  if (hourlyRate === null || hourlyRate > MAX_HOURLY_RATE) errors.push('RATE_INVALID')
  if (errors.length === 0 && lineAmountCents(hours!, hourlyRate!) > MAX_LINE_AMOUNT_CENTS) errors.push('AMOUNT_TOO_LARGE')
  const reason = input.reason.trim()
  if (!reason) errors.push('REASON_REQUIRED')
  else if (reason.length > CORRECTION_REASON_MAX) errors.push('REASON_TOO_LONG')
  // 取り消した明細は同じ値でも「復活」になる
  if (current.status === 'CONFIRMED' && hours === current.hours && hourlyRate === current.hourlyRate) {
    errors.push('UNCHANGED')
  }
  if (errors.length > 0 || hours === null || hourlyRate === null) return { ok: false, errors }
  return { ok: true, value: { hours, hourlyRate, reason } }
}

const HISTORY_PAGE_SIZE = 100
const HISTORY_ATTEMPTS = 3

/** 全ページを取得する。途中で revision・total が変わったら先頭から取り直す（上限 {@link HISTORY_ATTEMPTS} 回）。 */
export async function fetchAllCorrections(
  fetchPage: (page: number, size: number) => Promise<CorrectionHistoryPage>,
): Promise<{ close: CorrectionClose; items: CorrectionRow[] }> {
  for (let attempt = 0; attempt < HISTORY_ATTEMPTS; attempt++) {
    const first = await fetchPage(0, HISTORY_PAGE_SIZE)
    const items = [...first.items]
    let consistent = true
    for (let page = 1; items.length < first.total; page++) {
      const next = await fetchPage(page, HISTORY_PAGE_SIZE)
      if (next.close.revision !== first.close.revision || next.total !== first.total || next.items.length === 0) {
        consistent = false
        break
      }
      items.push(...next.items)
    }
    if (consistent) return { close: first.close, items }
  }
  throw new CorrectionHistoryUnstableError('correction history kept changing')
}

/**
 * command_id の使い回し。結果が分からない要求は、同じ内容なら初回の要求（revision を含む）をそのまま再送する（冪等）。
 * 内容を変えた・成功した・拒否されたあとは新しい command_id と最新の revision を使う。
 * 取り直して revision が進んでいた要求も捨てる（discardStale）。登録済みか競合で拒否されるかのどちらかで、
 * 再送すると BE が保存済みの結果を返し、何も起きないのに成功に見えるため。
 */
export function createCorrectionCommandTracker(generateId: () => string): {
  prepare: <T extends object>(intent: T, revision: number) => T & { command_id: string; expected_revision: number }
  settle: (outcome: 'success' | 'rejected' | 'unknown') => void
  discardStale: (latestRevision: number) => boolean
  isHeld: () => boolean
} {
  let held: { key: string; request: { expected_revision: number } } | null = null

  const keyOf = (intent: object): string =>
    JSON.stringify(Object.entries(intent).sort(([a], [b]) => a.localeCompare(b)))

  return {
    // 応答が返る前にダイアログを閉じて送り直す場合も結果は不明なので、送った時点から保持する
    prepare<T extends object>(intent: T, revision: number) {
      const key = keyOf(intent)
      if (held?.key !== key) {
        held = { key, request: { ...intent, command_id: generateId(), expected_revision: revision } }
      }
      return held.request as T & { command_id: string; expected_revision: number }
    },
    settle(outcome) {
      if (outcome !== 'unknown') held = null
    },
    /** 保留していた要求を捨てたら true。 */
    discardStale(latestRevision) {
      if (!held || held.request.expected_revision === latestRevision) return false
      held = null
      return true
    },
    /** 送ったが成功も拒否も確かめていない要求を持っている。 */
    isHeld() {
      return held !== null
    },
  }
}

const REFETCH_409 = new Set(['BUDGET_026', 'BUDGET_029', 'BUDGET_030', 'BUDGET_031'])
const BLOCK_409 = new Set(['BUDGET_025', 'BUDGET_033'])

/** 失敗の扱いを、ステータスとコードの組で決める。ステータスの無い失敗と 5xx は、登録されたか分からない。 */
export function classifyCorrectionError(error: unknown): { action: CorrectionErrorAction; message?: string } {
  const { status, code = '', message } = parseApiError(error)
  if (status === undefined || status >= 500) return { action: 'unknown', message }
  if ((status === 409 && REFETCH_409.has(code)) || (status === 404 && code === 'BUDGET_028')) {
    return { action: 'refetch', message }
  }
  if (status === 409 && BLOCK_409.has(code)) return { action: 'block', message }
  if (status === 409 && code === 'BUDGET_024') return { action: 'notClosed', message }
  return { action: 'reason', message }
}

/** 割当一覧の行と確定済み消化ダイアログに出る、金額・件数・訂正累計の項目。 */
export const ALLOCATION_AMOUNT_KEYS = [
  'allocated_amount', 'consumed_amount', 'confirmed_amount', 'confirmed_consumption_count', 'correction_delta_total',
] as const

/** 訂正ダイアログを開いた時点と比べるための、対象明細の状態。 */
export interface CorrectionLineState {
  hours: number | null
  hourlyRate: number | null
  status: LineStatus
  latestCorrectionId: string | null
}

/** 明細の現在の状態。明細に並ばないもの（追加を取り消した ABSENT）は最新の訂正から読む。対象が無ければ null。 */
export function correctionLineState(
  lineKey: string,
  lines: CorrectionLine[],
  corrections: CorrectionRow[],
): CorrectionLineState | null {
  const line = lines.find(l => l.key === lineKey)
  if (line) {
    return {
      hours: line.hours,
      hourlyRate: line.hourlyRate,
      status: line.status,
      latestCorrectionId: line.latestCorrectionId,
    }
  }
  const row = latestCorrectionByLine(corrections).get(lineKey)
  if (!row) return null
  return {
    hours: row.after_hours,
    hourlyRate: row.after_hourly_rate,
    status: row.after_line_status,
    latestCorrectionId: row.id,
  }
}

export function isSameLineState(a: CorrectionLineState, b: CorrectionLineState): boolean {
  return a.hours === b.hours && a.hourlyRate === b.hourlyRate && a.status === b.status
    && a.latestCorrectionId === b.latestCorrectionId
}

/**
 * 対象ごとの送信待ち・結果不明の要求の置き場（訂正画面と締め後追加で共有）。`begin` した送信の結果は、同じ対象で
 * 後から送り直さず、要求も捨てていなければ `settle` で反映する（捨てた要求の遅い応答は、新しい要求の保留も確認待ちも変えない）。
 */
export function createCorrectionCommandStore(generateId: () => string) {
  const entries = new Map<string, {
    tracker: ReturnType<typeof createCorrectionCommandTracker>
    sends: number
    /** 結果が分からないうちに要求を捨てた（利用者の確認が済むまで残す）。 */
    lost: boolean
  }>()
  return {
    begin(key: string) {
      const entry = entries.get(key) ?? { tracker: createCorrectionCommandTracker(generateId), sends: 0, lost: false }
      entries.set(key, entry)
      const send = ++entry.sends
      return {
        prepare<T extends object>(intent: T, revision: number) {
          return entry.tracker.prepare(intent, revision)
        },
        settle(outcome: 'success' | 'rejected' | 'unknown') {
          if (send !== entry.sends) return
          entry.tracker.settle(outcome)
          if (outcome !== 'unknown') entry.lost = false
        },
      }
    },
    /** 取り直した締め期間（キーが prefix で始まる対象）の、古くなった要求を捨てる。 */
    discardStale(latestRevision: number, prefix = '') {
      for (const [key, entry] of entries) {
        if (!key.startsWith(prefix) || !entry.tracker.discardStale(latestRevision)) continue
        entry.lost = true
        // 捨てた要求までの送信の遅い応答が、確認待ちを解除しないように世代を進める
        ++entry.sends
      }
    },
    isLost(key: string) {
      return entries.get(key)?.lost ?? false
    },
    /** 直前の送信が登録されている可能性がある（結果を確かめていない要求がある・確認待ち）。 */
    mayBeRegistered(key: string) {
      const entry = entries.get(key)
      return !!entry && (entry.lost || entry.tracker.isHeld())
    },
    /** 閉じたダイアログの送信が後から成功した。捨てた場合と同じく、利用者の確認が済むまで残す。 */
    requireConfirmation(key: string) {
      const entry = entries.get(key)
      if (!entry) return
      entry.lost = true
      ++entry.sends
    },
    acknowledge(key: string) {
      const entry = entries.get(key)
      if (entry) entry.lost = false
    },
    clear() {
      entries.clear()
    },
  }
}
