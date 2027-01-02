import { describe, it, expect } from 'vitest'
import { formatShortCalendarDate, formatShortCalendarDay, formatShortCalendarWeekday, formatShiftWeekRange, formatShiftCalendarDay, formatSpacedTimeRange, formatCalendarMonth, formatCalendarWeekday, toLocalDateString, formatLocalDateOnly, formatInstantDateTimeSeconds, formatNumericLocalDate, formatNumericLocalDateRange, formatCalendarDayRange } from '~/utils/localDate'

/**
 * localDate ユニットテスト（BE の LocalDate へ送る yyyy-MM-dd の組み立て）
 *
 * 背景（Issue #2508 ②「日付が 1 日ずれる」）:
 *   `Date.prototype.toISOString().slice(0, 10)` は UTC 基準の日付を返すため、
 *   UTC より東（日本など）では前日、UTC より西（America/*）では条件により翌日が送信される。
 *   `toLocalDateString` は「ユーザーがカレンダー上で指したその日」を返さなければならない。
 *
 * 検証観点:
 *   LDATE-001: JST（+09:00）のローカル 0:00 → その日付自身（toISOString だと前日になるケース）
 *   LDATE-002: 負のオフセット（America/Los_Angeles）でも選んだ日付が返る（toISOString だと翌日になるケース）
 *   LDATE-003: 月末・年末をまたぐ境界でもローカル日付が保たれる
 *   LDATE-004: 月日は 2 桁ゼロ埋めされる
 *   LDATE-005: Invalid Date は握りつぶさず例外にする
 */

/** 指定タイムゾーンで処理を実行する（Node は process.env.TZ の実行時変更を反映する）。 */
function withTz<T>(tz: string, fn: () => T): T {
  const original = process.env.TZ
  process.env.TZ = tz
  try {
    return fn()
  } finally {
    process.env.TZ = original
  }
}

it.each(['Pacific/Kiritimati', 'America/Los_Angeles'])('数値の暦日表示は端末TZ %s によらず各ロケールの書式を保つ', (tz) => {
  withTz(tz, () => {
    expect(formatNumericLocalDate('2026-09-30', 'ja')).toBe('2026/09/30')
    expect(formatNumericLocalDate('2026-09-30', 'en')).toBe('09/30/2026')
    expect(formatNumericLocalDate('2026-09-30', 'de')).toBe('30.09.2026')
    expect(formatNumericLocalDate('2026-02-30', 'ja')).toBe('')
  })
})

describe('toLocalDateString', () => {
  it('LDATE-001: JST のローカル 0:00 はその日付自身を返す（toISOString だと前日）', () => {
    withTz('Asia/Tokyo', () => {
      const picked = new Date(2026, 6, 29) // 2026-07-29 00:00 JST
      // 前提: TZ 切り替えが効いており、素の toISOString では前日になること
      expect(picked.toISOString().slice(0, 10)).toBe('2026-07-28')
      expect(toLocalDateString(picked)).toBe('2026-07-29')
    })
  })

  it('LDATE-002: America/Los_Angeles の夜間でも選んだ日付を返す（toISOString だと翌日）', () => {
    withTz('America/Los_Angeles', () => {
      const evening = new Date(2026, 6, 29, 20, 0) // 2026-07-29 20:00 PDT = 2026-07-30T03:00Z
      expect(evening.toISOString().slice(0, 10)).toBe('2026-07-30')
      expect(toLocalDateString(evening)).toBe('2026-07-29')

      // 0:00 選択（DatePicker の既定形）も当日のまま
      const midnight = new Date(2026, 6, 29)
      expect(toLocalDateString(midnight)).toBe('2026-07-29')
    })
  })

  it('LDATE-003: 月末・年末の境界でもローカル日付が保たれる', () => {
    withTz('Asia/Tokyo', () => {
      const monthStart = new Date(2026, 7, 1) // 2026-08-01 00:00 JST
      expect(monthStart.toISOString().slice(0, 10)).toBe('2026-07-31')
      expect(toLocalDateString(monthStart)).toBe('2026-08-01')

      const yearStart = new Date(2027, 0, 1) // 2027-01-01 00:00 JST
      expect(yearStart.toISOString().slice(0, 10)).toBe('2026-12-31')
      expect(toLocalDateString(yearStart)).toBe('2027-01-01')

      // 閏日
      const leapDay = new Date(2028, 1, 29)
      expect(toLocalDateString(leapDay)).toBe('2028-02-29')
    })

    withTz('America/Los_Angeles', () => {
      const monthEndEvening = new Date(2026, 6, 31, 23, 30) // 2026-07-31 23:30 PDT = 2026-08-01T06:30Z
      expect(monthEndEvening.toISOString().slice(0, 10)).toBe('2026-08-01')
      expect(toLocalDateString(monthEndEvening)).toBe('2026-07-31')
    })
  })

  it('LDATE-004: 月日は 2 桁ゼロ埋めで返す', () => {
    withTz('Asia/Tokyo', () => {
      expect(toLocalDateString(new Date(2026, 0, 5))).toBe('2026-01-05')
      expect(toLocalDateString(new Date(2026, 11, 31))).toBe('2026-12-31')
    })
  })

  it('LDATE-005: Invalid Date は握りつぶさず例外を投げる', () => {
    expect(() => toLocalDateString(new Date('へんな日付'))).toThrow(RangeError)
  })
})

/**
 * formatLocalDateOnly ユニットテスト（payments/subscribe/[itemId].vue の termStartsOn/termEndsOn 用）。
 *
 * 背景（殿の指摘・Issue #2508 Phase 3 追補）:
 *   `new Date("2026-08-20")` は BE の `LocalDate` 文字列を UTC の午前0時として解釈するため、
 *   これをそのままロケール表示すると UTC より西のTZ（America/Los_Angeles 等）では
 *   前日「8/19」にずれる。`LocalDate` は暦日そのものであり瞬間ではないため TZ 変換しては
 *   ならない。`formatLocalDateOnly` はこの誤りを踏まずに壁時計として扱う。
 *
 * 検証観点:
 *   LDONLY-001: ブラウザTZ=America/Los_Angeles で "2026-08-20" は 8/20 と表示される（8/19 にならない）
 *   LDONLY-002: 壊れていた実装（new Date(ymd) をそのまま Intl.DateTimeFormat に渡す）は
 *               同条件で 8/19 になることを示し、比較対象として明示する
 */
describe('formatLocalDateOnly', () => {
  it('LDONLY-001: America/Los_Angeles でも "2026-08-20" は 8/20 と表示される', () => {
    withTz('America/Los_Angeles', () => {
      const formatted = formatLocalDateOnly('2026-08-20', 'ja-JP')
      expect(formatted).toContain('8/20')
      // SLR-002 と同様、壊れていた側の値（前日）とは一致しないことも明示する
      expect(formatted).not.toContain('8/19')
    })
  })

  it('LDONLY-002: 壊れていた実装（new Date(ymd) を直接 Intl に渡す）は同条件で前日になる（比較対象）', () => {
    withTz('America/Los_Angeles', () => {
      const broken = new Intl.DateTimeFormat('ja-JP', { dateStyle: 'medium' }).format(new Date('2026-08-20'))
      expect(broken).toContain('8/19')
    })
  })

  it('LDONLY-003: Asia/Tokyo（UTCより東）でも 8/20 のまま', () => {
    withTz('Asia/Tokyo', () => {
      expect(formatLocalDateOnly('2026-08-20', 'ja-JP')).toContain('8/20')
    })
  })
})

// CMP-261111-1429 ALIC-1: 同じ分に作成されたレコードを一覧で見分けるため、秒まで整形する
describe('formatInstantDateTimeSeconds', () => {
  it('同じ分・異なる秒の2つの瞬間が異なる文字列になる（ja / Asia/Tokyo）', () => {
    const a = formatInstantDateTimeSeconds(new Date('2026-10-16T09:15:05+09:00'), 'ja', 'Asia/Tokyo')
    const b = formatInstantDateTimeSeconds(new Date('2026-10-16T09:15:42+09:00'), 'ja', 'Asia/Tokyo')
    expect(a).toBe('2026/10/16 09:15:05')
    expect(b).toBe('2026/10/16 09:15:42')
  })

  it('全ロケールで秒（2桁）まで含む', () => {
    for (const locale of ['ja', 'en', 'zh', 'ko', 'es', 'de']) {
      const text = formatInstantDateTimeSeconds(new Date('2026-10-16T09:15:07+09:00'), locale, 'Asia/Tokyo')
      expect(text).toMatch(/\d{2}:\d{2}:07/)
    }
  })

  it('不正な Date は空文字', () => {
    expect(formatInstantDateTimeSeconds(new Date('x'), 'ja', 'Asia/Tokyo')).toBe('')
  })
})

describe('formatNumericLocalDateRange（暦日の範囲を年付きの数値日付で整形する。CMP-260909-2152 r18 P3）', () => {
  it('ja は YYYY/MM/DD〜YYYY/MM/DD', () => {
    expect(formatNumericLocalDateRange('2026-12-16', '2027-01-15', 'ja')).toBe('2026/12/16〜2027/01/15')
  })

  it('ja 以外は各言語の数値日付を「 – 」で繋ぐ', () => {
    expect(formatNumericLocalDateRange('2026-12-01', '2026-12-15', 'en')).toBe('12/01/2026 – 12/15/2026')
    expect(formatNumericLocalDateRange('2026-12-01', '2026-12-15', 'de')).toBe('01.12.2026 – 15.12.2026')
  })

  it('どちらかが空・不正なら空文字', () => {
    expect(formatNumericLocalDateRange('2026-02-30', '2026-03-01', 'ja')).toBe('')
    expect(formatNumericLocalDateRange(null, '2026-03-01', 'ja')).toBe('')
  })
})


describe('シフトの暦日表示', () => {
  it('端末TZに依らず年末の月と曜日を表示する', () => {
    expect(formatCalendarMonth('2026-12-31', 'ja')).toBe('2026年12月')
    expect(formatCalendarMonth('2026-12-31', 'en')).toBe('December 2026')
    expect(formatCalendarWeekday('2026-12-31', 'ja')).toBe('木')
    expect(formatCalendarWeekday('2026-12-31', 'en')).toBe('Thu')
  })
  it('不正な暦日は空文字を返す', () => {
    expect(formatCalendarMonth('2026-02-30', 'ja')).toBe('')
    expect(formatCalendarWeekday('', 'en')).toBe('')
  })
})


describe('予定とシフトの一覧書式', () => {
  it.each(['Pacific/Kiritimati', 'America/Los_Angeles'])('端末TZ %s でも従来の日本語書式を保つ', (tz) => {
    withTz(tz, () => {
      expect(formatShortCalendarDate('2026-08-20', 'ja')).toBe('8/20')
      expect(formatShortCalendarDay('2026-08-20', 'ja')).toBe('8/20 (木)')
      expect(formatShortCalendarWeekday('2026-08-20', 'ja')).toBe('(木)')
      expect(formatShiftWeekRange('2026-08-17', '2026-08-23', 'ja')).toBe('8/17 〜 8/23')
      expect(formatShiftWeekRange('2026-12-28', '2027-01-03', 'ja')).toBe('2026/12/28〜2027/01/03')
      expect(formatShiftCalendarDay('2026-08-20', 'ja')).toBe('8月20日 (木)')
      expect(formatSpacedTimeRange('09:00', '10:30', 'ja')).toBe('09:00 〜 10:30')
    })
  })
  it('他言語と不正値を扱う', () => {
    expect(formatShortCalendarDay('2026-08-20', 'en')).toContain('Aug 20')
    expect(formatSpacedTimeRange('09:00', '10:30', 'en')).toBe('09:00 – 10:30')
    expect(formatShortCalendarDay('2026-02-30', 'ja')).toBe('')
    expect(formatSpacedTimeRange('09:00', 'bad', 'ja')).toBe('')
  })
})

describe('formatCalendarDayRange は実行環境の ICU に依らず同じ文字列を返す（CMP-261216-1827 アリシゼーション ⑤ hydration mismatch）', () => {
  // Node（SSR）の ICU 78 は formatRange の区切りの前後に細いスペース U+2009 を入れ、ブラウザの ICU は通常の空白を入れる。
  // SSR とクライアントで文字列が食い違い、公開の大会詳細で毎回 hydration mismatch になっていた
  it.each([
    ['en', 'Wed, Apr 1 – Tue, Jun 30'],
    ['de', 'Mi., 1. Apr. – Di., 30. Juni'],
    ['es', 'mié, 1 abr – mar, 30 jun'],
  ])('%s: 範囲の区切りの空白は通常の空白（U+0020）', (locale, expected) => {
    const text = formatCalendarDayRange('2026-04-01', '2026-06-30', locale)
    expect(text).not.toMatch(/[\u2009\u202f]/)
    expect(text).toBe(expected)
  })

  it('ja は従来どおり「〜」で繋ぐ', () => {
    expect(formatCalendarDayRange('2026-04-01', '2026-06-30', 'ja')).toBe('4月1日（水）〜6月30日（火）')
  })
})
