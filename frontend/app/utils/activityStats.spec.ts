import { describe, expect, it } from 'vitest'
import {
  ACTIVITY_STATS_MAX_RANGE_DAYS,
  activityStatsRangeDays,
  periodLabelStep,
  periodBarsMinWidthPx,
  ymdToLocalDate,
} from './activityStats'
import { toLocalDateString } from './localDate'

/**
 * 活動統計画面の純関数（F06.4 §15.6・AC-0159-85 の一部）。
 * 期間の日数（両端含む）・推移グラフの横スクロール幅とラベル間引き・LocalDate との往復を検証する。
 */
describe('activityStats ユーティリティ', () => {
  it('期間の日数は両端を含む（date_to − date_from + 1）。うるう日をまたいでも同じ式', () => {
    expect(activityStatsRangeDays('2026-01-01', '2026-01-01')).toBe(1)
    expect(activityStatsRangeDays('2026-01-01', '2026-01-31')).toBe(31)
    // 2024-03-01〜2027-02-28 は 1,095 日（2024-02-29 を含まない）、2024-02-29 を含むと +1
    expect(activityStatsRangeDays('2024-03-01', '2027-02-28')).toBe(1095)
    expect(activityStatsRangeDays('2024-02-28', '2027-02-27')).toBe(1096)
    expect(ACTIVITY_STATS_MAX_RANGE_DAYS).toBe(1096)
  })

  it('期間の日数はローカル時刻の夏時間切替でも整数（UTC の暦日で数える）', () => {
    expect(activityStatsRangeDays('2026-03-01', '2026-03-31')).toBe(31)
    expect(activityStatsRangeDays('2026-10-25', '2026-11-05')).toBe(12)
  })

  it('YYYY-MM-DD はローカルの年月日の Date になり、toLocalDateString で同じ文字列に戻る', () => {
    const d = ymdToLocalDate('2026-01-01')!
    expect(d.getFullYear()).toBe(2026)
    expect(d.getMonth()).toBe(0)
    expect(d.getDate()).toBe(1)
    expect(toLocalDateString(d)).toBe('2026-01-01')
    expect(ymdToLocalDate('')).toBeNull()
    expect(ymdToLocalDate('2026-02-30')).toBeNull()
  })

  it('日付境界の時刻（ローカル 0:30）でも送る日付が 1 日ずれない', () => {
    const justAfterMidnight = new Date(2026, 0, 1, 0, 30)
    expect(toLocalDateString(justAfterMidnight)).toBe('2026-01-01')
  })

  it('推移のラベルは 26 本までは全部、27 本以上は 4 本おき（棒は間引かない）', () => {
    expect(periodLabelStep(12)).toBe(1)
    expect(periodLabelStep(26)).toBe(1)
    expect(periodLabelStep(27)).toBe(4)
    expect(periodLabelStep(157)).toBe(4)
  })

  it('棒は最小幅を保ち、本数が多いと描画幅が広がって横スクロールになる', () => {
    expect(periodBarsMinWidthPx(12)).toBeLessThan(periodBarsMinWidthPx(157))
    // WEEK × 3 年（157 本）で 1 本あたり 12px 以上
    expect(periodBarsMinWidthPx(157) / 157).toBeGreaterThanOrEqual(12)
  })
})
