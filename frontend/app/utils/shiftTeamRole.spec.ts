import { describe, expect, it } from 'vitest'
import { filterShiftReadableTeams, isShiftReadableRole } from './shiftTeamRole'

describe('shiftTeamRole', () => {
  it('SUPPORTER と GUEST はシフトを参照できない', () => {
    expect(isShiftReadableRole('SUPPORTER')).toBe(false)
    expect(isShiftReadableRole('GUEST')).toBe(false)
  })

  it('MEMBER・副管理者・管理者は参照できる', () => {
    for (const role of ['MEMBER', 'DEPUTY_ADMIN', 'ADMIN']) {
      expect(isShiftReadableRole(role)).toBe(true)
    }
  })

  it('一覧から SUPPORTER / GUEST のチームを除き、MEMBER のチームは残す', () => {
    const teams = [
      { id: 1, role: 'MEMBER' },
      { id: 2, role: 'SUPPORTER' },
      { id: 3, role: 'GUEST' },
    ]
    expect(filterShiftReadableTeams(teams).map((team) => team.id)).toEqual([1])
  })
})
