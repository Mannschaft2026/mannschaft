import { describe, expect, it } from 'vitest'
import {
  bracketRoundsFromPublic,
  hasLinkedFixtures,
  matchdayViewsFromPublic,
  matrixSourceFromPublic,
  publicSlotName,
  standingRowsFromPublic,
} from '~/utils/tournamentView'
import type { PublicMatchday, PublicMatrix, PublicStanding } from '~/types/tournament'

/**
 * CMP-261216-1827 公開ページの表示モデル（vitest）。
 *   AC-17 トーナメント表は部門の全節・全試合を出す。GROUP_KNOCKOUT は行き先で結ばれた試合がある部門だけトーナメント表
 *   AC-19 公開 DTO の日時（UTC の瞬間）は表示のタイムゾーンの日付でまとめる
 */
const labels = { tbd: 'TBD', noOpponent: 'No opponent', hiddenTeam: 'Hidden team', round: (n: number) => `R${n}` }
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

/**
 * CMP-261216-1827 確認アリシゼーション
 *   A 不戦勝（result=BYE）を「未定との予定試合」に見せない。相手の枠は「相手なし」、勝ち上がる側に不戦勝の印を付ける。
 *     勝者の太字は付けない（試合をしていない。hasDecidedResult の方針のまま）。印は勝者 ID の有無に依らず、チームのいる側に付ける
 *   B 名前を解決できないチーム（BE が displayName を null にする: 主催組織に ACTIVE 加盟していない・アーカイブ済み・削除済み・
 *     参加行が無い）は「—」ではなく中立な語（非表示のチーム）で出す。名前・ID は出さない
 */
describe('A 不戦勝（BYE）の表示モデル', () => {
  const byeRound = (m: PublicMatchday['matches']): PublicMatchday[] => [{ id: 1, name: 'SF', matchdayNumber: 1, matches: m }]

  it('節ごとの結果: BYE の試合は不戦勝と分かる印を持ち、空の枠は「未定」ではなく「相手なし」', () => {
    const [md] = matchdayViewsFromPublic(byeRound([
      { id: 1, matchNumber: 1, home: team(9), away: undefined, result: 'BYE', status: 'SCHEDULED' },
      { id: 2, matchNumber: 2, home: undefined, away: undefined, result: 'PENDING', status: 'SCHEDULED' },
    ]), labels)
    const [bye, tbd] = md!.groups[0]!.fixtures
    expect(bye).toMatchObject({ homeName: 'T9', awayName: 'No opponent', bye: true })
    // BYE でない空の枠（勝ち上がり待ち）は従来どおり未定
    expect(tbd).toMatchObject({ homeName: 'TBD', awayName: 'TBD', bye: false })
  })

  it('トーナメント表: 勝ち上がる側（チームのいる側）に不戦勝の印を付け、空の枠は「相手なし」。勝者の太字は付けない（BE の形・seed の形とも）', () => {
    for (const winnerParticipantId of [undefined, 9]) {
      const [r] = bracketRoundsFromPublic(byeRound([
        { id: 1, matchNumber: 1, home: undefined, away: team(9), winnerParticipantId, result: 'BYE', status: 'SCHEDULED' },
      ]), labels)
      expect(r!.matches[0]).toMatchObject({
        homeName: 'No opponent', awayName: 'T9', byeSide: 'away', homeWon: false, awayWon: false,
      })
    }
  })

  it('トーナメント表: BYE でない試合に不戦勝の印は無い', () => {
    const [r] = bracketRoundsFromPublic(byeRound([
      { id: 1, matchNumber: 1, home: team(1), away: undefined, result: 'PENDING', status: 'SCHEDULED' },
    ]), labels)
    expect(r!.matches[0]).toMatchObject({ homeName: 'T1', awayName: 'TBD', byeSide: null })
  })
})

describe('B 名前を解決できないチームの表示', () => {
  const hidden = { participantId: 17, displayName: undefined }

  it('試合の枠: チームはいるが名前が null なら「—」ではなく「非表示のチーム」（枠が空なら未定のまま）', () => {
    expect(publicSlotName(hidden, labels)).toBe('Hidden team')
    expect(publicSlotName({ participantId: 17, displayName: '  ' }, labels)).toBe('Hidden team')
    expect(publicSlotName(undefined, labels)).toBe('TBD')
    expect(publicSlotName(team(1), labels)).toBe('T1')
  })

  it('節ごとの結果・トーナメント表の枠も「非表示のチーム」で、参加 ID を名前に出さない', () => {
    const mds: PublicMatchday[] = [{ id: 1, name: 'SF', matchdayNumber: 1, matches: [
      { id: 1, matchNumber: 1, home: team(1), away: hidden, nextMatchId: 2 },
    ] }]
    const fx = matchdayViewsFromPublic(mds, labels)[0]!.groups[0]!.fixtures[0]!
    expect(fx.awayName).toBe('Hidden team')
    const bm = bracketRoundsFromPublic(mds, labels)[0]!.matches[0]!
    expect(bm.awayName).toBe('Hidden team')
    expect(`${fx.awayName}${bm.awayName}`).not.toContain('17')
  })

  it('順位表: 名前が null の行は「非表示のチーム」（リンクは出さない）', () => {
    const rows: PublicStanding[] = [
      { rank: 1, team: { participantId: 1, displayName: 'T1', teamSlug: 't1' } },
      { rank: 2, team: { participantId: 17, displayName: undefined, teamSlug: undefined } },
    ]
    const view = standingRowsFromPublic(rows, labels.hiddenTeam)
    expect(view.map(r => r.teamName)).toEqual(['T1', 'Hidden team'])
    expect(view[1]!.teamHref).toBeNull()
  })

  it('対戦表: 名前が null の参加枠は「非表示のチーム」', () => {
    const matrix: PublicMatrix = {
      participants: [{ participantId: 1, displayName: 'T1' }, { participantId: 17, displayName: undefined }],
      cells: {},
    }
    expect(matrixSourceFromPublic(matrix, labels.hiddenTeam).participants.map(p => p.teamName)).toEqual(['T1', 'Hidden team'])
  })
})
