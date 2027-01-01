import { ymdToUtcDate, toIntlLocale } from '~/utils/localDate'

/** 設立日の精度（BE の EstablishedDatePrecision と同じ）。 */
type Precision = 'YEAR' | 'YEAR_MONTH' | 'FULL'

const OPTIONS: Record<Precision, Intl.DateTimeFormatOptions> = {
  YEAR: { year: 'numeric' },
  YEAR_MONTH: { year: 'numeric', month: 'long' },
  FULL: { year: 'numeric', month: 'long', day: 'numeric' },
}

/**
 * チーム・組織の設立日（`yyyy-MM-dd`）を、登録された精度までロケールの書式で整形する。
 * 端末・プロフィールの TZ には投影しない。精度が無いときは年月日、読めない値はそのまま返す。
 */
export function formatEstablishedDate(
  ymd: string | null | undefined, precision: Precision | null | undefined, locale: string,
): string {
  if (!ymd) return ''
  const date = ymdToUtcDate(ymd)
  if (!date) return ymd
  return new Intl.DateTimeFormat(toIntlLocale(locale), { ...OPTIONS[precision ?? 'FULL'], timeZone: 'UTC' }).format(date)
}
