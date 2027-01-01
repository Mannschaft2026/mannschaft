import { describe, expect, it } from 'vitest'
import { entryContext, ownFixtures } from '../../../app/utils/teamTournamentEntry'

describe('チーム大会参加の導線', () => {
  it('必要な識別子が揃う場合だけ節を取得する', () => {
    expect(entryContext({ organizationId: 9, identifiers: { tournamentId: 12, divisionId: 13, participantId: 14 } })).toEqual({ orgId: '9', tournamentId: 12, divisionId: 13, participantId: 14 })
    expect(entryContext({ organizationId: 9, identifiers: { tournamentId: 12, divisionId: 13 } })).toBeNull()
    expect(entryContext({ organizationId: 0, identifiers: { tournamentId: 12, divisionId: 13, participantId: 14 } })).toBeNull()
  })
  it('複数節から自チームのホーム・アウェイだけを抽出し無効なIDを除く', () => {
    const days = [
      { id: 1, divisionId: 13, matchdayNumber: 1, name: '第1節', scheduledDate: null, status: 'SCHEDULED', matches: [
        { id: 31, participants: { homeParticipantId: 14, awayParticipantId: 15 } },
        { id: 32, participants: { homeParticipantId: 16, awayParticipantId: 17 } },
      ] },
      { id: 2, divisionId: 13, matchdayNumber: 2, name: '第2節', scheduledDate: null, status: 'SCHEDULED', matches: [
        { id: 33, participants: { homeParticipantId: 15, awayParticipantId: 14 } },
        { id: 0, participants: { homeParticipantId: 14 } },
        { id: 34 },
      ] },
    ]
    expect(ownFixtures(days, 14).map(x => x.id)).toEqual([31, 33])
    expect(ownFixtures(days, undefined)).toEqual([])
  })
})
