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

/**
 * BE の遷移表にあるが、汎用の遷移 API（POST /transition）では実行できず、専用 API でだけ行う遷移（CMP-261203-1211）。
 * アーカイブ解除（ARCHIVED → PUBLISHED）は期限・公開履歴の検査を迂回させないため専用の `POST /unarchive` だけが行い、
 * 汎用の遷移 API は 409（SHIFT_012）で拒否する。FE の汎用遷移表には載せない（載せるとボタンが 409 になる）。
 * ここに足す遷移は、専用 API と画面の導線があるものだけにすること。
 */
const DEDICATED_API_TRANSITIONS: ReadonlyArray<readonly [ShiftScheduleStatus, ShiftScheduleStatus]> = [
  ['ARCHIVED', 'PUBLISHED'],
]

describe('シフト表の遷移表（CMP-260910-1812）', () => {
  it('BE の ShiftScheduleStatus の遷移表と全状態で一致する（専用 API の遷移を除く）', () => {
    const be = readBackendTransitions()
    expect(Object.keys(be).sort()).toEqual([...STATUSES].sort())
    for (const from of STATUSES) {
      const generic = be[from]!.filter(to => !DEDICATED_API_TRANSITIONS.some(([f, t]) => f === from && t === to))
      expect([...SHIFT_SCHEDULE_TRANSITIONS[from]].sort(), from).toEqual([...generic].sort())
    }
  })

  it('専用 API の遷移（アーカイブ解除）は BE の遷移表に実在し、FE の汎用表には載せない', () => {
    const be = readBackendTransitions()
    for (const [from, to] of DEDICATED_API_TRANSITIONS) {
      expect(be[from], `${from} → ${to}`).toContain(to)
      expect(SHIFT_SCHEDULE_TRANSITIONS[from], `${from} → ${to}`).not.toContain(to)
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
