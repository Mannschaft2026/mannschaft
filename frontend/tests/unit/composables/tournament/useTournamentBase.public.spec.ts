import { beforeEach, describe, expect, expectTypeOf, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { components } from '~/types/generated'
import type { TournamentStatus } from '~/types/tournament'
import { TOURNAMENT_STATUSES } from '~/types/tournament'
import { useTournamentBase } from '~/composables/tournament/useTournamentBase'
import { useEmbedApi } from '~/composables/useEmbedApi'

/**
 * CMP-261216-1827 PR-2（FE）AC-25: 大会の公開 API の呼び出し口。
 *
 *   - 公開系の関数は組織 ID を数値で受ける（slug を流さない。FRONTEND_CODING_CONVENTION §5「スコープ ID は数値」）
 *   - 一覧はページ付きの型（PagedResponsePublicTournamentResponse）、応答は公開専用 DTO の生成型
 *   - 部門一覧・参加チーム・節ごとの結果の公開 API（#6966 で追加）も呼べる
 *   - 埋め込み API（useEmbedApi）も数値 ID・公開専用 DTO
 *   - 大会の状態の型に CANCELLED がある
 *
 * 確かめ方: vitest（URL は実行時に、引数と戻り値の型は expectTypeOf で型検査 `npm run typecheck` が確かめる）。
 */
const api = vi.fn()
mockNuxtImport('useApi', () => () => api)

type Schemas = components['schemas']

describe('AC-25 useTournamentBase の公開系関数（vitest）', () => {
  beforeEach(() => {
    api.mockReset()
    api.mockResolvedValue({ data: [] })
  })

  it('AC-25 一覧は数値の組織 ID とページ指定で /public/organizations/{orgId}/tournaments を呼ぶ', async () => {
    const { getPublicTournaments } = useTournamentBase()
    await getPublicTournaments(42, 1, 10)
    expect(api).toHaveBeenCalledWith('/api/v1/public/organizations/42/tournaments?page=1&size=10')
    await getPublicTournaments(42)
    expect(api).toHaveBeenLastCalledWith('/api/v1/public/organizations/42/tournaments?page=0&size=20')
  })

  it('AC-25 詳細・部門一覧・参加チーム・節ごとの結果・順位表・マトリクス・ブラケット・ランキングの URL', async () => {
    const b = useTournamentBase()
    await b.getPublicTournament(42, 7)
    await b.getPublicDivisions(42, 7)
    await b.getPublicParticipants(42, 7, 3)
    await b.getPublicMatchdays(42, 7, 3)
    await b.getPublicStandings(42, 7, 3)
    await b.getPublicMatrix(42, 7, 3)
    await b.getPublicBracket(42, 7)
    await b.getPublicRankings(42, 7, 'goals', 2, 30)
    expect(api.mock.calls.map(c => c[0])).toEqual([
      '/api/v1/public/organizations/42/tournaments/7',
      '/api/v1/public/organizations/42/tournaments/7/divisions',
      '/api/v1/public/organizations/42/tournaments/7/divisions/3/participants',
      '/api/v1/public/organizations/42/tournaments/7/divisions/3/matchdays',
      '/api/v1/public/organizations/42/tournaments/7/divisions/3/standings',
      '/api/v1/public/organizations/42/tournaments/7/divisions/3/matrix',
      '/api/v1/public/organizations/42/tournaments/7/bracket',
      '/api/v1/public/organizations/42/tournaments/7/rankings/goals?page=2&size=30',
    ])
  })

  it('AC-25 ランキングの statKey は URL 符号化する', async () => {
    await useTournamentBase().getPublicRankings(42, 7, 'a/b c')
    expect(api).toHaveBeenCalledWith('/api/v1/public/organizations/42/tournaments/7/rankings/a%2Fb%20c?page=0&size=50')
  })

  it('AC-25 引数の組織 ID は number、応答は公開専用 DTO の生成型（型検査で確かめる）', () => {
    const b = useTournamentBase()
    expectTypeOf(b.getPublicTournaments).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicTournament).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicDivisions).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicParticipants).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicMatchdays).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicStandings).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicMatrix).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicBracket).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicRankings).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(b.getPublicTournaments).returns.resolves.toEqualTypeOf<Schemas['PagedResponsePublicTournamentResponse']>()
    expectTypeOf(b.getPublicTournament).returns.resolves.toEqualTypeOf<Schemas['ApiResponsePublicTournamentResponse']>()
    expectTypeOf(b.getPublicDivisions).returns.resolves.toEqualTypeOf<Schemas['ApiResponseListPublicDivisionResponse']>()
    expectTypeOf(b.getPublicParticipants).returns.resolves.toEqualTypeOf<Schemas['ApiResponseListPublicParticipantResponse']>()
    expectTypeOf(b.getPublicMatchdays).returns.resolves.toEqualTypeOf<Schemas['ApiResponseListPublicMatchdayResponse']>()
    expectTypeOf(b.getPublicStandings).returns.resolves.toEqualTypeOf<Schemas['ApiResponseListPublicStandingResponse']>()
    expectTypeOf(b.getPublicMatrix).returns.resolves.toEqualTypeOf<Schemas['ApiResponsePublicMatrixResponse']>()
    expectTypeOf(b.getPublicBracket).returns.resolves.toEqualTypeOf<Schemas['ApiResponseListPublicFixtureResponse']>()
    expectTypeOf(b.getPublicRankings).returns.resolves.toEqualTypeOf<Schemas['PagedResponsePublicRankingResponse']>()
  })
})

describe('AC-25 useEmbedApi（vitest）', () => {
  beforeEach(() => {
    api.mockReset()
    api.mockResolvedValue({ data: [] })
  })

  it('AC-25 埋め込み API は数値 ID で呼び、公開専用 DTO の生成型で受ける', async () => {
    const e = useEmbedApi()
    await e.getStandings(42, 7, 3)
    await e.getBracket(42, 7)
    await e.getRankings(42, 7, 'goals')
    expect(api.mock.calls.map(c => c[0])).toEqual([
      '/api/v1/embed/organizations/42/tournaments/7/standings/3',
      '/api/v1/embed/organizations/42/tournaments/7/bracket',
      '/api/v1/embed/organizations/42/tournaments/7/rankings/goals',
    ])
    expectTypeOf(e.getStandings).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(e.getBracket).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(e.getRankings).parameter(0).toEqualTypeOf<number>()
    expectTypeOf(e.getStandings).returns.resolves.toEqualTypeOf<Schemas['ApiResponseListPublicStandingResponse']>()
    expectTypeOf(e.getBracket).returns.resolves.toEqualTypeOf<Schemas['ApiResponseListPublicFixtureResponse']>()
    expectTypeOf(e.getRankings).returns.resolves.toEqualTypeOf<Schemas['ApiResponseListPublicRankingResponse']>()
  })
})

describe('AC-25 大会の状態の型（vitest）', () => {
  it('AC-25 CANCELLED を含む（BE TournamentStatus と同じ 6 値）', () => {
    expect(TOURNAMENT_STATUSES).toEqual(['DRAFT', 'OPEN', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED', 'ARCHIVED'])
    expectTypeOf<'CANCELLED'>().toExtend<TournamentStatus>()
  })
})
