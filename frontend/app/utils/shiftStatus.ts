import dayjs from 'dayjs'
import type { ShiftScheduleResponse, ShiftScheduleStatus } from '~/types/shift'

/**
 * F03.5 シフトスケジュールステータスユーティリティ。
 *
 * ステータスのライフサイクル:
 * DRAFT(1) → COLLECTING(2) → ADJUSTING(3) → PUBLISHED(4) → ARCHIVED(5)
 */

/**
 * ShiftScheduleStatus を i18n キーに変換する。
 * @param status スケジュールステータス
 * @returns i18n キー文字列（例: `'shift.status.draft'`）
 */
export function statusToI18nKey(status: ShiftScheduleStatus): string {
  const map: Record<ShiftScheduleStatus, string> = {
    DRAFT: 'shift.status.draft',
    COLLECTING: 'shift.status.collecting',
    ADJUSTING: 'shift.status.adjusting',
    PUBLISHED: 'shift.status.published',
    ARCHIVED: 'shift.status.archived',
  }
  return map[status]
}

/**
 * ShiftScheduleStatus をステッパー表示用のステップ番号（1始まり）に変換する。
 *
 * ARCHIVED は PUBLISHED と同じステップ 4 として扱う（完了後のアーカイブ状態）。
 * @param status スケジュールステータス
 * @returns ステップ番号（1〜4）
 */
export function statusToStep(status: ShiftScheduleStatus): number {
  const map: Record<ShiftScheduleStatus, number> = {
    DRAFT: 1,
    COLLECTING: 2,
    ADJUSTING: 3,
    PUBLISHED: 4,
    ARCHIVED: 4,
  }
  return map[status]
}

/**
 * シフト希望をいま提出できるシフト表かを判定する（CMP-260908-2118）。
 *
 * BE の 2 つのガードと同じ規則:
 * - `ShiftRequestService#validateCollectingStatus` … status が COLLECTING でなければ不可
 * - `ShiftRequestService#validateRequestDeadline`  … requestDeadline を過ぎていれば不可
 *
 * チームのシフト表一覧（`ShiftScheduleList`）と一括入力ページ（`/my/shift-request`）の
 * 双方がこの関数を使う。条件式を各画面に散らすと片方だけ直されて食い違うため、
 * 判定はここ 1 か所に置く。
 *
 * @param schedule シフト表（一覧レスポンスに status / requestDeadline が含まれる）
 * @returns 希望を提出できるなら true
 */
export function isAcceptingShiftRequests(schedule: ShiftScheduleResponse): boolean {
  if (schedule.status.status !== 'COLLECTING') return false
  const deadline = schedule.period.requestDeadline
  if (!deadline) return true
  return dayjs().isBefore(dayjs(deadline))
}

/**
 * 変更依頼を新規に受け付けられるシフト表の状態かを判定する（CMP-261010-1432 AC-J3b）。
 *
 * 受付は COLLECTING・ADJUSTING だけ（BE の ShiftChangeRequestService#create と同じ）。PUBLISHED 以降は交代申請の管轄、
 * DRAFT は未公開のシフト表で、一般メンバーには存在ごと隠すため依頼の対象にしない（CMP-260905-1630。BE は 409 SHIFT_012）。
 * 閲覧・取り下げは受付外でもできる。作成フォームの出し分けは、一覧・/shift/{id}・直 URL のどこから来てもこの関数に揃える。
 */
export function isAcceptingChangeRequests(status: ShiftScheduleStatus): boolean {
  return status === 'COLLECTING' || status === 'ADJUSTING'
}

/**
 * 管理者の形（管理者・閲覧切替 ON の副管理者）ではない人にも PDF を出せるシフト表か。
 *
 * BE の ShiftPdfService#checkPubliclyReleasable（ShiftScheduleVisibilityPolicy#classifyByStatusName が FULL）に合わせる:
 * PUBLISHED は常に、ARCHIVED は公開日時があるときだけ FULL。DRAFT・COLLECTING・ADJUSTING と、公開日時が無い ARCHIVED は
 * 非管理者に対して 404 になる（公開状態を読ませないため）ので、PDF ボタンを出さない。
 * 状態が未取得（null）は出さない側に倒す。
 */
export function isPdfReleasableToNonPrivileged(
  status: { status: ShiftScheduleStatus, publishedAt: string | null } | null | undefined,
): boolean {
  if (!status) return false
  if (status.status === 'PUBLISHED') return true
  return status.status === 'ARCHIVED' && status.publishedAt !== null
}
