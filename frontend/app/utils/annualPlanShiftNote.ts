import type { CopyPreviewItem } from '~/types/annual-plan'
import { formatCalendarWeekday } from '~/utils/localDate'

type Translate = (key: string, named?: Record<string, unknown>) => string

const nthOfMonth = (isoDateTime: string) => Math.ceil(Number(isoDateTime.slice(8, 10)) / 7)

/**
 * 前年度コピーの日付調整の説明（例: 第2月曜日）を、表示言語で組み立てる。
 *
 * BE の dateShiftNote は日本語の固定文なので、同じ内容をコピー元とコピー先の日付から作る。
 * 「同じ第N曜日」以外の調整方法では、BE の文をそのまま返す。
 */
export function annualPlanShiftNote(item: CopyPreviewItem, mode: string, locale: string, t: Translate): string {
  if (!item.dateShiftNote || mode !== 'SAME_WEEKDAY') return item.dateShiftNote ?? ''
  const nth = nthOfMonth(item.sourceStartAt)
  const weekday = formatCalendarWeekday(item.sourceStartAt.slice(0, 10), locale)
  const note = t(`scope_pages.annual_plan.nth_weekday.${nth}`, { weekday })
  // コピー先の月に第5曜日が無いときは、BE がその月の最後の同じ曜日へ寄せている。
  return nthOfMonth(item.suggestedStartAt) === nth
    ? note
    : t('scope_pages.annual_plan.moved_to_last', { note, weekday })
}
