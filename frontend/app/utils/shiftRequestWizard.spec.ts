import { describe, expect, it } from 'vitest'
import type {
  AvailabilityDefaultResponse,
  ShiftRequestResponse,
  ShiftSlotResponse,
} from '~/types/shift'
import {
  buildInitialDraftState,
  isShiftRequestDraftDirty,
  parseShiftRequestWizardQuery,
  serializeShiftRequestDraftState,
  shiftRequestDraftKey,
  shiftRequestWizardQuery,
} from './shiftRequestWizard'

function slot(id: number, slotDate: string): ShiftSlotResponse {
  return {
    id,
    time: { slotDate, startTime: '09:00:00', endTime: '12:00:00' },
    position: { positionId: null, positionName: null },
  } as unknown as ShiftSlotResponse
}

function request(id: number, slotId: number, preference: ShiftRequestResponse['preference'], note: string | null = null): ShiftRequestResponse {
  return { id, scheduleId: 5, slotId, preference, note } as unknown as ShiftRequestResponse
}

describe('parseShiftRequestWizardQuery: 履歴（URL）から段階と対象を解決する（CMP-260905-1631）', () => {
  it('クエリなしはチーム選択', () => {
    expect(parseShiftRequestWizardQuery({})).toEqual({ step: 'team-select' })
  })

  it('step=schedule と teamId でシフト表選択', () => {
    expect(parseShiftRequestWizardQuery({ step: 'schedule', teamId: '3' })).toEqual({ step: 'schedule-select', teamId: 3 })
  })

  it('通知リンクと同じ teamId + scheduleId（step なし）は希望入力', () => {
    expect(parseShiftRequestWizardQuery({ teamId: '3', scheduleId: '5' })).toEqual({ step: 'slot-fill', teamId: 3, scheduleId: 5 })
  })

  it('step=preview と両 ID で確認', () => {
    expect(parseShiftRequestWizardQuery({ step: 'preview', teamId: '3', scheduleId: '5' })).toEqual({ step: 'preview', teamId: 3, scheduleId: 5 })
  })

  it.each([
    [{ step: 'unknown', teamId: '3', scheduleId: '5' }],
    [{ step: 'preview', teamId: '3' }],
    [{ step: 'preview', scheduleId: '5' }],
    [{ step: 'schedule' }],
    [{ step: 'schedule', teamId: '0' }],
    [{ teamId: '3' }],
    [{ scheduleId: '5' }],
    [{ teamId: 'abc', scheduleId: '5' }],
    [{ teamId: '3', scheduleId: '-1' }],
    [{ teamId: ['3', '4'], scheduleId: '5' }],
  ])('不明な段階・ID の欠落・不正な ID は invalid（確認・送信へ進ませない）: %o', (query) => {
    expect(parseShiftRequestWizardQuery(query)).toEqual({ step: 'invalid' })
  })

  it('段階からクエリを作ると、解析で同じ段階に戻る（往復一致）', () => {
    const targets = [
      { step: 'team-select' },
      { step: 'schedule-select', teamId: 3 },
      { step: 'slot-fill', teamId: 3, scheduleId: 5 },
      { step: 'preview', teamId: 3, scheduleId: 5 },
    ] as const
    for (const target of targets) {
      expect(parseShiftRequestWizardQuery(shiftRequestWizardQuery(target))).toEqual(target)
    }
  })

  it('履歴のクエリに入力本文（希望・メモ）を含めない', () => {
    const query = shiftRequestWizardQuery({ step: 'preview', teamId: 3, scheduleId: 5 })
    expect(Object.keys(query).sort()).toEqual(['scheduleId', 'step', 'teamId'])
  })
})

describe('shiftRequestDraftKey: 下書きは利用者・チーム・シフト表ごとに分ける', () => {
  it('利用者・チーム・シフト表のどれかが違えば別のキーになる', () => {
    const base = shiftRequestDraftKey(1, 3, 5)
    expect(shiftRequestDraftKey(2, 3, 5)).not.toBe(base)
    expect(shiftRequestDraftKey(1, 4, 5)).not.toBe(base)
    expect(shiftRequestDraftKey(1, 3, 6)).not.toBe(base)
    expect(shiftRequestDraftKey(1, 3, 5)).toBe(base)
  })
})

describe('下書きの初期値と変更判定', () => {
  const slots = [slot(11, '2026-12-07'), slot(12, '2026-12-07'), slot(13, '2026-12-08')]
  const defaults = [{ dayOfWeek: 2, preference: 'AVAILABLE' }] as unknown as AvailabilityDefaultResponse[]

  it('初期値: 提出済み > 曜日既定 > できれば休み。同じ日の2枠は枠ごとに別の値を持つ', () => {
    const state = buildInitialDraftState(slots, [request(101, 12, 'PREFERRED', 'メモ')], defaults, 'STRONG_REST')
    expect(state.preferences.get(11)).toBe('STRONG_REST')
    expect(state.preferences.get(12)).toBe('PREFERRED')
    expect(state.notes.get(12)).toBe('メモ')
    expect(state.preferences.get(13)).toBe('AVAILABLE')
    expect([...state.touched]).toEqual([12])
    expect([...state.defaultApplied]).toEqual([13])
  })

  it('初期値のままなら未変更。並び順の違いでは変更扱いにしない', () => {
    const state = buildInitialDraftState(slots, [], [], 'STRONG_REST')
    const baseline = serializeShiftRequestDraftState(slots, state)
    const reordered = {
      ...state,
      preferences: new Map([...state.preferences].reverse()),
    }
    expect(isShiftRequestDraftDirty({ slots, baseline, ...reordered })).toBe(false)
  })

  it('初期値と同じ値を明示選択した枠は入力済みとして変更扱いになる', () => {
    const state = buildInitialDraftState(slots, [], [], 'STRONG_REST')
    const baseline = serializeShiftRequestDraftState(slots, state)
    state.touched.add(11)
    expect(isShiftRequestDraftDirty({ slots, baseline, ...state })).toBe(true)
  })

  it('メモの空文字と未設定は同じ扱い。中身を書けば変更扱い', () => {
    const state = buildInitialDraftState(slots, [], [], 'STRONG_REST')
    const baseline = serializeShiftRequestDraftState(slots, state)
    state.notes.set(11, '')
    expect(isShiftRequestDraftDirty({ slots, baseline, ...state })).toBe(false)
    state.notes.set(11, '夜可')
    expect(isShiftRequestDraftDirty({ slots, baseline, ...state })).toBe(true)
  })
})
