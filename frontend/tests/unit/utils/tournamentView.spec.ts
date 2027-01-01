import { describe, expect, it } from 'vitest'
import { bracketRoundsFromPublic, hasLinkedFixtures, matchdayViewsFromPublic } from '~/utils/tournamentView'
import type { PublicMatchday } from '~/types/tournament'

/**
 * CMP-261216-1827 公開ページの表示モデル（vitest）。
 *   AC-17 トーナメント表は部門の全節・全試合を出す。GROUP_KNOCKOUT は行き先で結ばれた試合がある部門だけトーナメント表
 *   AC-19 公開 DTO の日時（UTC の瞬間）は表示のタイムゾーンの日付でまとめる
 */
const labels = { tbd: 'TBD', round: (n: number) => `R${n}` }
const team = (id: number) => ({ participantId: id, displayName: `T${id}` })

describe('bracketRoundsFromPublic / hasLinkedFixtures', () => {
  const knockout: PublicMatchday[] = [
    { id: 3, name: '決勝', matchdayNumber: 2, matches: [
      { id: 31, matchNumber: 2, home: team(3), away: team(4) }, // 3 位決定戦（行き先も参照も無い）
      { id: 30, matchNumber: 1, home: team(1), away: team(2) },
    ] },
    { id: 2, name: '準決勝', matchdayNumber: 1, matches: [
      { id: 20, matchNumber: 1, home: team(1), away: team(3), nextMatchId: 30 },
      { id: 21, matchNumber: 2, home: team(2), away: team(4), nextMatchId: 30 },
    ] },
  ]
  const league: PublicMatchday[] = [
    { id: 1, name: '第1節', matchdayNumber: 1, matches: [{ id: 10, matchNumber: 1, home: team(1), away: team(2) }] },
  ]

  it('AC-17 部門の全節を節番号順・全試合を試合番号順に出す（行き先の無い 3 位決定戦も落とさない）', () => {
    const rounds = bracketRoundsFromPublic(knockout, labels)
    expect(rounds.map(r => r.title)).toEqual(['準決勝', '決勝'])
    expect(rounds[1]!.matches.map(m => m.id)).toEqual([30, 31])
  })

  it('AC-17 行き先で結ばれた試合がある部門だけをトーナメント表の部門とみなす（GROUP_KNOCKOUT の部門ごとの出し分け）', () => {
    expect(hasLinkedFixtures(knockout)).toBe(true)
    expect(hasLinkedFixtures(league)).toBe(false)
    expect(hasLinkedFixtures([])).toBe(false)
  })
})

describe('matchdayViewsFromPublic', () => {
  it('AC-19 UTC で日をまたぐ同じ日（日本時間）の試合を一つのまとまりにする', () => {
    const md: PublicMatchday = { id: 1, name: '第1節', matchdayNumber: 1, matches: [
      { id: 1, venue: 'A', scheduledDatetime: '2026-12-01T23:00:00Z', home: team(1), away: team(2) },
      { id: 2, venue: 'A', scheduledDatetime: '2026-12-02T01:00:00Z', home: team(3), away: team(4) },
    ] }
    const jstDay = (iso: string) => new Date(new Date(iso).getTime() + 9 * 3600_000).toISOString().slice(0, 10)
    const [view] = matchdayViewsFromPublic([md], { ...labels, dayKey: jstDay })
    expect(view!.groups).toHaveLength(1)
    expect(view!.groups[0]!.fixtures.map(f => f.id)).toEqual([1, 2])
    // 既定（UTC の日付）だと 2 つに分かれる
    expect(matchdayViewsFromPublic([md], labels)[0]!.groups).toHaveLength(2)
  })
})

describe('bracketRoundsFromPublic の勝者の強調（CMP-261216-1827 アリシゼーション ④）', () => {
  const round = (m: PublicMatchday['matches']): PublicMatchday[] => [{ id: 1, name: 'SF', matchdayNumber: 1, matches: m }]

  it('BYE（相手がいない枠）: BE の生成の形（result=BYE・勝者なし）は勝ちにしない', () => {
    const [r] = bracketRoundsFromPublic(round([
      { id: 1, matchNumber: 1, home: team(9), away: undefined, result: 'BYE', status: 'SCHEDULED' },
    ]), labels)
    expect(r!.matches[0]).toMatchObject({ homeWon: false, awayWon: false })
  })

  it('BYE（相手がいない枠）: 勝ち上がる側の勝者 ID が入っていても（実機検証の seed の形）点数が無いので勝ちにしない', () => {
    const [r] = bracketRoundsFromPublic(round([
      { id: 1, matchNumber: 1, home: team(9), away: undefined, winnerParticipantId: 9, result: 'BYE', status: 'SCHEDULED' },
    ]), labels)
    expect(r!.matches[0]).toMatchObject({ homeWon: false, awayWon: false })
  })

  it('点数の無い未戦の試合は勝者 ID が入っていても勝ちにしない', () => {
    const [r] = bracketRoundsFromPublic(round([
      { id: 1, matchNumber: 1, home: team(1), away: team(2), winnerParticipantId: 2, result: 'PENDING', status: 'SCHEDULED' },
    ]), labels)
    expect(r!.matches[0]).toMatchObject({ homeWon: false, awayWon: false })
  })

  it('点数のある試合・不戦勝の結果がある試合は勝者を勝ちにする', () => {
    const [r] = bracketRoundsFromPublic(round([
      { id: 1, matchNumber: 1, home: team(1), away: team(2), winnerParticipantId: 1, homeScore: 2, awayScore: 0, result: 'HOME_WIN', status: 'COMPLETED' },
      { id: 2, matchNumber: 2, home: team(3), away: team(4), winnerParticipantId: 4, result: 'FORFEIT_AWAY_WIN', status: 'COMPLETED' },
    ]), labels)
    expect(r!.matches[0]).toMatchObject({ homeWon: true, awayWon: false })
    expect(r!.matches[1]).toMatchObject({ homeWon: false, awayWon: true })
  })
})
