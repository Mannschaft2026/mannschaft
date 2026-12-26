import { describe, expect, it } from 'vitest'
import { daysUntilAnniversary } from '~/utils/anniversaryDays'

describe('daysUntilAnniversary', () => {
  it.each([
    ['年をまたぐ', '2020-01-03', true, '2026-12-23', 11],
    ['大晦日から元日', '2000-01-01', true, '2026-12-31', 1],
    ['当日（毎年）', '2020-12-23', true, '2026-12-23', 0],
    ['翌日', '2020-12-24', true, '2026-12-23', 1],
    ['過ぎた日は来年', '2020-12-22', true, '2026-12-23', 364],
    ['2/29 は平年なら 2/28', '2024-02-29', true, '2026-02-27', 1],
    ['2/29 の平年の当日', '2024-02-29', true, '2026-02-28', 0],
    ['2/29 は閏年なら 2/29', '2024-02-29', true, '2028-02-28', 1],
    ['平年の 2/28 を過ぎた 2/29 は翌年', '2024-02-29', true, '2027-03-01', 365],
    ['繰り返さない', '2027-01-03', false, '2026-12-23', 11],
    ['繰り返さない当日', '2026-12-23', false, '2026-12-23', 0],
  ])('%s', (_name, date, repeat, today, expected) => {
    expect(daysUntilAnniversary(date, repeat, today)).toBe(expected)
  })
})
