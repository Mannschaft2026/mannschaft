import { describe, expect, it } from 'vitest'
import {
  canCheckInVisitorReservation,
  canCompleteVisitorReservation,
  type VisitorReservationActionContext,
} from './visitorReservationActions'

const ME = 10
const OTHER = 20

function ctx(overrides: Partial<VisitorReservationActionContext> = {}): VisitorReservationActionContext {
  return { canManage: false, currentUserId: ME, selfCheckInAllowed: true, ...overrides }
}

describe('来場者予約のチェックイン・完了ボタンの出し分け（CMP-261209-0440）', () => {
  it('予約者本人は設定 ON なら CONFIRMED でチェックイン、CHECKED_IN で完了を出す', () => {
    expect(canCheckInVisitorReservation({ status: 'CONFIRMED', reservedBy: ME }, ctx())).toBe(true)
    expect(canCompleteVisitorReservation({ status: 'CHECKED_IN', reservedBy: ME }, ctx())).toBe(true)
  })

  it('予約者本人でも設定 OFF なら出さない', () => {
    const off = ctx({ selfCheckInAllowed: false })
    expect(canCheckInVisitorReservation({ status: 'CONFIRMED', reservedBy: ME }, off)).toBe(false)
    expect(canCompleteVisitorReservation({ status: 'CHECKED_IN', reservedBy: ME }, off)).toBe(false)
  })

  it('他人の予約は、管理権限がなければ設定を問わず出さない', () => {
    for (const selfCheckInAllowed of [true, false]) {
      const c = ctx({ selfCheckInAllowed })
      expect(canCheckInVisitorReservation({ status: 'CONFIRMED', reservedBy: OTHER }, c)).toBe(false)
      expect(canCompleteVisitorReservation({ status: 'CHECKED_IN', reservedBy: OTHER }, c)).toBe(false)
    }
  })

  it('管理権限があれば設定 OFF でも他人の予約に出す', () => {
    const admin = ctx({ canManage: true, selfCheckInAllowed: false })
    expect(canCheckInVisitorReservation({ status: 'CONFIRMED', reservedBy: OTHER }, admin)).toBe(true)
    expect(canCompleteVisitorReservation({ status: 'CHECKED_IN', reservedBy: OTHER }, admin)).toBe(true)
  })

  it('状態が合わなければ誰にも出さない', () => {
    const admin = ctx({ canManage: true })
    for (const status of ['PENDING_APPROVAL', 'CHECKED_IN', 'COMPLETED', 'CANCELLED', 'REJECTED', 'NO_SHOW']) {
      expect(canCheckInVisitorReservation({ status, reservedBy: ME }, admin)).toBe(false)
      expect(canCheckInVisitorReservation({ status, reservedBy: ME }, ctx())).toBe(false)
    }
    for (const status of ['PENDING_APPROVAL', 'CONFIRMED', 'COMPLETED', 'CANCELLED', 'REJECTED', 'NO_SHOW']) {
      expect(canCompleteVisitorReservation({ status, reservedBy: ME }, admin)).toBe(false)
      expect(canCompleteVisitorReservation({ status, reservedBy: ME }, ctx())).toBe(false)
    }
  })

  it('未ログイン（currentUserId=null）なら本人扱いにしない', () => {
    const anon = ctx({ currentUserId: null })
    expect(canCheckInVisitorReservation({ status: 'CONFIRMED', reservedBy: ME }, anon)).toBe(false)
  })
})
