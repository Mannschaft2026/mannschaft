import type { ShiftScheduleResponse } from '~/types/shift'
import { ymdToUtcDate } from '~/utils/localDate'

/**
 * F03.5 シフト表のアーカイブ解除（CMP-261203-1211）の事前判定とエラー解釈。
 *
 * 最終判定は BE（`ShiftScheduleService#unarchive`）。ここは「押す前に理由を見せる」ための写しで、
 * BE の規則（docs/features/F03.5_shift/03_business_logic.md「アーカイブ解除」）と一致させる。
 * - 一度も公開されていない（`publishedAt` が null）→ SHIFT_052
 * - 期間終了（`endDate`）から7日を過ぎた（`endDate >= today(JST) - 7` を満たさない）→ SHIFT_051
 */

/** 期間終了からアーカイブ解除できる日数。BE の `ShiftArchivePolicy.ARCHIVE_AFTER_DAYS` と一致させる。 */
export const SHIFT_UNARCHIVE_GRACE_DAYS = 7

/** BE のサーバー基準日（`today(JST)`）。 */
const SERVER_TIME_ZONE = 'Asia/Tokyo'

const DAY_MS = 24 * 60 * 60 * 1000

/** アーカイブ解除できない理由。null のときは解除できる。 */
export type ShiftUnarchiveBlockReason = 'NEVER_PUBLISHED' | 'PERIOD_EXPIRED'

/** 瞬間を JST の暦日 `yyyy-MM-dd` にする（端末 TZ に依存しない）。 */
export function todayInServerZone(now: Date = new Date()): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: SERVER_TIME_ZONE,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(now)
  const pick = (type: string) => parts.find(p => p.type === type)?.value ?? ''
  return `${pick('year')}-${pick('month')}-${pick('day')}`
}

/**
 * ARCHIVED のシフト表をいま解除できない理由。解除できるなら null。
 * 7日前の日ちょうどまでは解除できる（BE と同じ境界）。
 *
 * @param schedule 対象のシフト表
 * @param now 現在時刻（テスト用に差し替え可能）
 */
export function shiftUnarchiveBlockReason(
  schedule: Pick<ShiftScheduleResponse, 'period' | 'status'>,
  now: Date = new Date(),
): ShiftUnarchiveBlockReason | null {
  if (!schedule.status.publishedAt) return 'NEVER_PUBLISHED'
  const end = ymdToUtcDate(schedule.period.endDate)
  const today = ymdToUtcDate(todayInServerZone(now))
  // 日付が読めないときは事前判定で止めず BE の判定に任せる（拒否されればエラーを見せる）。
  if (!end || !today) return null
  const daysSinceEnd = Math.round((today.getTime() - end.getTime()) / DAY_MS)
  return daysSinceEnd > SHIFT_UNARCHIVE_GRACE_DAYS ? 'PERIOD_EXPIRED' : null
}

/** アーカイブ解除の BE 拒否（409）の種別。 */
export type ShiftUnarchiveErrorKind = 'periodExpired' | 'neverPublished'

interface ApiErrorShape {
  statusCode?: number
  data?: { error?: { code?: string } }
}

/**
 * アーカイブ解除 API のエラーが期限切れ（409 SHIFT_051）・未公開（409 SHIFT_052）なら種別を返す。
 * それ以外（SHIFT_012・SHIFT_047・権限など）は null を返し、呼び出し側が通常のエラー処理へ回す。
 */
export function parseShiftUnarchiveError(error: unknown): ShiftUnarchiveErrorKind | null {
  const apiError = error as ApiErrorShape | null | undefined
  if (apiError?.statusCode !== 409) return null
  const code = apiError.data?.error?.code
  if (code === 'SHIFT_051') return 'periodExpired'
  if (code === 'SHIFT_052') return 'neverPublished'
  return null
}

/**
 * 状態遷移・アーカイブ解除 API が「現在の状態では実行できない」（409 SHIFT_012）と拒んだか。
 * 他の画面や別の管理者が先に状態を変えたことを意味するので、呼び出し側は表示を読み直す。
 */
export function isShiftStatusConflict(error: unknown): boolean {
  const apiError = error as ApiErrorShape | null | undefined
  return apiError?.statusCode === 409 && apiError.data?.error?.code === 'SHIFT_012'
}
