import { describe, expect, it } from 'vitest'
import { bracketRoundsFromPublic, matchdayViewsFromPublic } from '~/utils/tournamentView'
import type { PublicMatchday } from '~/types/tournament'

/**
 * CMP-261216-1827 公開ページの表示モデル（vitest）。
 *   AC-17 GROUP_KNOCKOUT のトーナメント表はグループ戦を除き、決勝トーナメントの節以降を（行き先の無い 3 位決定戦も）出す
 *   AC-19 公開 DTO の日時（UTC の瞬間）は表示のタイムゾーンの日付でまとめる
 */
const labels = { tbd: 'TBD', round: (n: number) => `R${n}` }
const team = (id: number) => ({ participantId: id, displayName: `T${id}` })

describe('bracketRoundsFromPublic', () => {
  const matchdays: PublicMatchday[] = [
    { id: 1, name: 'グループ第1節', matchdayNumber: 1, matches: [{ id: 10, matchNumber: 1, home: team(1), away: team(2), nextMatchId: undefined }] },
    { id: 2, name: '準決勝', matchdayNumber: 2, matches: [
      { id: 20, matchNumber: 1, home: team(1), away: team(3), nextMatchId: 30 },
      { id: 21, matchNumber: 2, home: team(2), away: team(4), nextMatchId: 30 },
    ] },
    { id: 3, name: '決勝', matchdayNumber: 3, matches: [
      { id: 30, matchNumber: 1, home: team(1), away: team(2) },
      { id: 31, matchNumber: 2, home: team(3), away: team(4) }, // 3 位決定戦（行き先も参照も無い）
    ] },
  ]

  it('AC-17 GROUP_KNOCKOUT はグループ戦の節を除き、決勝トーナメントの節以降の全試合を出す（3 位決定戦を落とさない）', () => {
    const rounds = bracketRoundsFromPublic(matchdays, { ...labels, onlyLinked: true })
    expect(rounds.map(r => r.title)).toEqual(['準決勝', '決勝'])
    expect(rounds[1]!.matches.map(m => m.id)).toEqual([30, 31])
  })

  it('AC-17 KNOCKOUT は全節を出す', () => {
    expect(bracketRoundsFromPublic(matchdays, { ...labels, onlyLinked: false })).toHaveLength(3)
  })

  it('AC-19 GROUP_KNOCKOUT で行き先の無い試合だけなら空（決勝トーナメントを見分けられない）', () => {
    expect(bracketRoundsFromPublic([matchdays[0]!], { ...labels, onlyLinked: true })).toEqual([])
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
