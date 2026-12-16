import { describe, expect, it } from 'vitest'
import {
  isShiftStatusConflict,
  parseShiftUnarchiveError,
  shiftUnarchiveBlockReason,
  todayInServerZone,
} from './shiftUnarchive'

/** CMP-261203-1211: アーカイブ解除の事前判定（BE: endDate >= today(JST) - 7、publishedAt が NULL でない）。 */

function schedule(endDate: string, publishedAt: string | null = '2026-11-01T09:00:00') {
  return {
    period: { startDate: '2026-11-20', endDate, requestDeadline: null },
    status: { status: 'ARCHIVED' as const, publishedAt, publishedBy: publishedAt ? 3 : null },
  }
}

/** JST の指定日の正午（端末 TZ に依存しない瞬間）。 */
function jstNoon(ymd: string): Date {
  return new Date(`${ymd}T12:00:00+09:00`)
}

describe('todayInServerZone', () => {
  it('UTC では前日でも JST の暦日を返す', () => {
    // 2026-12-05 00:30 JST = 2026-12-04 15:30 UTC
    expect(todayInServerZone(new Date('2026-12-04T15:30:00Z'))).toBe('2026-12-05')
  })
})

describe('shiftUnarchiveBlockReason', () => {
  const now = jstNoon('2026-12-10')

  it('期間終了の7日前の日ちょうどは解除できる（境界）', () => {
    expect(shiftUnarchiveBlockReason(schedule('2026-12-03'), now)).toBeNull()
  })

  it('期間終了から8日目は期限切れ', () => {
    expect(shiftUnarchiveBlockReason(schedule('2026-12-02'), now)).toBe('PERIOD_EXPIRED')
  })

  it('期間終了が今日・未来なら解除できる', () => {
    expect(shiftUnarchiveBlockReason(schedule('2026-12-10'), now)).toBeNull()
    expect(shiftUnarchiveBlockReason(schedule('2026-12-20'), now)).toBeNull()
  })

  it('JST の日付で数える（UTC では前日の 00:30 JST でも JST の日で判定する）', () => {
    // 2026-12-11 00:30 JST（UTC では 12-10 15:30）。endDate 12-04 は 7 日前なので解除できる。
    const justAfterMidnight = new Date('2026-12-10T15:30:00Z')
    expect(shiftUnarchiveBlockReason(schedule('2026-12-04'), justAfterMidnight)).toBeNull()
    expect(shiftUnarchiveBlockReason(schedule('2026-12-03'), justAfterMidnight)).toBe('PERIOD_EXPIRED')
  })

  it('publishedAt が null（一度も公開していない）なら未公開を返す（期限内でも）', () => {
    expect(shiftUnarchiveBlockReason(schedule('2026-12-10', null), now)).toBe('NEVER_PUBLISHED')
  })

  it('未公開と期限切れが重なるときは、BE の検査順（SHIFT_052 が先）に合わせて未公開を返す', () => {
    expect(shiftUnarchiveBlockReason(schedule('2026-01-01', null), now)).toBe('NEVER_PUBLISHED')
  })

  it('endDate が読めないときは事前判定で止めない（BE に任せる）', () => {
    expect(shiftUnarchiveBlockReason(schedule('not-a-date'), now)).toBeNull()
  })
})

describe('parseShiftUnarchiveError', () => {
  const err = (statusCode: number, code: string) => ({ statusCode, data: { error: { code } } })

  it('409 SHIFT_051 は期限切れ、409 SHIFT_052 は未公開', () => {
    expect(parseShiftUnarchiveError(err(409, 'SHIFT_051'))).toBe('periodExpired')
    expect(parseShiftUnarchiveError(err(409, 'SHIFT_052'))).toBe('neverPublished')
  })

  it('それ以外（SHIFT_012・SHIFT_047・別の status・非エラー）は null', () => {
    expect(parseShiftUnarchiveError(err(409, 'SHIFT_012'))).toBeNull()
    expect(parseShiftUnarchiveError(err(400, 'SHIFT_047'))).toBeNull()
    expect(parseShiftUnarchiveError(err(400, 'SHIFT_051'))).toBeNull()
    expect(parseShiftUnarchiveError(null)).toBeNull()
    expect(parseShiftUnarchiveError(new Error('x'))).toBeNull()
  })
})

describe("isShiftStatusConflict", () => {
  it("409 SHIFT_012 だけ true", () => {
    expect(isShiftStatusConflict({ statusCode: 409, data: { error: { code: "SHIFT_012" } } })).toBe(true)
    expect(isShiftStatusConflict({ statusCode: 409, data: { error: { code: "SHIFT_051" } } })).toBe(false)
    expect(isShiftStatusConflict({ statusCode: 500, data: { error: { code: "SHIFT_012" } } })).toBe(false)
    expect(isShiftStatusConflict(null)).toBe(false)
  })
})
