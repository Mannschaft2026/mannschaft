import type { FetchError } from 'ofetch'
import type { components } from '~/types/generated'
import type { PagedResponse } from '~/types/api'
import type { SlugAvailabilityResponse, SlugResolveResponse } from '~/types/slug'
import type { TeamPublicDetailResponse, TeamResponse, TeamVisibility, TeamVisibilityChangePreviewResponse } from '~/types/team'
import {
  OrganizationNotFoundError,
  TeamSearchRateLimitError,
  type TeamSearchItem,
  type TeamSearchQuery,
} from '~/types/team-search'

// === オーナー委譲（承諾型オファー・F01.2 2026-07-18〜）生成型 ===
// 生成型を最優先で使う（memory feedback_fe_api_type_assertion_field_lie）。
type TransferOwnershipOfferCreateRequest = components['schemas']['TransferOwnershipOfferCreateRequest']
type TransferOwnershipOfferResponse = components['schemas']['TransferOwnershipOfferResponse']
type TransferOwnershipAcceptResponse = components['schemas']['TransferOwnershipAcceptResponse']

interface TeamSummaryResponse {
  id: string
  /** チームスラッグ（URLルーティング用）。{@code /teams/{slug}} に使用する。 */
  slug: string
  name: string
  nickname1: string | null
  iconUrl: string | null
  prefecture: string | null
  city: string | null
  /** 都道府県コード（BE `prefectureCode` camelCase と 1:1、null 許容）。 */
  prefectureCode: string | null
  /** 市区町村コード（BE `cityCode` camelCase と 1:1、null 許容）。 */
  cityCode: string | null
  template: string
  memberCount: number
  supporterEnabled: boolean
  teamFriendCount: number
  supporterCount: number
}

interface PagedData<T> {
  data: T[]
  meta: { page: number; size: number; total: number; totalPages: number }
}

/**
 * チーム CRUD・検索・アーカイブ・組織一覧・オーナー移譲を扱うサブ composable。
 *
 * useTeamApi を分割した責務マップのうち「チーム本体」に対する操作を担当する。
 * 公開関数のシグネチャは元の useTeamApi と同一を維持している。
 */
export function useTeamCrud() {
  const api = useApi()

  // === CRUD ===
  async function getTeam(teamSlug: string) {
    return api<{ data: TeamResponse }>(`/api/v1/teams/${teamSlug}`)
  }

  /**
   * F15.4 Phase 5-α: 未ログイン公開チーム詳細取得。
   * `GET /api/v1/public/teams/{slug}` を呼ぶ（permitAll、レート制限 60/min/IP）。
   *
   * - 404: 不在 / 削除済み / archived / visibility != PUBLIC
   * - 429: レート制限超過（呼び出し元で扱う）
   *
   * バックエンドのレスポンスは `{ data: TeamPublicDetailResponse }` 形式。
   */
  async function getPublicTeam(teamSlug: string) {
    return api<{ data: TeamPublicDetailResponse }>(`/api/v1/public/teams/${teamSlug}`)
  }

  /**
   * 公開チーム検索（`GET /api/v1/teams/search`）。
   *
   * F22.1 Phase2 足場C 第三陣: 地域フィルタはコード送信（`prefectureCode`）を優先する。
   * BE `PublicDiscoverController` の `@RequestParam prefectureCode`（camelCase）と 1:1。
   * `prefecture`（名称）は後方互換のフォールバックとして残置。
   * ※公開チーム検索 API には `cityCode` パラメータは存在しない（BE 仕様に合わせ送らない）。
   */
  async function searchTeams(params: {
    keyword?: string
    prefecture?: string
    prefectureCode?: string
    template?: string
    page?: number
    size?: number
  }) {
    const query = new URLSearchParams()
    if (params.keyword) query.set('keyword', params.keyword)
    // コード優先・名称フォールバック（BE dual-support）。
    if (params.prefectureCode) query.set('prefectureCode', params.prefectureCode)
    else if (params.prefecture) query.set('prefecture', params.prefecture)
    if (params.template) query.set('template', params.template)
    query.set('page', String(params.page ?? 0))
    query.set('size', String(params.size ?? 20))
    return api<PagedData<TeamSummaryResponse>>(`/api/v1/teams/search?${query}`)
  }

  /**
   * F15.4 組織内チーム（店舗）検索。
   * 指定された組織に属するチームを keyword / prefecture / city / template で絞り込む。
   *
   * - undefined のクエリパラメータは URL から除外される
   * - 404: 組織が存在しない → {@link OrganizationNotFoundError}
   * - 429: レート制限超過 → {@link TeamSearchRateLimitError}
   * - その他のエラーはそのままスロー（ofetch の `FetchError`）
   *
   * @param orgId 組織 ID
   * @param query 検索クエリ
   * @returns ページング済みの検索結果。閲覧者の権限に応じて要素は
   *          `TeamPublicSummary` または `TeamSearchResult` の union 型になる
   *          （判定は `isTeamSearchResult` タイプガードで行う）。
   */
  async function searchOrganizationTeams(
    orgId: string | string,
    query: TeamSearchQuery,
  ): Promise<PagedResponse<TeamSearchItem>> {
    const params = new URLSearchParams()
    if (query.keyword !== undefined) params.set('keyword', query.keyword)
    // F22.1 Phase2 足場C 第三陣: コード優先・名称フォールバック（BE dual-support）。
    // BE `OrganizationTeamSearchController` の @RequestParam prefectureCode/cityCode（camelCase）と 1:1。
    if (query.prefectureCode !== undefined) params.set('prefectureCode', query.prefectureCode)
    else if (query.prefecture !== undefined) params.set('prefecture', query.prefecture)
    if (query.cityCode !== undefined) params.set('cityCode', query.cityCode)
    else if (query.city !== undefined) params.set('city', query.city)
    if (query.template !== undefined) params.set('template', query.template)
    if (query.page !== undefined) params.set('page', String(query.page))
    if (query.size !== undefined) params.set('size', String(query.size))
    if (query.sort !== undefined) params.set('sort', query.sort)

    const qs = params.toString()
    const url =
      `/api/v1/organizations/${orgId}/teams/search` + (qs.length > 0 ? `?${qs}` : '')

    try {
      return await api<PagedResponse<TeamSearchItem>>(url)
    } catch (error) {
      const fetchError = error as FetchError
      const status = fetchError?.response?.status
      if (status === 404) {
        throw new OrganizationNotFoundError(orgId)
      }
      if (status === 429) {
        const retryAfter = fetchError.response?.headers.get('Retry-After')
        const retryAfterSeconds =
          retryAfter !== null && retryAfter !== undefined && retryAfter !== ''
            ? Number.parseInt(retryAfter, 10)
            : null
        throw new TeamSearchRateLimitError(
          Number.isFinite(retryAfterSeconds) ? retryAfterSeconds : null,
        )
      }
      throw error
    }
  }

  async function createTeam(body: Record<string, unknown>) {
    return api<{ data: TeamResponse }>('/api/v1/teams', { method: 'POST', body })
  }

  /**
   * チーム作成時の slug 可用性をチェックする（BE #1538）。
   *
   * `GET /api/v1/teams/slug-available?slug=xxx` を叩く。
   * 形式不正・予約語・重複・未指定のいずれでも BE は常に 200 を返し、
   * `available=false` のとき `reason` に理由コードが入る。
   */
  async function checkTeamSlugAvailable(slug: string): Promise<SlugAvailabilityResponse> {
    const query = new URLSearchParams({ slug })
    const res = await api<{ data: SlugAvailabilityResponse }>(`/api/v1/teams/slug-available?${query}`)
    return res.data
  }

  /**
   * チーム slug をリネームする（BE #1542）。
   *
   * `PUT /api/v1/teams/{currentSlug}/slug` を body `{ newSlug }` で叩く。
   * 認可は BE 側で ADMIN/DEPUTY 相当に限定される。
   *
   * - 200: 成功（`data.slug` に新 slug。`newSlug==現slug` なら no-op 200）
   * - 422: 形式不正 / 予約語
   * - 409: 重複（SLUG_ALREADY_TAKEN）/ 履歴予約（SLUG_RETIRED）
   *
   * 旧 slug は 301 解決用に履歴予約されるため、成功後は新 slug の URL へ遷移すること。
   */
  async function renameTeamSlug(currentSlug: string, newSlug: string) {
    return api<{ data: TeamResponse }>(`/api/v1/teams/${currentSlug}/slug`, {
      method: 'PUT',
      body: { newSlug },
    })
  }

  /**
   * チーム slug を解決する（旧 slug → 新 slug の 301 判定・BE #1542）。
   *
   * `GET /api/v1/public/teams/slug-resolve?slug=xxx` を叩く（permitAll・レート制限）。
   * 名前など実データは返さず status / canonicalSlug のみ。
   *
   * - CURRENT: 現行 slug（リダイレクト不要）
   * - MOVED: 旧 slug → canonicalSlug へ 301 すべき
   * - NOT_FOUND: 該当なし
   */
  async function resolveTeamSlug(slug: string): Promise<SlugResolveResponse> {
    const query = new URLSearchParams({ slug })
    return api<SlugResolveResponse>(`/api/v1/public/teams/slug-resolve?${query}`)
  }

  async function updateTeam(teamSlug: string, body: Record<string, unknown>) {
    return api<{ data: TeamResponse }>(`/api/v1/teams/${teamSlug}`, { method: 'PATCH', body })
  }

  /**
   * 公開範囲変更の事前問い合わせ（副作用なし。ADMIN/DEPUTY のみ）。
   * 応答の version は PATCH /teams/{slug} の version にそのまま使う（CMP-261124-0159）。
   */
  async function getVisibilityChangePreview(teamSlug: string, visibility: TeamVisibility) {
    return api<{ data: TeamVisibilityChangePreviewResponse }>(`/api/v1/teams/${teamSlug}/visibility-change-preview`, {
      query: { visibility },
    })
  }

  async function deleteTeam(teamSlug: string) {
    return api(`/api/v1/teams/${teamSlug}`, { method: 'DELETE' })
  }

  // === アーカイブ ===
  async function archiveTeam(teamSlug: string) {
    return api(`/api/v1/teams/${teamSlug}/archive`, { method: 'PATCH' })
  }

  async function unarchiveTeam(teamSlug: string) {
    return api(`/api/v1/teams/${teamSlug}/unarchive`, { method: 'PATCH' })
  }

  async function restoreTeam(teamSlug: string) {
    return api(`/api/v1/teams/${teamSlug}/restore`, { method: 'PATCH' })
  }

  // === 組織一覧 ===
  async function getOrganizations(teamSlug: string) {
    return api<{ data: Array<Record<string, unknown>> }>(`/api/v1/teams/${teamSlug}/organizations`)
  }

  // === オーナー移譲（承諾型オファー・F04.12） ===
  // 旧 `transferOwnership`（即時型・body { newAdminUserId }）は廃止（設計書 03_business_logic.md M-4）。
  // クエリパラメータ `targetUserId` を送らず現行は 400 になる既存バグだった（未使用のため実害なし）。
  // 承諾型 2 ステップ API（打診 → 承諾/辞退/取消）へ全面移行し、body は camelCase `targetUserId` に統一する。

  /** オーナー委譲を打診する（PENDING オファーを作成。この時点ではロールは変わらない）。 */
  async function createOwnershipOffer(teamSlug: string, targetUserId: number) {
    const body: TransferOwnershipOfferCreateRequest = { targetUserId }
    return api<{ data: TransferOwnershipOfferResponse }>(
      `/api/v1/teams/${teamSlug}/transfer-ownership-offers`,
      { method: 'POST', body },
    )
  }

  /** オファーを承諾する（＝委譲を実行。対象→ADMIN 昇格・発行者→MEMBER 降格）。指名相手本人のみ実行可。 */
  async function acceptOwnershipOffer(teamSlug: string, offerId: string) {
    return api<{ data: TransferOwnershipAcceptResponse }>(
      `/api/v1/teams/${teamSlug}/transfer-ownership-offers/${offerId}/accept`,
      { method: 'POST' },
    )
  }

  /** オファーを辞退する（status=DECLINED。ロール不変）。指名相手本人のみ実行可。 */
  async function declineOwnershipOffer(teamSlug: string, offerId: string) {
    return api(`/api/v1/teams/${teamSlug}/transfer-ownership-offers/${offerId}/decline`, {
      method: 'POST',
    })
  }

  /** オファーを取消す（status=CANCELLED。ロール不変）。発行者または当該チーム ADMIN のみ実行可。 */
  async function cancelOwnershipOffer(teamSlug: string, offerId: string) {
    return api(`/api/v1/teams/${teamSlug}/transfer-ownership-offers/${offerId}`, {
      method: 'DELETE',
    })
  }

  /** 管理者向けに、チーム内で有効な委譲打診（0 または 1 件）を取得する。 */
  async function getPendingOwnershipOffers(teamSlug: string) {
    return api<{ data: TransferOwnershipOfferResponse[] }>(
      `/api/v1/teams/${teamSlug}/transfer-ownership-offers/pending`,
    )
  }

  return {
    getTeam,
    getPublicTeam,
    searchTeams,
    searchOrganizationTeams,
    createTeam,
    checkTeamSlugAvailable,
    renameTeamSlug,
    resolveTeamSlug,
    updateTeam,
    getVisibilityChangePreview,
    deleteTeam,
    archiveTeam,
    unarchiveTeam,
    restoreTeam,
    getOrganizations,
    createOwnershipOffer,
    getPendingOwnershipOffers,
    acceptOwnershipOffer,
    declineOwnershipOffer,
    cancelOwnershipOffer,
  }
}
