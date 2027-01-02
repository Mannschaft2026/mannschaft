// トーナメント本体・区分・テンプレート・プリセット・公開エンドポイントを担当
import type { components } from '~/types/generated'
import type {
  TournamentResponse,
  TournamentDivision,
  TournamentTemplate,
  TournamentPreset,
} from '~/types/tournament'

type Schemas = components['schemas']

export function useTournamentBase() {
  const api = useApi()
  const b = (orgId: string) => `/api/v1/organizations/${orgId}`

  // === Tournaments ===
  async function getTournaments(orgId: string, params?: Record<string, unknown>) {
    const q = new URLSearchParams()
    if (params)
      for (const [k, v] of Object.entries(params)) {
        if (v !== undefined && v !== null) q.set(k, String(v))
      }
    return api<{ data: TournamentResponse[]; meta?: components['schemas']['PageMeta'] }>(
      `${b(orgId)}/tournaments?${q}`,
    )
  }
  async function getTournament(orgId: string, id: number) {
    return api<{ data: TournamentResponse }>(`${b(orgId)}/tournaments/${id}`)
  }
  async function createTournament(orgId: string, body: components['schemas']['CreateTournamentRequest']) {
    return api<{ data: TournamentResponse }>(`${b(orgId)}/tournaments`, { method: 'POST', body })
  }
  async function updateTournament(orgId: string, id: number, body: components['schemas']['UpdateTournamentRequest']) {
    return api(`${b(orgId)}/tournaments/${id}`, { method: 'PATCH', body })
  }
  async function deleteTournament(orgId: string, id: number) {
    return api(`${b(orgId)}/tournaments/${id}`, { method: 'DELETE' })
  }
  async function continueTournament(orgId: string, previousTournamentId: number) {
    return api<{ data: TournamentResponse }>(
      `${b(orgId)}/tournaments/continue/${previousTournamentId}`,
      { method: 'POST' },
    )
  }
  async function updateTournamentStatus(orgId: string, id: number, body: Record<string, unknown>) {
    return api<{ data: TournamentResponse }>(`${b(orgId)}/tournaments/${id}/status`, { method: 'PATCH', body })
  }

  // === Divisions ===
  async function getDivisions(orgId: string, tId: number) {
    return api<{ data: TournamentDivision[] }>(`${b(orgId)}/tournaments/${tId}/divisions`)
  }
  async function createDivision(orgId: string, tId: number, body: Record<string, unknown>) {
    return api<{ data: TournamentDivision }>(`${b(orgId)}/tournaments/${tId}/divisions`, { method: 'POST', body })
  }
  async function updateDivision(
    orgId: string,
    tId: number,
    divId: number,
    body: Record<string, unknown>,
  ) {
    return api(`${b(orgId)}/tournaments/${tId}/divisions/${divId}`, { method: 'PATCH', body })
  }
  async function deleteDivision(orgId: string, tId: number, divId: number) {
    return api(`${b(orgId)}/tournaments/${tId}/divisions/${divId}`, { method: 'DELETE' })
  }

  // === Templates ===
  async function getTemplates(orgId: string) {
    return api<{ data: TournamentTemplate[] }>(`${b(orgId)}/tournament-templates`)
  }
  async function getTemplate(orgId: string, templateId: number) {
    return api<{ data: TournamentTemplate }>(`${b(orgId)}/tournament-templates/${templateId}`)
  }
  async function createTemplate(orgId: string, body: Record<string, unknown>) {
    return api(`${b(orgId)}/tournament-templates`, { method: 'POST', body })
  }
  async function updateTemplate(orgId: string, templateId: number, body: Record<string, unknown>) {
    return api(`${b(orgId)}/tournament-templates/${templateId}`, { method: 'PATCH', body })
  }
  async function deleteTemplate(orgId: string, templateId: number) {
    return api(`${b(orgId)}/tournament-templates/${templateId}`, { method: 'DELETE' })
  }
  async function cloneTemplate(orgId: string, presetId: number) {
    return api<{ data: TournamentTemplate }>(`${b(orgId)}/tournament-templates/clone/${presetId}`, {
      method: 'POST',
    })
  }

  // === Presets ===
  async function getPresets() {
    return api<{ data: TournamentPreset[] }>('/api/v1/tournament-presets')
  }

  // === Public (no auth) ===
  // 公開ページ（未ログインの閲覧）用。組織 ID は数値で受ける（slug は公開組織 API で数値に解決してから渡す。
  // FRONTEND_CODING_CONVENTION §5「スコープ ID は数値」）。応答は公開専用 DTO の生成型（CMP-261216-1827）。
  const pub = (orgId: number, tId?: number) =>
    `/api/v1/public/organizations/${orgId}/tournaments${tId === undefined ? '' : `/${tId}`}`

  /** 公開大会一覧（ページ付き。BE は page<0→0・size<=0→20・size>100→100 に丸める）。 */
  async function getPublicTournaments(orgId: number, page = 0, size = 20) {
    return api<Schemas['PagedResponsePublicTournamentResponse']>(`${pub(orgId)}?page=${page}&size=${size}`)
  }
  async function getPublicTournament(orgId: number, tId: number) {
    return api<Schemas['ApiResponsePublicTournamentResponse']>(pub(orgId, tId))
  }
  async function getPublicDivisions(orgId: number, tId: number) {
    return api<Schemas['ApiResponseListPublicDivisionResponse']>(`${pub(orgId, tId)}/divisions`)
  }
  async function getPublicParticipants(orgId: number, tId: number, divId: number) {
    return api<Schemas['ApiResponseListPublicParticipantResponse']>(
      `${pub(orgId, tId)}/divisions/${divId}/participants`,
    )
  }
  /** 節ごとの結果（節と各試合の対戦チーム・日時・スコア・状態）。 */
  async function getPublicMatchdays(orgId: number, tId: number, divId: number) {
    return api<Schemas['ApiResponseListPublicMatchdayResponse']>(`${pub(orgId, tId)}/divisions/${divId}/matchdays`)
  }
  async function getPublicStandings(orgId: number, tId: number, divId: number) {
    return api<Schemas['ApiResponseListPublicStandingResponse']>(`${pub(orgId, tId)}/divisions/${divId}/standings`)
  }
  async function getPublicMatrix(orgId: number, tId: number, divId: number) {
    return api<Schemas['ApiResponsePublicMatrixResponse']>(`${pub(orgId, tId)}/divisions/${divId}/matrix`)
  }
  /** 個人ランキング（ページ付き。BE は size 既定 50・上限 100）。公開ページには出さない（CMP-261231-0028）。 */
  async function getPublicRankings(orgId: number, tId: number, statKey: string, page = 0, size = 50) {
    return api<Schemas['PagedResponsePublicRankingResponse']>(
      `${pub(orgId, tId)}/rankings/${encodeURIComponent(statKey)}?page=${page}&size=${size}`,
    )
  }
  /** トーナメント表（大会の全部門の全試合を試合番号順）。 */
  async function getPublicBracket(orgId: number, tId: number) {
    return api<Schemas['ApiResponseListPublicFixtureResponse']>(`${pub(orgId, tId)}/bracket`)
  }

  return {
    getTournaments,
    getTournament,
    createTournament,
    updateTournament,
    deleteTournament,
    continueTournament,
    updateTournamentStatus,
    getDivisions,
    createDivision,
    updateDivision,
    deleteDivision,
    getTemplates,
    getTemplate,
    createTemplate,
    updateTemplate,
    deleteTemplate,
    cloneTemplate,
    getPresets,
    getPublicTournaments,
    getPublicTournament,
    getPublicDivisions,
    getPublicParticipants,
    getPublicMatchdays,
    getPublicStandings,
    getPublicMatrix,
    getPublicRankings,
    getPublicBracket,
  }
}
