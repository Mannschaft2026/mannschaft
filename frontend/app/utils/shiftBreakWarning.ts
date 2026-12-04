import type { ShiftBreakWarning } from '~/types/shift'

/** 翻訳関数（`useI18n().t` と同じ形）。 */
type Translate = (key: string, params: Record<string, unknown>) => string

/**
 * 分数を「7時間30分」「45分」の形の表示文字列にする（文言は i18n）。
 *
 * @param t       翻訳関数
 * @param minutes 分数（0 以上の整数）
 */
export function formatBreakDuration(t: Translate, minutes: number): string {
  const hours = Math.floor(minutes / 60)
  const rest = minutes % 60
  if (hours === 0) return t('shift.breakWarning.durationMinutes', { minutes: rest })
  if (rest === 0) return t('shift.breakWarning.durationHours', { hours })
  return t('shift.breakWarning.durationHoursMinutes', { hours, minutes: rest })
}

/**
 * 休憩不足の警告 1 件を、メンバーの割当チップに添える文にする（実労働・休憩・必要な休憩）。
 *
 * @param t       翻訳関数
 * @param warning BE が返した休憩不足の警告
 */
export function breakWarningMessage(t: Translate, warning: ShiftBreakWarning): string {
  return t('shift.breakWarning.chip', {
    work: formatBreakDuration(t, warning.workMinutes),
    rest: formatBreakDuration(t, warning.breakMinutes),
    required: formatBreakDuration(t, warning.requiredBreakMinutes),
  })
}
