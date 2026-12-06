import type { ShiftScheduleStatus } from '~/types/shift'

/**
 * F03.5 シフトスケジュールの遷移表（CMP-260910-1812）。
 *
 * BE の `ShiftScheduleStatus#canTransitionTo`（backend/src/main/java/com/mannschaft/app/shift/ShiftScheduleStatus.java）と
 * 設計書 docs/features/F03.5_shift/03_business_logic.md「ステータス遷移表」と一致させる。
 * 表に無い遷移を UI に出すと、押しても BE が 409（SHIFT_012）で拒否する。
 *
 * - 前進: DRAFT → COLLECTING → ADJUSTING → PUBLISHED → ARCHIVED（1段ずつ）
 * - 後戻り: PUBLISHED → ADJUSTING（公開取消）と ADJUSTING → COLLECTING（希望収集への差し戻し）の2つだけ
 * - ARCHIVED は終端
 *
 * 配列は「前進を先、後戻りを後」の順に並べる（画面のボタン順）。
 */
export const SHIFT_SCHEDULE_TRANSITIONS: Readonly<Record<ShiftScheduleStatus, readonly ShiftScheduleStatus[]>> = {
  DRAFT: ['COLLECTING'],
  COLLECTING: ['ADJUSTING'],
  ADJUSTING: ['PUBLISHED', 'COLLECTING'],
  PUBLISHED: ['ARCHIVED', 'ADJUSTING'],
  ARCHIVED: [],
}

const STATUS_ORDER: Record<ShiftScheduleStatus, number> = {
  DRAFT: 1,
  COLLECTING: 2,
  ADJUSTING: 3,
  PUBLISHED: 4,
  ARCHIVED: 5,
}

/** from から to へ遷移してよいか。 */
export function canTransitionShiftSchedule(from: ShiftScheduleStatus, to: ShiftScheduleStatus): boolean {
  return SHIFT_SCHEDULE_TRANSITIONS[from].includes(to)
}

/** from から遷移できる状態の一覧（前進が先、後戻りが後）。 */
export function allowedShiftScheduleTransitions(from: ShiftScheduleStatus): readonly ShiftScheduleStatus[] {
  return SHIFT_SCHEDULE_TRANSITIONS[from]
}

/** 後戻り（公開取消・希望収集への差し戻し）の遷移か。 */
export function isBackwardShiftScheduleTransition(from: ShiftScheduleStatus, to: ShiftScheduleStatus): boolean {
  return STATUS_ORDER[to] < STATUS_ORDER[from]
}

/**
 * 遷移ボタンの i18n キー（shift.json）。同じ遷移先でも前進と後戻りで文言を分ける。
 */
export function shiftScheduleTransitionLabelKey(from: ShiftScheduleStatus, to: ShiftScheduleStatus): string {
  if (isBackwardShiftScheduleTransition(from, to)) {
    // 遷移表で許す後戻りは PUBLISHED → ADJUSTING（公開取消）と ADJUSTING → COLLECTING（希望収集への差し戻し）だけ
    return to === 'COLLECTING' ? 'shift.detail.backToCollecting' : 'shift.detail.unpublish'
  }
  const forward: Record<ShiftScheduleStatus, string> = {
    DRAFT: '',
    COLLECTING: 'shift.detail.startCollecting',
    ADJUSTING: 'shift.detail.startAdjusting',
    PUBLISHED: 'shift.detail.publish',
    ARCHIVED: 'shift.detail.archive',
  }
  return forward[to]
}
