/**
 * CMP-260909-2152 訂正画面の試練で共有する、BE の応答の形（snake_case）の見本。
 * 形は実機で採った応答（締め時点 18000 / 追加 12000 / 訂正累計 9000）に合わせている。
 */
import type {
  CorrectionClose,
  CorrectionHistoryPage,
  CorrectionRow,
  OriginalLineSource,
} from '../../../app/utils/shiftBudgetCorrection'

export const ADDED_ID = '01a2883a-1583-7405-b12c-794540347723'

export function close(over: Partial<CorrectionClose> = {}): CorrectionClose {
  return {
    original_amount: 18000,
    original_line_count: 3,
    closed_at: '2026-07-01T00:00:00Z',
    close_actor_kind: 'MANUAL',
    close_actor_user_id: 23,
    revision: 5,
    posted_total: 27000,
    added_count: 1,
    added_amount: 12000,
    correction_delta_total: 9000,
    ...over,
  }
}

/** ORIGINAL の訂正行（既定は consumption 60 を 2h→3h）。 */
export function row(over: Partial<CorrectionRow> = {}): CorrectionRow {
  return {
    id: 'corr-1',
    revision: 1,
    kind: 'MODIFY',
    line_kind: 'ORIGINAL',
    consumption_id: 60,
    added_line_id: null,
    reverses_correction_id: null,
    user_id: 23,
    work_date: '2026-06-18',
    slot_id: 502,
    shift_id: 476,
    before_hours: 2,
    before_hourly_rate: 3000,
    before_amount: 6000,
    before_line_status: 'CONFIRMED',
    after_hours: 3,
    after_hourly_rate: 3000,
    after_amount: 9000,
    after_line_status: 'CONFIRMED',
    exact_delta: 3000,
    posted_delta: 3000,
    content: null,
    reason: '打刻の誤り',
    actor_user_id: 23,
    created_at: '2026-07-02T00:00:00Z',
    budget_transaction_id: 9,
    ...over,
  }
}

/** 締め後追加（ADD）の行。 */
export function addRow(over: Partial<CorrectionRow> = {}): CorrectionRow {
  return row({
    id: ADDED_ID,
    kind: 'ADD',
    line_kind: 'ADDED',
    consumption_id: null,
    added_line_id: ADDED_ID,
    user_id: 31,
    work_date: '2026-06-25',
    before_hours: 0,
    before_hourly_rate: null,
    before_amount: 0,
    before_line_status: 'ABSENT',
    after_hours: 4,
    after_hourly_rate: 3000,
    after_amount: 12000,
    exact_delta: 12000,
    posted_delta: 12000,
    content: 'UNCOUNTED_SHIFT_ADD',
    reason: '再公開で漏れた勤務',
    ...over,
  })
}

/** ADD の取消（REVERSAL）: CONFIRMED → ABSENT。 */
export function reverseAddRow(over: Partial<CorrectionRow> = {}): CorrectionRow {
  return addRow({
    id: 'corr-rev-1',
    revision: 2,
    kind: 'REVERSAL',
    reverses_correction_id: ADDED_ID,
    before_hours: 4,
    before_hourly_rate: 3000,
    before_amount: 12000,
    before_line_status: 'CONFIRMED',
    after_hours: 0,
    after_hourly_rate: null,
    after_amount: 0,
    after_line_status: 'ABSENT',
    posted_delta: -12000,
    exact_delta: -12000,
    content: null,
    reason: '追加の取り消し',
    ...over,
  })
}

/** 取消の取消: ABSENT → CONFIRMED。 */
export function reverseReversalRow(over: Partial<CorrectionRow> = {}): CorrectionRow {
  return addRow({
    id: 'corr-rev-2',
    revision: 3,
    kind: 'REVERSAL',
    reverses_correction_id: 'corr-rev-1',
    content: null,
    reason: '取り消しの取り消し',
    ...over,
  })
}

/** BUDGET_VIEW のみの閲覧者への応答（時間・時給・金額・差額・行ごとの増減額・対応する仕訳の番号は null）。 */
export function masked(r: CorrectionRow): CorrectionRow {
  return {
    ...r,
    before_hours: null,
    before_hourly_rate: null,
    before_amount: null,
    after_hours: null,
    after_hourly_rate: null,
    after_amount: null,
    exact_delta: null,
    posted_delta: null,
    budget_transaction_id: null,
  }
}

export function historyPage(
  items: CorrectionRow[],
  over: { close?: Partial<CorrectionClose>; page?: number; size?: number; total?: number } = {},
): CorrectionHistoryPage {
  return {
    close: close(over.close),
    items,
    page: over.page ?? 0,
    size: over.size ?? 100,
    total: over.total ?? items.length,
  }
}

export function original(over: Partial<OriginalLineSource> = {}): OriginalLineSource {
  return {
    id: 60,
    user_id: 23,
    hours: 2,
    hourly_rate_snapshot: 3000,
    amount: 6000,
    currency: 'JPY',
    work_date: '2026-06-18',
    close_period_key: '2026-06',
    ...over,
  }
}

export function confirmed(items: OriginalLineSource[]) {
  return {
    allocation_id: 1,
    confirmed_count: items.length,
    confirmed_amount: items.reduce((s, i) => s + i.amount, 0),
    posted_amount: 18000,
    releasable: false,
    items,
  }
}

export function periods(...list: [string, boolean][]) {
  return {
    items: list.map(([key, closed]) => ({
      period_key: key,
      period_start: `${key}-01`,
      period_end: `${key}-28`,
      closing_day: 0,
      ended: true,
      closed,
    })),
  }
}

export function apiError(status: number, code: string, message = `理由:${code}`) {
  return { status, data: { error: { code, message } } }
}

export function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}
