import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  SHIFT_SCHEDULE_TRANSITIONS,
  allowedShiftScheduleTransitions,
  canTransitionShiftSchedule,
  isBackwardShiftScheduleTransition,
  shiftScheduleTransitionLabelKey,
} from '~/utils/shiftStatusTransition'
import type { ShiftScheduleStatus } from '~/types/shift'
import jaShift from '~/locales/ja/shift.json'

/**
 * CMP-260910-1812: FE の遷移表が BE の遷移表と一致することを固定する。
 * 一致していないと、画面に出したボタンが BE で 409（SHIFT_012）になる／許可された遷移の導線が欠ける。
 */
const STATUSES: ShiftScheduleStatus[] = ['DRAFT', 'COLLECTING', 'ADJUSTING', 'PUBLISHED', 'ARCHIVED']

const BE_STATUS_PATH = resolve(
  __dirname,
  '../../../../backend/src/main/java/com/mannschaft/app/shift/ShiftScheduleStatus.java',
)

/** BE の `map.put(FROM, EnumSet.of(A, B))` / `EnumSet.noneOf(...)` から遷移表を抜き出す。 */
function readBackendTransitions(): Record<string, string[]> {
  const src = readFileSync(BE_STATUS_PATH, 'utf-8')
  const table: Record<string, string[]> = {}
  for (const m of src.matchAll(/map\.put\((\w+),\s*EnumSet\.(of|noneOf)\(([^)]*)\)\)/g)) {
    table[m[1]!] = m[2] === 'noneOf' ? [] : m[3]!.split(',').map(s => s.trim()).filter(Boolean)
  }
  return table
}

describe('シフト表の遷移表（CMP-260910-1812）', () => {
  it('BE の ShiftScheduleStatus の遷移表と全状態で一致する', () => {
    const be = readBackendTransitions()
    expect(Object.keys(be).sort()).toEqual([...STATUSES].sort())
    for (const from of STATUSES) {
      expect([...SHIFT_SCHEDULE_TRANSITIONS[from]].sort(), from).toEqual([...be[from]!].sort())
    }
  })

  it.each([
    ['DRAFT', 'COLLECTING', true],
    ['DRAFT', 'ARCHIVED', false],
    ['COLLECTING', 'ADJUSTING', true],
    ['ADJUSTING', 'PUBLISHED', true],
    ['ADJUSTING', 'COLLECTING', true],
    ['ADJUSTING', 'DRAFT', false],
    ['COLLECTING', 'DRAFT', false],
    ['PUBLISHED', 'ADJUSTING', true],
    ['PUBLISHED', 'COLLECTING', false],
    ['PUBLISHED', 'ARCHIVED', true],
    ['ARCHIVED', 'PUBLISHED', false],
    ['PUBLISHED', 'PUBLISHED', false],
  ] as const)('%s → %s は %s', (from, to, allowed) => {
    expect(canTransitionShiftSchedule(from, to)).toBe(allowed)
  })

  it('前進を先、後戻りを後に並べる', () => {
    expect(allowedShiftScheduleTransitions('ADJUSTING')).toEqual(['PUBLISHED', 'COLLECTING'])
    expect(allowedShiftScheduleTransitions('PUBLISHED')).toEqual(['ARCHIVED', 'ADJUSTING'])
    expect(allowedShiftScheduleTransitions('ARCHIVED')).toEqual([])
  })

  it('後戻りの判定と文言キー', () => {
    expect(isBackwardShiftScheduleTransition('PUBLISHED', 'ADJUSTING')).toBe(true)
    expect(isBackwardShiftScheduleTransition('COLLECTING', 'ADJUSTING')).toBe(false)
    expect(shiftScheduleTransitionLabelKey('PUBLISHED', 'ADJUSTING')).toBe('shift.detail.unpublish')
    expect(shiftScheduleTransitionLabelKey('COLLECTING', 'ADJUSTING')).toBe('shift.detail.startAdjusting')
    expect(isBackwardShiftScheduleTransition('ADJUSTING', 'COLLECTING')).toBe(true)
    expect(shiftScheduleTransitionLabelKey('ADJUSTING', 'COLLECTING')).toBe('shift.detail.backToCollecting')
    expect(shiftScheduleTransitionLabelKey('DRAFT', 'COLLECTING')).toBe('shift.detail.startCollecting')
  })

  it('許可された全遷移の文言キーがロケールに存在する', () => {
    const detail = (jaShift as { shift: { detail: Record<string, string> } }).shift.detail
    for (const from of STATUSES) {
      for (const to of allowedShiftScheduleTransitions(from)) {
        const key = shiftScheduleTransitionLabelKey(from, to)
        expect(detail[key.replace('shift.detail.', '')], key).toBeTruthy()
      }
    }
  })
})
