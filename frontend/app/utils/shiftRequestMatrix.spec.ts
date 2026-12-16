import { describe, expect, it } from 'vitest'
import type { ShiftRequestResponse, ShiftSlotResponse } from '~/types/shift'
import {
  ADMIN_INPUT_EDITABLE_STATUSES,
  buildShiftRequestColumns,
  buildShiftRequestRowUserIds,
  findShiftRequestForColumn,
  isAdminInputRequest,
} from './shiftRequestMatrix'

function slot(id: number, slotDate: string, startTime: string, endTime: string): ShiftSlotResponse {
  return {
    id,
    time: { slotDate, startTime, endTime },
    position: { positionId: null, positionName: null },
  } as unknown as ShiftSlotResponse
}

function req(id: number, userId: number, slotId: number | null, slotDate: string,
  extra: Partial<ShiftRequestResponse> = {}): ShiftRequestResponse {
  return {
    id,
    scheduleId: 1,
    userId,
    slotId,
    slotDate,
    preference: 'PREFERRED',
    note: null,
    submittedAt: '2026-12-01T00:00:00',
    ...extra,
  } as ShiftRequestResponse
}

describe('buildShiftRequestColumns（CMP-261204-2259: 同じ日の枠を潰さない）', () => {
  it('同じ日に枠が2つあれば列も2つ立ち、開始時刻順に並ぶ', () => {
    const cols = buildShiftRequestColumns(
      [slot(11, '2026-12-10', '13:00:00', '17:00:00'), slot(10, '2026-12-10', '09:00:00', '12:00:00')],
      [],
    )
    expect(cols.map((c) => c.key)).toEqual(['slot:10', 'slot:11'])
  })

  it('日単位の希望がある日だけ「終日」列を足し、その日の枠より前・日付順に置く', () => {
    const cols = buildShiftRequestColumns(
      [slot(10, '2026-12-10', '09:00:00', '12:00:00'), slot(20, '2026-12-09', '09:00:00', '12:00:00')],
      [req(1, 5, null, '2026-12-10'), req(2, 6, null, '2026-12-10'), req(3, 5, 10, '2026-12-10')],
    )
    expect(cols.map((c) => c.key)).toEqual(['slot:20', 'day:2026-12-10', 'slot:10'])
  })

  it('枠も日単位の希望も無ければ列は空', () => {
    expect(buildShiftRequestColumns([], [])).toEqual([])
  })
})

describe('findShiftRequestForColumn', () => {
  const requests = [req(1, 5, 10, '2026-12-10'), req(2, 5, 11, '2026-12-10', { preference: 'ABSOLUTE_REST' }),
    req(3, 5, null, '2026-12-10', { preference: 'WEAK_REST' })]
  const cols = buildShiftRequestColumns(
    [slot(10, '2026-12-10', '09:00:00', '12:00:00'), slot(11, '2026-12-10', '13:00:00', '17:00:00')], requests)

  it('同じ日の2枠は枠 ID で別々の希望を引く（日付で潰さない）', () => {
    const am = cols.find((c) => c.key === 'slot:10')!
    const pm = cols.find((c) => c.key === 'slot:11')!
    expect(findShiftRequestForColumn(requests, 5, am)?.id).toBe(1)
    expect(findShiftRequestForColumn(requests, 5, pm)?.id).toBe(2)
  })

  it('終日列は枠に紐付かない希望だけを引く', () => {
    const day = cols.find((c) => c.kind === 'day')!
    expect(findShiftRequestForColumn(requests, 5, day)?.id).toBe(3)
  })

  it('他のメンバーの希望は引かない', () => {
    expect(findShiftRequestForColumn(requests, 99, cols[0]!)).toBeNull()
  })
})

describe('buildShiftRequestRowUserIds', () => {
  it('未提出のメンバーも行に並べ、SUPPORTER/GUEST は名簿側から除き、名簿に無い提出者は末尾に置く', () => {
    const ids = buildShiftRequestRowUserIds(
      [req(1, 7, 10, '2026-12-10'), req(2, 99, 10, '2026-12-10')],
      [
        { userId: 5, roleName: 'ADMIN' },
        { userId: 6, roleName: 'SUPPORTER' },
        { userId: 7, roleName: 'MEMBER' },
        { userId: 8, roleName: 'GUEST' },
      ],
      ['SUPPORTER', 'GUEST'],
    )
    expect(ids).toEqual([5, 7, 99])
  })
})

describe('isAdminInputRequest / ADMIN_INPUT_EDITABLE_STATUSES', () => {
  it('inputSource が ADMIN のときだけ管理者入力', () => {
    expect(isAdminInputRequest(req(1, 5, 10, '2026-12-10', { inputSource: 'ADMIN' }))).toBe(true)
    expect(isAdminInputRequest(req(1, 5, 10, '2026-12-10', { inputSource: 'SELF' }))).toBe(false)
    expect(isAdminInputRequest(req(1, 5, 10, '2026-12-10'))).toBe(false)
    expect(isAdminInputRequest(null)).toBe(false)
  })

  it('入力できるのは受付中・調整中だけ（BE の状態ガードと同じ）', () => {
    expect([...ADMIN_INPUT_EDITABLE_STATUSES]).toEqual(['COLLECTING', 'ADJUSTING'])
  })
})
