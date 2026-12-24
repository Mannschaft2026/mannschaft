import { describe, expect, it, vi } from 'vitest'
import {
  CorrectionHistoryUnstableError,
  buildCorrectionLines,
  classifyCorrectionError,
  createCorrectionCommandStore,
  createCorrectionCommandTracker,
  fetchAllCorrections,
  selectClosePeriod,
  validateCorrectionInput,
} from './shiftBudgetCorrection'
import type { CorrectionRow } from './shiftBudgetCorrection'
import {
  ADDED_ID,
  addRow,
  apiError,
  historyPage,
  original,
  periods,
  reverseAddRow,
  reverseReversalRow,
  row,
} from '../../tests/unit/fixtures/shiftBudgetCorrections'

/** CMP-260909-2152 訂正画面の受け入れ条件のうち、画面から切り離して確かめる判定。 */

describe('締め期間の選択', () => {
  const list = periods(['2026-04', true], ['2026-05', true], ['2026-06', false]).items

  it('UI-0: month を省略したら締め済みの最新を選ぶ（未締めの 6月は選ばない）', () => {
    expect(selectClosePeriod(list, undefined)).toEqual({ kind: 'selected', periodKey: '2026-05' })
  })
  it('UI-0: 締め済みの月を指定したらその月', () => {
    expect(selectClosePeriod(list, '2026-04')).toEqual({ kind: 'selected', periodKey: '2026-04' })
  })
  it('UI-0: 未締めの月を指定したら別の月へ振り替えず未締め', () => {
    expect(selectClosePeriod(list, '2026-06')).toEqual({ kind: 'notClosed' })
  })
  it.each(['2026-13', '2026-6', '202606', 'abc', '2026-06-01', '', '2025-01', '2026-07'])(
    'UI-0: 書式不正・割当と重ならない月 %j は無効な指定',
    (month) => {
      expect(selectClosePeriod(list, month)).toEqual({ kind: 'invalid' })
    },
  )
  it('UI-0: 全期間が未締め（または期間が無い）なら未締め', () => {
    expect(selectClosePeriod(periods(['2026-04', false]).items, undefined)).toEqual({ kind: 'notClosed' })
    expect(selectClosePeriod([], undefined)).toEqual({ kind: 'notClosed' })
  })
})

describe('明細の現在値', () => {
  it('UI-2: 元明細に最新の訂正の after を重ねる（revision の大きい方）', () => {
    const lines = buildCorrectionLines(
      [original()],
      [
        row({ id: 'c2', revision: 2, after_hours: 5, after_amount: 15000 }),
        row({ id: 'c1', revision: 1, after_hours: 3, after_amount: 9000 }),
      ],
      '2026-06',
    )
    expect(lines).toEqual([expect.objectContaining({
      key: 'original-60', lineKind: 'ORIGINAL', consumptionId: 60, hours: 5, hourlyRate: 3000, amount: 15000,
      status: 'CONFIRMED', latestCorrectionId: 'c2', periodUnknown: false,
    })])
  })
  it('UI-3: 追加明細は added_line_id を持つ行になる', () => {
    expect(buildCorrectionLines([], [addRow()], '2026-06')).toEqual([expect.objectContaining({
      key: `added-${ADDED_ID}`, lineKind: 'ADDED', addedLineId: ADDED_ID, consumptionId: null,
      userId: 31, workDate: '2026-06-25', hours: 4, hourlyRate: 3000, amount: 12000, latestCorrectionId: ADDED_ID,
    })])
  })
  it('UI-5: 取り消した明細は CANCELLED として残る', () => {
    const lines = buildCorrectionLines(
      [original()],
      [row({ id: 'c1', kind: 'CANCEL', after_hours: 2, after_amount: 0, after_line_status: 'CANCELLED' })],
      '2026-06',
    )
    expect(lines).toEqual([expect.objectContaining({ status: 'CANCELLED', amount: 0 })])
  })
  it('UI-4: ADD の取消で ABSENT になった追加明細は並べず、取消の取消で戻る', () => {
    expect(buildCorrectionLines([], [addRow(), reverseAddRow()], '2026-06')).toEqual([])
    expect(buildCorrectionLines([], [addRow(), reverseAddRow(), reverseReversalRow()], '2026-06'))
      .toEqual([expect.objectContaining({ status: 'CONFIRMED', amount: 12000, latestCorrectionId: 'corr-rev-2' })])
  })
  it('UI-10: 別の締め期間の元明細は出さず、close_period_key が null の明細は特定できないと印を付ける', () => {
    const lines = buildCorrectionLines(
      [
        original(),
        original({ id: 70, close_period_key: '2026-05' }),
        original({ id: 80, close_period_key: null }),
      ],
      [],
      '2026-06',
    )
    expect(lines.map(l => [l.key, l.periodUnknown])).toEqual([['original-60', false], ['original-80', true]])
  })
})

/** total 件の履歴を size 件ずつ返す。revisionOf で取得ごとの revision を変えられる。 */
function pager(rows: CorrectionRow[], revisionOf: (call: number) => number = () => 5) {
  let call = 0
  return vi.fn(async (page: number, size: number) =>
    historyPage(rows.slice(page * size, (page + 1) * size), {
      close: { revision: revisionOf(call++) }, page, size, total: rows.length,
    }))
}
const manyRows = (n: number) => Array.from({ length: n }, (_, i) => row({ id: `c${i + 1}`, revision: i + 1 }))

describe('履歴の全ページ取得', () => {
  it('UI-9: 100件ちょうどは1回で取り切る', async () => {
    const fetchPage = pager(manyRows(100))
    const res = await fetchAllCorrections(fetchPage)
    expect(res.items).toHaveLength(100)
    expect(fetchPage.mock.calls).toEqual([[0, 100]])
  })
  it('UI-9: 101件は2ページ目まで取り、101件目が最新になる', async () => {
    const fetchPage = pager(manyRows(101))
    const res = await fetchAllCorrections(fetchPage)
    expect(res.items).toHaveLength(101)
    expect(res.items[100]?.id).toBe('c101')
    expect(fetchPage.mock.calls).toEqual([[0, 100], [1, 100]])
  })
  it('UI-9: 途中で revision が変わったら先頭から取り直す', async () => {
    // 1巡目: 5, 6（不一致）。2巡目: 6, 6
    const fetchPage = pager(manyRows(101), call => (call === 0 ? 5 : 6))
    const res = await fetchAllCorrections(fetchPage)
    expect(res.close.revision).toBe(6)
    expect(res.items).toHaveLength(101)
    expect(fetchPage.mock.calls.map(c => c[0])).toEqual([0, 1, 0, 1])
  })
  it('UI-9: 途中で total が変わっても先頭から取り直す', async () => {
    let call = 0
    const fetchPage = vi.fn(async (page: number, size: number) => {
      const rows = manyRows(call++ === 0 ? 101 : 102)
      return historyPage(rows.slice(page * size, (page + 1) * size), { page, size, total: rows.length })
    })
    const res = await fetchAllCorrections(fetchPage)
    expect(res.items).toHaveLength(102)
    expect(fetchPage.mock.calls.map(c => c[0])).toEqual([0, 1, 0, 1])
  })
  it('UI-9: 3回取っても揃わなければ CorrectionHistoryUnstableError', async () => {
    const fetchPage = pager(manyRows(101), call => call)
    await expect(fetchAllCorrections(fetchPage)).rejects.toBeInstanceOf(CorrectionHistoryUnstableError)
    expect(fetchPage.mock.calls.filter(c => c[0] === 0)).toHaveLength(3)
  })
})

describe('入力の検証', () => {
  const confirmedLine = { status: 'CONFIRMED' as const, hours: 2, hourlyRate: 3000 }
  const cancelledLine = { status: 'CANCELLED' as const, hours: 2, hourlyRate: 3000 }
  const check = (hours: string, hourlyRate: string, reason = '理由', current: Parameters<typeof validateCorrectionInput>[1] = confirmedLine) =>
    validateCorrectionInput({ hours, hourlyRate, reason }, current)
  const errorsOf = (r: ReturnType<typeof validateCorrectionInput>) => (r.ok ? [] : r.errors)

  it.each(['', '   '])('UI-6: 理由 %j は不可', (reason) => {
    expect(errorsOf(check('3', '3000', reason))).toEqual(['REASON_REQUIRED'])
  })
  it('UI-6: 理由は500字まで', () => {
    expect(check('3', '3000', 'あ'.repeat(500)).ok).toBe(true)
    expect(errorsOf(check('3', '3000', 'あ'.repeat(501)))).toEqual(['REASON_TOO_LONG'])
  })
  it.each(['', '0', '-1', '0.004', '999.995', '1000', 'abc'])('UI-6: 時間 %j は不可', (hours) => {
    expect(errorsOf(check(hours, '3000'))).toContain('HOURS_INVALID')
  })
  it.each([['0.005', 0.01], ['999.99', 999.99], ['999.994', 999.99], ['25', 25]] as const)(
    'UI-6: 時間 %j は小数2桁に丸めて可（24時間の上限は付けない）',
    (input, expected) => {
      const r = check(input, '3000')
      expect(r.ok && r.value.hours).toBe(expected)
    },
  )
  it.each(['', '-0.01', '100000000', 'abc'])('UI-6: 時給 %j は不可', (rate) => {
    expect(errorsOf(check('3', rate))).toContain('RATE_INVALID')
  })
  it.each([['0', 0], ['99999999.99', 99999999.99]] as const)('UI-6: 時給 %j は可（0 を未入力扱いしない）', (input, expected) => {
    const r = check('3', input)
    expect(r.ok && r.value.hourlyRate).toBe(expected)
  })
  it('UI-6: CONFIRMED は丸めた後が同じ値なら送れない', () => {
    expect(errorsOf(check('2', '3000'))).toEqual(['UNCHANGED'])
    expect(errorsOf(check('2.001', '3000.00'))).toEqual(['UNCHANGED'])
  })
  it('UI-5: CANCELLED は同じ値でも訂正（復活）できる', () => {
    expect(check('2', '3000', '復活', cancelledLine).ok).toBe(true)
  })
  it('UI-6: 理由は前後の空白を落として返す', () => {
    const r = check('3', '3000', '  直し  ')
    expect(r.ok && r.value.reason).toBe('直し')
  })
})

describe('command_id の再利用', () => {
  function tracker() {
    let n = 0
    return createCorrectionCommandTracker(() => `cmd-${++n}`)
  }
  const intent = { kind: 'MODIFY', consumption_id: 60, hours: 3 }

  it('UI-7: 結果不明の再送は、初回の要求（revision を含む）をそのまま返す', () => {
    const t = tracker()
    const first = t.prepare(intent, 5)
    expect(first).toEqual({ ...intent, command_id: 'cmd-1', expected_revision: 5 })
    t.settle('unknown')
    expect(t.prepare({ ...intent }, 6)).toEqual(first)
  })
  it('UI-7: 取り直した revision が進んでいたら保留の要求を捨てる', () => {
    const t = tracker()
    t.prepare(intent, 5)
    t.settle('unknown')
    t.discardStale(6)
    expect(t.prepare(intent, 6)).toEqual({ ...intent, command_id: 'cmd-2', expected_revision: 6 })
  })
  it('UI-7: 取り直した revision が同じなら保留の要求を残す', () => {
    const t = tracker()
    const first = t.prepare(intent, 5)
    t.settle('unknown')
    t.discardStale(5)
    expect(t.prepare(intent, 5)).toEqual(first)
  })
  it('UI-7: 結果不明の後に内容を変えたら新しい command_id と最新の revision', () => {
    const t = tracker()
    t.prepare(intent, 5)
    t.settle('unknown')
    expect(t.prepare({ ...intent, hours: 4 }, 6)).toEqual({ ...intent, hours: 4, command_id: 'cmd-2', expected_revision: 6 })
  })
  it.each(['rejected', 'success'] as const)('UI-7: %s の後は同じ内容でも新しい command_id と最新の revision', (outcome) => {
    const t = tracker()
    t.prepare(intent, 5)
    t.settle(outcome)
    expect(t.prepare(intent, 6)).toEqual({ ...intent, command_id: 'cmd-2', expected_revision: 6 })
  })
})

describe('エラーの分類（ステータスとコードの組）', () => {
  const action = (status: number, code: string) => classifyCorrectionError(apiError(status, code)).action

  it.each([[409, 'BUDGET_026'], [404, 'BUDGET_028'], [409, 'BUDGET_029'], [409, 'BUDGET_030'], [409, 'BUDGET_031']] as const)(
    'UI-8: %i %s は最新を取り直して再操作',
    (status, code) => expect(action(status, code)).toBe('refetch'),
  )
  it.each([[409, 'BUDGET_025'], [409, 'BUDGET_033']] as const)('UI-8: %i %s は期間全体の操作を止める', (status, code) => {
    expect(action(status, code)).toBe('block')
  })
  it.each([
    [400, 'BUDGET_035'], [400, 'SHIFT_BUDGET_043'], [404, 'BUDGET_027'], [409, 'BUDGET_004'],
    [409, 'BUDGET_032'], [409, 'BUDGET_034'], [403, 'COMMON_002'],
  ] as const)('UI-8: %i %s は BE の理由を出す', (status, code) => {
    expect(classifyCorrectionError(apiError(status, code))).toEqual({ action: 'reason', message: `理由:${code}` })
  })
  it('UI-11: 409 BUDGET_024 は未締め', () => {
    expect(action(409, 'BUDGET_024')).toBe('notClosed')
  })
  it('UI-8: コードが同じでもステータスが違えば取り直しや停止にしない', () => {
    expect(action(400, 'BUDGET_026')).toBe('reason')
    expect(action(400, 'BUDGET_033')).toBe('reason')
  })
  it('UI-7: ステータスの無い失敗（通信断・タイムアウト）は結果不明', () => {
    expect(classifyCorrectionError(new TypeError('Failed to fetch')).action).toBe('unknown')
  })
})

describe('validateCorrectionInput: 明細金額の上限（BE は時給×時間を小数2桁 HALF_UP して 9,999,999,999.99 以下）', () => {
  const current = { status: 'CONFIRMED' as const, hours: 1, hourlyRate: 1 }
  const check = (hours: string, hourlyRate: string) =>
    validateCorrectionInput({ hours, hourlyRate, reason: 'r' }, current)

  it('上限ちょうど以下は通し、超えると AMOUNT_TOO_LARGE', () => {
    expect(check('999.99', '10000100.00').ok).toBe(true)
    expect(check('100', '99999999.99').ok).toBe(true)
    expect(check('999.99', '10000100.01')).toEqual({ ok: false, errors: ['AMOUNT_TOO_LARGE'] })
    expect(check('999.99', '99999999.99')).toEqual({ ok: false, errors: ['AMOUNT_TOO_LARGE'] })
  })

  it('丸めた後の値で判定する', () => {
    // 時間 999.994 は 999.99、999.995 は 1000.00（時間の上限超え）
    expect(check('999.994', '10000100').ok).toBe(true)
    expect(check('100.004', '99999999.99').ok).toBe(true)
    expect(check('100.005', '99999999.99')).toEqual({ ok: false, errors: ['AMOUNT_TOO_LARGE'] })
  })
})

describe('createCorrectionCommandStore: 捨てた要求の遅い応答', () => {
  it.each(['success', 'rejected'] as const)('要求を捨てた後に届いた %s は、確認待ちを解除しない', (outcome) => {
    const store = createCorrectionCommandStore(() => 'cmd')
    const first = store.begin('k')
    first.prepare({ reason: 'r' }, 5)
    store.discardStale(6)
    first.settle(outcome)
    expect(store.isLost('k')).toBe(true)
    store.acknowledge('k')
    expect(store.isLost('k')).toBe(false)
  })
})
