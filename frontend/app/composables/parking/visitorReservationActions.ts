import type { VisitorReservationResponse } from '~/types/parking'

/**
 * 来場者予約のチェックイン・完了ボタンを出すかの判定（F09.3 / CMP-261209-0440）。
 *
 * BE の認可と同じ条件で出し分ける。ADMIN / MANAGE_PARKING 保有者（canManage）は誰の予約でも操作でき、
 * それ以外は予約者本人で、かつスコープ設定 visitorSelfCheckInAllowed が true のときだけ操作できる。
 * 出し分けは導線の整理であり、認可は BE が守る。
 */
export interface VisitorReservationActionContext {
  /** ADMIN または MANAGE_PARKING 保有者か。 */
  canManage: boolean
  /** ログイン中の利用者 ID（未ログインは null）。 */
  currentUserId: number | null
  /** 駐車場設定の visitorSelfCheckInAllowed（未取得なら false を渡し、本人向けのボタンを出さない）。 */
  selfCheckInAllowed: boolean
}

type ReservationLike = Pick<VisitorReservationResponse, 'status' | 'reservedBy'>

function canOperate(reservation: ReservationLike, ctx: VisitorReservationActionContext): boolean {
  if (ctx.canManage) return true
  return (
    ctx.currentUserId != null &&
    reservation.reservedBy === ctx.currentUserId &&
    ctx.selfCheckInAllowed
  )
}

/** チェックインボタンを出すか（CONFIRMED の予約だけ）。 */
export function canCheckInVisitorReservation(
  reservation: ReservationLike,
  ctx: VisitorReservationActionContext,
): boolean {
  return reservation.status === 'CONFIRMED' && canOperate(reservation, ctx)
}

/** 完了ボタンを出すか（CHECKED_IN の予約だけ）。 */
export function canCompleteVisitorReservation(
  reservation: ReservationLike,
  ctx: VisitorReservationActionContext,
): boolean {
  return reservation.status === 'CHECKED_IN' && canOperate(reservation, ctx)
}
