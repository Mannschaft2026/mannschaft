import { describe, expect, expectTypeOf, it } from 'vitest'
import type { TimetableTerm } from '../../../app/types/timetable'

describe('学期の応答型', () => {
  it('BE の scope を持ち、旧 scopeType を持たない', () => {
    expectTypeOf<TimetableTerm>().toHaveProperty('scope').toEqualTypeOf<'TEAM' | 'ORGANIZATION'>()
    expectTypeOf<TimetableTerm>().not.toHaveProperty('scopeType')
    const term: TimetableTerm = {
      id: 1, name: '1学期', startDate: '2026-04-01', endDate: '2026-07-31', scope: 'TEAM',
    }
    expect(term.scope).toBe('TEAM')
    expect(Object.keys(term)).not.toContain('scopeType')
  })
})
