import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import StandingsPage from '~/pages/organizations/[slug]/tournaments/[tId]/standings.vue'
import MatrixPage from '~/pages/organizations/[slug]/tournaments/[tId]/matrix.vue'
import FixturesPage from '~/pages/organizations/[slug]/tournaments/[tId]/fixtures.vue'

/**
 * CMP-261216-1827 PR-2（FE）: ログイン後の大会画面の表を components/tournament/ の共通部品へ切り出しても、
 * 見た目と挙動が変わらないこと（回帰の番人。確かめ方は vitest）。
 *
 *   順位表: 順位・チーム名・試合数・勝/分/敗・得失点差・勝点・直近フォーム。名前・順位 null は「-」、数値 null は 0
 *   マトリクス: 対角は「—」、対戦済みは「2-1」、未対戦は未対戦の文言、セット制の注記（テスト環境の UI 言語は en）
 *   対戦表: 節の見出し、会場・日付の見出し、対戦カード（A・スコア・B）、状態のタグ、記録ボタン
 */

const getTournament = vi.fn()
const getDivisions = vi.fn()
const getStandings = vi.fn()
const getMatrix = vi.fn()
const getMatchdays = vi.fn()
const getParticipants = vi.fn()
const apiMock = vi.fn()

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-a', tId: '7' }, query: {} }))
mockNuxtImport('useTournamentApi', () => () => ({ getTournament, getDivisions, getMatchdays, getParticipants }))
mockNuxtImport('useTournamentBracket', () => () => ({
  getStandings,
  getMatrix,
  getStandingsPdf: vi.fn(),
  getMatrixPdf: vi.fn(),
  recalculateStandings: vi.fn(),
}))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: computed(() => false),
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useMatchOrgContext', () => () => ({ resolveContextByTeamId: vi.fn() }))
mockNuxtImport('useMatchApi', () => () => ({ resolveMatchByFixture: vi.fn(), createMatch: vi.fn() }))
mockNuxtImport('useApi', () => () => apiMock)

async function flush() {
  for (let i = 0; i < 10; i++) await Promise.resolve()
  await nextTick()
}

beforeEach(() => {
  for (const f of [getTournament, getDivisions, getStandings, getMatrix, getMatchdays, getParticipants, apiMock]) f.mockReset()
  getTournament.mockResolvedValue({ data: { id: 7, content: { name: '大会X' }, scoring: { hasSets: true } } })
  getDivisions.mockResolvedValue({ data: [{ id: 11, name: '1部' }] })
})

describe('ログイン後の順位表（共通部品へ切り出した後も同じ表示）', () => {
  it('列の値・null の扱い・セット列・フォームのタグ', async () => {
    getStandings.mockResolvedValue({
      data: [
        { id: 1, team: { teamName: 'チームA', rank: 1 }, record: { played: 2, wins: 1, draws: 1, losses: 0 }, score: { scoreDifference: 3, points: 4, setsWon: 5, setsLost: 2 }, form: 'WD' },
        { id: 2, team: {}, record: {}, score: {}, form: null },
      ],
    })
    const w = await mountSuspended(StandingsPage)
    await flush()
    const table = w.find('[data-testid="standings-table"]')
    expect(table.exists()).toBe(true)
    const rows = table.findAll('tbody tr')
    expect(rows).toHaveLength(2)
    const first = rows[0]!.findAll('td').map(td => td.text())
    expect(first).toEqual(['1', 'チームA', '2', '1/1/0', '3', '5/2', '4', 'WD'])
    const second = rows[1]!.findAll('td').map(td => td.text())
    expect(second).toEqual(['-', '-', '0', '0/0/0', '0', '0/0', '0', '-'])
    w.unmount()
  })

  it('0 件は空状態', async () => {
    getStandings.mockResolvedValue({ data: [] })
    const w = await mountSuspended(StandingsPage)
    await flush()
    expect(w.text()).toContain('No standings data')
    w.unmount()
  })
})

describe('ログイン後のマトリクス（共通部品へ切り出した後も同じ表示）', () => {
  it('対角・対戦済み・未対戦・セット制の注記', async () => {
    getMatrix.mockResolvedValue({
      data: {
        participants: [{ participantId: 1, teamId: 10, teamName: 'A' }, { participantId: 2, teamId: 20, teamName: 'B' }],
        cells: { '1_2': { matchId: 5, homeScore: 2, awayScore: 1, result: 'HOME_WIN' } },
      },
    })
    const w = await mountSuspended(MatrixPage)
    await flush()
    const table = w.find('[data-testid="matrix-table"]')
    expect(table.findAll('thead th').map(th => th.text())).toEqual(['Home \\ Away', 'A', 'B'])
    const rows = table.findAll('tbody tr').map(tr => tr.findAll('th, td').map(c => c.text()))
    expect(rows).toEqual([['A', '—', '2-1'], ['B', 'Not played', '—']])
    expect(w.find('[data-testid="matrix-sets-note"]').exists()).toBe(true)
    w.unmount()
  })
})

describe('ログイン後の対戦表（共通部品へ切り出した後も同じ表示）', () => {
  it('節・会場・日付・対戦カード・状態・記録ボタン（自チームでなければ押せない）', async () => {
    apiMock.mockResolvedValue({ data: [{ id: 999 }] })
    getParticipants.mockResolvedValue({ data: [{ id: 101, teamId: 10, displayName: 'ホームFC' }, { id: 102, teamId: 20, teamName: 'アウェイSC' }] })
    getMatchdays.mockResolvedValue({
      data: [{
        // BE の MatchdayResponse の形（節の番号は matchdayNumber。roundNumber は返らない。アリシゼーション ⑦）
        // 節の名前は BE で必須（自動生成は日本語の「第1節」）。見出しは名前ではなく番号から UI の言語で作る
        id: 501, divisionId: 11, matchdayNumber: 1, name: '第1節', scheduledDate: null, status: 'SCHEDULED',
        matches: [
          { id: 9001, participants: { homeParticipantId: 101, awayParticipantId: 102 }, score: { homeScore: 2, awayScore: 1 }, info: { venue: '第1競技場', scheduledDatetime: '2026-05-01T10:00:00', status: 'COMPLETED' } },
          { id: 9002, participants: { homeParticipantId: 102 }, score: {}, info: { status: 'SCHEDULED' } },
        ],
      }],
    })
    const w = await mountSuspended(FixturesPage)
    await flush()
    const text = w.text()
    // テスト環境の UI 言語は en
    expect(text).toContain('Round 1')
    // 節の見出しに番号が入る（「Round 」と番号が抜けない）。BE の日本語の名前は英語の画面に出さない
    expect(w.find('[data-testid="tournament-matchday-results"] h2 span').text()).toBe('Round 1')
    expect(text).not.toContain('第1節')
    expect(text).toContain('1部')
    expect(text).toContain('第1競技場')
    expect(text).toContain('Venue TBD')
    expect(text).toContain('Date TBD')
    expect(text).toContain('ホームFC2 - 1アウェイSCFinished')
    // 未戦は状態を札だけに出し、得点の位置は対戦の区切り（アリシゼーション ⑥）
    expect(text).toContain('アウェイSCvsTBDScheduled')
    const buttons = w.findAll('button').filter(b => b.text().includes('Record'))
    expect(buttons).toHaveLength(2)
    expect(buttons.every(b => b.attributes('disabled') !== undefined)).toBe(true)
    w.unmount()
  })

  it('節が複数・部門が複数: 節の番号の昇順（同じ番号は部門の順）に並ぶ（トーナメントは 1回戦=1 … 決勝=回戦数。CMP-261216-1827）', async () => {
    apiMock.mockResolvedValue({ data: [] })
    getDivisions.mockResolvedValue({ data: [{ id: 11, name: '1部' }, { id: 12, name: '2部' }] })
    getParticipants.mockResolvedValue({ data: [] })
    const md = (id: number, divisionId: number, n: number, name: string) => ({
      id, divisionId, matchdayNumber: n, name, scheduledDate: null, status: 'SCHEDULED',
      matches: [{ id: id * 10, participants: {}, score: {}, info: { status: 'SCHEDULED' } }],
    })
    getMatchdays.mockImplementation(async (_o: string, _t: number, divId: number) => ({
      // 応答の順に依らず番号で並べることを確かめるため、1部は番号の降順で返す
      data: divId === 11 ? [md(503, 11, 3, '決勝'), md(502, 11, 2, '準決勝'), md(501, 11, 1, '1回戦')] : [md(601, 12, 1, '第1節')],
    }))
    const w = await mountSuspended(FixturesPage)
    await flush()
    const headings = w.findAll('[data-testid="tournament-matchday-results"] h2').map(h => h.findAll('span').map(s => s.text()).join(' / '))
    expect(headings).toEqual(['Round 1 / 1部', 'Round 1 / 2部', 'Round 2 / 1部', 'Round 3 / 1部'])
    w.unmount()
  })
})
