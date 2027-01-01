import type { TournamentHistoryEntry, TournamentMatchday } from '~/types/tournament'

export function validId(value: number | null | undefined): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0
}

export function entryContext(entry: TournamentHistoryEntry) {
  const { tournamentId, divisionId, participantId } = entry.identifiers ?? {}
  if (!validId(entry.organizationId) || !validId(tournamentId) || !validId(divisionId) || !validId(participantId)) return null
  return { orgId: String(entry.organizationId), tournamentId, divisionId, participantId }
}

export function ownFixtures(days: TournamentMatchday[], participantId: number | undefined) {
  if (!validId(participantId)) return []
  return days.flatMap(day => (day.matches ?? [])
    .filter(match => validId(match.id) && (match.participants?.homeParticipantId === participantId || match.participants?.awayParticipantId === participantId))
    .map(match => ({ id: match.id, day, info: match.info })))
}
