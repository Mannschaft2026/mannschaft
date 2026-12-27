import { formatInstantTime, toIntlLocale } from '~/utils/localDate'

/** コメントと共有メモの投稿日時（月日と時刻）。日本語は `12月26日 09:05`。不正な日時は ''。 */
export function formatTodoPostedAt(iso: string, locale: string, timeZone: string): string {
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return ''
  const day = new Intl.DateTimeFormat(toIntlLocale(locale), { month: 'short', day: 'numeric', timeZone }).format(date)
  return `${day} ${formatInstantTime(date, locale, timeZone)}`
}
