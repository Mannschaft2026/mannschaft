const DAY_MS = 24 * 60 * 60 * 1000

/** 月末を超える日（平年の 2/29 など）はその月の末日に寄せた暦日（UTC 0時のミリ秒）。 */
function calendarDay(year: number, month: number, day: number): number {
  const lastDay = new Date(Date.UTC(year, month, 0)).getUTCDate()
  return Date.UTC(year, month - 1, Math.min(day, lastDay))
}

/**
 * 記念日までの残り日数。当日は 0。日付（'YYYY-MM-DD'）だけで数え、時刻やタイムゾーンは持ち込まない。
 *
 * @param today 利用者のタイムゾーンでの今日
 * @param repeatAnnually true なら次に来る月日、false なら登録された日付そのもの
 */
export function daysUntilAnniversary(date: string, repeatAnnually: boolean, today: string): number {
  const [year, month, day] = date.split('-').map(Number) as [number, number, number]
  const [todayYear, todayMonth, todayDay] = today.split('-').map(Number) as [number, number, number]
  const from = calendarDay(todayYear, todayMonth, todayDay)
  let target = calendarDay(repeatAnnually ? todayYear : year, month, day)
  if (repeatAnnually && target < from) target = calendarDay(todayYear + 1, month, day)
  return Math.round((target - from) / DAY_MS)
}
