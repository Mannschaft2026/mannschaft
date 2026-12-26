import { formatCalendarWeekday } from '~/utils/localDate'

type Translate = (key: string, named?: Record<string, unknown>) => string

const WEEKDAYS = '月火水木金土日'
const SAME_WEEKDAY_NOTE = /^第([1-5])([月火水木金土日])曜日(（最終\2曜日にフォールバック）)?$/

/**
 * 前年度コピーの日付調整の説明（例: 第2月曜日）を、表示言語にする。
 *
 * BE（ScheduleAnnualCopyService.calculateSameWeekdayShift）の dateShiftNote は日本語の固定文で、東京の日付から作られる。
 * 応答の日時は利用者のタイムゾーンに変換済みで、日付がずれることがあるため、日時からは計算し直さず BE の文を読み取る。
 * 読み取れない文は、そのまま返す。
 */
export function annualPlanShiftNote(dateShiftNote: string, locale: string, t: Translate): string {
  const matched = SAME_WEEKDAY_NOTE.exec(dateShiftNote)
  if (!matched) return dateShiftNote
  // 2024-01-01 は月曜日。曜日名だけを取り出すための基準日。
  const weekday = formatCalendarWeekday(`2024-01-0${WEEKDAYS.indexOf(matched[2]!) + 1}`, locale)
  const note = t(`scope_pages.annual_plan.nth_weekday.${matched[1]}`, { weekday })
  return matched[3] ? t('scope_pages.annual_plan.moved_to_last', { note, weekday }) : note
}
