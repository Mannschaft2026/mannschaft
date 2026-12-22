import type { ShiftRequestResponse, ShiftSlotResponse } from '~/types/shift'

/**
 * 管理者用の希望マトリクスの列（CMP-261204-2259）。
 *
 * 同じ日に枠が複数あるときに日付で潰すと、片方の枠の希望しか見えず、どの枠の希望を直したのかも分からない。
 * そのため列は **枠ごと** に立てる。枠に紐付かない日単位の希望（`slotId = null`）が出ている日だけ、
 * その日の「終日」列を足す。
 */
export type ShiftRequestMatrixColumn =
  | { kind: 'slot'; key: string; slotDate: string; slotId: number; startTime: string; endTime: string }
  | { kind: 'day'; key: string; slotDate: string; slotId: null }

/** 列を日付順・枠の開始時刻順に並べる。日単位の列はその日の枠より前に置く。 */
export function buildShiftRequestColumns(
  slots: readonly ShiftSlotResponse[],
  requests: readonly ShiftRequestResponse[],
): ShiftRequestMatrixColumn[] {
  const columns: ShiftRequestMatrixColumn[] = slots.map((s) => ({
    kind: 'slot',
    key: `slot:${s.id}`,
    slotDate: s.time.slotDate,
    slotId: s.id,
    startTime: s.time.startTime,
    endTime: s.time.endTime,
  }))
  const dayDates = new Set(requests.filter((r) => r.slotId === null).map((r) => r.slotDate))
  for (const date of dayDates) {
    columns.push({ kind: 'day', key: `day:${date}`, slotDate: date, slotId: null })
  }
  return columns.sort((a, b) => {
    if (a.slotDate !== b.slotDate) return a.slotDate < b.slotDate ? -1 : 1
    if (a.kind !== b.kind) return a.kind === 'day' ? -1 : 1
    if (a.kind === 'slot' && b.kind === 'slot' && a.startTime !== b.startTime) {
      return a.startTime < b.startTime ? -1 : 1
    }
    return 0
  })
}

/** その列（枠 or 日単位）に対するメンバーの希望。枠の列は枠 ID、日単位の列は日付で引く。 */
export function findShiftRequestForColumn(
  requests: readonly ShiftRequestResponse[],
  userId: number,
  column: ShiftRequestMatrixColumn,
): ShiftRequestResponse | null {
  return requests.find((r) => r.userId === userId
    && (column.kind === 'slot'
      ? r.slotId === column.slotId
      : r.slotId === null && r.slotDate === column.slotDate)) ?? null
}

/**
 * マトリクスの行（メンバー）。希望を出した人に加えて、まだ出していないメンバーも並べる
 * （管理者が未提出のメンバーの希望を入力できるように）。並びはメンバー一覧の順、名簿に無い提出者は末尾。
 * シフト希望を出せない所属（SUPPORTER / GUEST）は名簿側から除く（BE も希望の入力を拒否する）。
 */
export function buildShiftRequestRowUserIds(
  requests: readonly Pick<ShiftRequestResponse, 'userId'>[],
  members: readonly { userId: number; roleName: string }[],
  unreadableRoles: readonly string[],
): number[] {
  const ids: number[] = []
  const seen = new Set<number>()
  for (const m of members) {
    if (unreadableRoles.includes(m.roleName) || seen.has(m.userId)) continue
    seen.add(m.userId)
    ids.push(m.userId)
  }
  for (const r of requests) {
    if (seen.has(r.userId)) continue
    seen.add(r.userId)
    ids.push(r.userId)
  }
  return ids
}

/** 管理者がメンバーの希望を入力・変更・削除できるシフト表の状態（BE の状態ガードと同じ。正本は BE）。 */
export const ADMIN_INPUT_EDITABLE_STATUSES: readonly string[] = ['COLLECTING', 'ADJUSTING']

/** 管理者が入力した希望か。 */
export function isAdminInputRequest(request: Pick<ShiftRequestResponse, 'inputSource'> | null | undefined): boolean {
  return request?.inputSource === 'ADMIN'
}
