import type { components } from '~/types/generated'

type Schemas = components['schemas']

/**
 * F08.7 埋め込みウィジェット API（外部サイトの iframe 等から読む。認証不要）。
 *
 * 公開 API と同じ公開の条件・公開専用 DTO（`tournament.dto.publicview`）を返す（CMP-261216-1827）。
 * 組織 ID は数値で受ける（FRONTEND_CODING_CONVENTION §5「スコープ ID は数値」）。
 */
export function useEmbedApi() {
  const api = useApi()

  function buildBase(orgId: number, tournamentId: number) {
    return `/api/v1/embed/organizations/${orgId}/tournaments/${tournamentId}`
  }

  async function getBracket(orgId: number, tournamentId: number) {
    return api<Schemas['ApiResponseListPublicFixtureResponse']>(`${buildBase(orgId, tournamentId)}/bracket`)
  }

  async function getRankings(orgId: number, tournamentId: number, statKey: string) {
    return api<Schemas['ApiResponseListPublicRankingResponse']>(
      `${buildBase(orgId, tournamentId)}/rankings/${encodeURIComponent(statKey)}`,
    )
  }

  async function getStandings(orgId: number, tournamentId: number, divisionId: number) {
    return api<Schemas['ApiResponseListPublicStandingResponse']>(
      `${buildBase(orgId, tournamentId)}/standings/${divisionId}`,
    )
  }

  return {
    getBracket,
    getRankings,
    getStandings,
  }
}
