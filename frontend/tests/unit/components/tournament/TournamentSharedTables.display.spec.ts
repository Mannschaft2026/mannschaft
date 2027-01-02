import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import TournamentMatchdayResults from '~/components/tournament/TournamentMatchdayResults.vue'
import TournamentStandingsTable from '~/components/tournament/TournamentStandingsTable.vue'
import TournamentBracket from '~/components/tournament/TournamentBracket.vue'
import type { BracketRoundView, MatchdayView, StandingRowView } from '~/utils/tournamentView'

/**
 * CMP-261216-1827 アリシゼーションで見つかった大会の表の表示の欠陥（vitest。テスト環境の UI 言語は en）。
 *
 *   ① 試合結果の札: スマホ幅でも両チームの名前を切らずに全文出す（truncate で「CMP1827公…」にしない）
 *   ② 順位表: 見出しは折り返さず（略記）、略記には正式名（abbr の title と読み上げ用の全文）と凡例がある。
 *      チーム名の列は横に送っても残る（固定列）
 *   ③ トーナメント表: 列は空いた幅を使い、チーム名を切らずに全文出す
 *   ⑥ 未戦の試合で状態の文言（Scheduled）を得点の位置と右の札で二度出さない
 */

const LONG_A = 'CMP1827公開チームA（テスト）'
const LONG_B = 'CMP1827非公開加盟チーム（テスト）'

const matchdays: MatchdayView[] = [{
  key: 1,
  title: 'Round 1',
  groups: [{
    key: 'g1',
    venue: null,
    date: null,
    fixtures: [
      { id: 1, homeName: LONG_A, homeHref: '/public/teams/a', awayName: LONG_B, homeScore: 3, awayScore: 1, status: 'COMPLETED' },
      { id: 2, homeName: LONG_B, awayName: 'TBD', homeScore: null, awayScore: null, status: 'SCHEDULED' },
    ],
  }],
}]

describe('① 試合結果の札（TournamentMatchdayResults）', () => {
  it('両チームの名前を切り詰めず全文を出す（折り返す）', async () => {
    const w = await mountSuspended(TournamentMatchdayResults, { props: { matchdays } })
    const names = w.findAll('[data-testid="fixture-team-name"]')
    expect(names.map(n => n.text())).toEqual([LONG_A, LONG_B, LONG_B, 'TBD'])
    for (const n of names) {
      expect(n.classes()).not.toContain('truncate')
      expect(n.classes()).toContain('break-words')
    }
  })

  it('⑥ 未戦の試合は状態の文言を一度だけ出す（得点の位置は対戦の区切り）', async () => {
    const w = await mountSuspended(TournamentMatchdayResults, { props: { matchdays } })
    const rows = w.findAll('li')
    const scheduled = rows[1]!
    expect(scheduled.text().split('Scheduled')).toHaveLength(2)
    expect(scheduled.find('[data-testid="fixture-score"]').text()).toBe('vs')
    expect(rows[0]!.find('[data-testid="fixture-score"]').text()).toBe('3 - 1')
  })
})

const standings: StandingRowView[] = [{
  key: 1, rank: 1, teamName: LONG_A, teamHref: '/public/teams/a', played: 1, wins: 1, draws: 0, losses: 0,
  scoreDifference: 2, setsWon: null, setsLost: null, points: 3, form: 'W',
}]

describe('② 順位表（TournamentStandingsTable）', () => {
  it('略記の見出しは折り返さず、正式名を abbr の title（マウス）と読み上げ用の全文で一度ずつ持つ', async () => {
    const w = await mountSuspended(TournamentStandingsTable, { props: { rows: standings, hasSets: true } })
    const headers = w.findAll('thead th')
    expect(headers.length).toBe(8)
    for (const th of headers) expect(th.classes()).toContain('whitespace-nowrap')
    const abbrs = w.findAll('thead abbr')
    const titles = abbrs.map(a => a.attributes('title'))
    expect(titles).toEqual(expect.arrayContaining(['Played', 'Won/Drawn/Lost', 'Goal difference', 'Sets won/lost', 'Points', 'Recent form']))
    for (const a of abbrs) {
      // 見えるのは略記（title はマウスの説明。abbr は読み上げから外す）、読み上げは sr-only の正式名だけ（二度読ませない）
      expect(a.attributes('aria-hidden')).toBe('true')
      expect(a.element.nextElementSibling?.classList.contains('sr-only')).toBe(true)
      expect(a.element.nextElementSibling?.textContent).toBe(a.attributes('title'))
    }
  })

  it('略記と直近フォームの文字（W/D/L）の意味を凡例で示す', async () => {
    const w = await mountSuspended(TournamentStandingsTable, { props: { rows: standings } })
    const legend = w.find('[data-testid="standings-legend"]')
    expect(legend.exists()).toBe(true)
    const pairs = legend.findAll('dt').map((dt, i) => `${dt.text()} ${legend.findAll('dd')[i]!.text()}`)
    expect(pairs).toEqual(expect.arrayContaining(['P: Played', 'GD: Goal difference', 'Pts: Points', 'W: Win', 'D: Draw', 'L: Loss']))
    // セット制でなければセット列の略記は出さない
    expect(pairs.some(p => p.startsWith('SW/SL'))).toBe(false)
  })

  it('順位とチーム名の列は横に送っても残る（固定列）', async () => {
    const w = await mountSuspended(TournamentStandingsTable, { props: { rows: standings } })
    const cells = w.findAll('tbody tr td')
    expect(cells[0]!.classes()).toContain('p-datatable-frozen-column')
    expect(cells[1]!.classes()).toContain('p-datatable-frozen-column')
    expect(cells[1]!.text()).toBe(LONG_A)
    expect(cells[2]!.classes()).not.toContain('p-datatable-frozen-column')
  })
})

const rounds: BracketRoundView[] = [
  { key: 1, title: 'Semi-final', matches: [
    { id: 1, homeName: LONG_A, awayName: LONG_B, homeScore: 2, awayScore: 0, homeWon: true, awayWon: false, status: 'COMPLETED' },
  ] },
  { key: 2, title: 'Final', matches: [
    { id: 2, homeName: LONG_A, awayName: 'TBD', homeScore: null, awayScore: null, homeWon: false, awayWon: false, status: 'SCHEDULED' },
  ] },
]

describe('③ トーナメント表（TournamentBracket）', () => {
  it('列は空いた幅に伸び、チーム名は切り詰めず全文を出す', async () => {
    const w = await mountSuspended(TournamentBracket, { props: { rounds } })
    const columns = w.findAll('[data-testid="tournament-bracket-round"]')
    expect(columns).toHaveLength(2)
    for (const c of columns) {
      expect(c.classes()).toContain('flex-1')
      expect(c.classes()).not.toContain('w-56')
    }
    const names = w.findAll('[data-testid="bracket-team-name"]')
    expect(names.map(n => n.text())).toEqual([LONG_A, LONG_B, LONG_A, 'TBD'])
    for (const n of names) {
      expect(n.classes()).not.toContain('truncate')
      expect(n.classes()).toContain('break-words')
    }
  })
})
