import { buildVillageApiQuery } from './villageQuery'
import type {
  VillageMeetupCreateRequest,
  VillageMeetupListParams,
  VillageMeetupResponse,
  VillageMeetupUpdateRequest,
  VillageMeetupCandidateDateAddRequest,
  VillageMeetupCandidateDateResponse,
  VillageMeetupVoteRequest,
  VillageMeetupVoteSummary,
  VillageMeetupAttendanceResponse,
  VillageMeetupAttendanceUpsertRequest,
  VillageMeetupCommentResponse,
  VillageMeetupCommentCreateRequest,
  VillageMeetupTodoResponse,
  VillageMeetupTodoCreateRequest,
  VillageMeetupSubResourceListParams,
  VillageChronicleResponse,
  VillagePilgrimageRecommendationResponse,
  VillagePilgrimageVisitRecordRequest,
  VillagePilgrimageVisitResponse,
  VillageNewsletterFrequency,
  VillageNewsletterSettingsResponse,
  VillageNewsletterSetting,
  VillageNewsletterSettingUpdateRequest,
  VillageNewsletterSendLogResponse,
} from '~/types/village'

/**
 * F17.1 村機能 API composable — Phase 3 (寄合 / 村史 / ご縁スコア / 巡礼 / ニュースレター)
 *
 * Backend Controller:
 * - VillageMeetupController
 * - VillageChronicleController
 * - VillageSerendipityController
 * - VillagePilgrimageController
 * - VillageNewsletterController
 */
export function useVillagePhase3Api() {
  const api = useApi()

  // ==========================================================================
  // 寄合
  // ==========================================================================

  async function createMeetup(villageId: string, body: VillageMeetupCreateRequest) {
    const res = await api<{ data: VillageMeetupResponse }>(
      `/api/v1/villages/${villageId}/meetups`,
      { method: 'POST', body },
    )
    return res.data
  }

  async function listMeetups(villageId: string, params?: VillageMeetupListParams) {
    const res = await api<{ data: VillageMeetupResponse[] }>(
      `/api/v1/villages/${villageId}/meetups${buildVillageApiQuery(params)}`,
    )
    return res.data
  }

  async function getMeetup(villageId: string, meetupId: string) {
    const res = await api<{ data: VillageMeetupResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}`,
    )
    return res.data
  }

  async function updateMeetup(
    villageId: string,
    meetupId: string,
    body: VillageMeetupUpdateRequest,
  ) {
    const res = await api<{ data: VillageMeetupResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}`,
      { method: 'PATCH', body },
    )
    return res.data
  }

  async function confirmMeetup(
    villageId: string,
    meetupId: string,
    candidateDateId: string,
  ) {
    const res = await api<{ data: VillageMeetupResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/confirm`,
      { method: 'POST', body: { candidateDateId } },
    )
    return res.data
  }

  async function cancelMeetup(villageId: string, meetupId: string) {
    const res = await api<{ data: VillageMeetupResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/cancel`,
      { method: 'POST' },
    )
    return res.data
  }

  /** 候補日追加。BE は追加された候補日単体（MeetupCandidateDateResponse）を 201 で返す。 */
  async function addCandidateDate(
    villageId: string,
    meetupId: string,
    body: VillageMeetupCandidateDateAddRequest,
  ) {
    const res = await api<{ data: VillageMeetupCandidateDateResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/candidate-dates`,
      { method: 'POST', body },
    )
    return res.data
  }

  /** 候補日削除。BE は 204 No Content（本体なし）。 */
  async function removeCandidateDate(
    villageId: string,
    meetupId: string,
    candidateDateId: string,
  ): Promise<void> {
    await api(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/candidate-dates/${candidateDateId}`,
      { method: 'DELETE' },
    )
  }

  /**
   * 候補日への投票。BE は `PUT /candidate-dates/{candidateDateId}/vote` で
   * candidateDateId を**パス変数**として受け取り、204 No Content を返す（本体なし）。
   * 投票後の最新状態が必要な場合は呼び出し側で再取得すること。
   */
  async function castVote(
    villageId: string,
    meetupId: string,
    candidateDateId: string,
    body: VillageMeetupVoteRequest,
  ): Promise<void> {
    await api(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/candidate-dates/${candidateDateId}/vote`,
      { method: 'PUT', body },
    )
  }

  /** 投票集計。BE のパスは `/votes`（`/votes/summary` ではない）。 */
  async function getVoteSummary(villageId: string, meetupId: string) {
    const res = await api<{ data: VillageMeetupVoteSummary }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/votes`,
    )
    return res.data
  }

  // ==========================================================================
  // F17.2 Wave1 ②寄合後半戦 — 出欠 / コメント / 決まったこと / 宿題TODO
  // 設計書: docs/features/F17.2_village_events_activation.md §4
  // ==========================================================================

  /** 自分の出欠を登録/更新する（村人・CONFIRMED のみ・冪等 upsert）。 */
  async function upsertAttendance(
    villageId: string,
    meetupId: string,
    body: VillageMeetupAttendanceUpsertRequest,
  ) {
    const res = await api<{ data: VillageMeetupAttendanceResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/attendance`,
      { method: 'PUT', body },
    )
    return res.data
  }

  /** 出欠一覧を取得する（村人・村ニックネーム表示・作成順）。 */
  async function listAttendances(
    villageId: string,
    meetupId: string,
    params?: VillageMeetupSubResourceListParams,
  ) {
    const res = await api<{ data: VillageMeetupAttendanceResponse[] }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/attendances${buildVillageApiQuery(params)}`,
    )
    return res.data
  }

  /** コメント一覧を取得する（村人・作成日昇順）。 */
  async function listComments(
    villageId: string,
    meetupId: string,
    params?: VillageMeetupSubResourceListParams,
  ) {
    const res = await api<{ data: VillageMeetupCommentResponse[] }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/comments${buildVillageApiQuery(params)}`,
    )
    return res.data
  }

  /** コメントを投稿する（村人）。 */
  async function createComment(
    villageId: string,
    meetupId: string,
    body: VillageMeetupCommentCreateRequest,
  ) {
    const res = await api<{ data: VillageMeetupCommentResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/comments`,
      { method: 'POST', body },
    )
    return res.data
  }

  /** コメントを論理削除する（投稿者本人＋村長/長老のみ）。BE は 204 No Content。 */
  async function deleteComment(villageId: string, meetupId: string, commentId: string): Promise<void> {
    await api(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/comments/${commentId}`,
      { method: 'DELETE' },
    )
  }

  /** 宿題一覧を取得する（村人・作成順）。 */
  async function listTodos(
    villageId: string,
    meetupId: string,
    params?: VillageMeetupSubResourceListParams,
  ) {
    const res = await api<{ data: VillageMeetupTodoResponse[] }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/todos${buildVillageApiQuery(params)}`,
    )
    return res.data
  }

  /** 宿題を作成する（幹事＋村長/長老・assigneeUserId 省略時は未割当）。 */
  async function createTodo(
    villageId: string,
    meetupId: string,
    body: VillageMeetupTodoCreateRequest,
  ) {
    const res = await api<{ data: VillageMeetupTodoResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/todos`,
      { method: 'POST', body },
    )
    return res.data
  }

  /** 未割当の宿題を自分に割り当てる（手挙げ・村人本人）。 */
  async function claimTodo(villageId: string, meetupId: string, todoId: string) {
    const res = await api<{ data: VillageMeetupTodoResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/todos/${todoId}/claim`,
      { method: 'POST' },
    )
    return res.data
  }

  /** 宿題を完了にする（手挙げ者本人＋幹事のみ）。 */
  async function completeTodo(villageId: string, meetupId: string, todoId: string) {
    const res = await api<{ data: VillageMeetupTodoResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/todos/${todoId}/complete`,
      { method: 'POST' },
    )
    return res.data
  }

  /** 宿題を手放す（未割当へ戻す・本人のみ）。 */
  async function releaseTodo(villageId: string, meetupId: string, todoId: string) {
    const res = await api<{ data: VillageMeetupTodoResponse }>(
      `/api/v1/villages/${villageId}/meetups/${meetupId}/todos/${todoId}/release`,
      { method: 'POST' },
    )
    return res.data
  }

  // ==========================================================================
  // 村史
  // ==========================================================================

  /**
   * 村史一覧（年月降順）を取得する。
   *
   * BE は `ApiResponse<List<ChronicleResponse>>` を返す（`{ items, total }` の
   * エンベロープではなく素の配列）。ページングも未対応のため引数は villageId のみ。
   */
  async function listChronicles(villageId: string) {
    const res = await api<{ data: VillageChronicleResponse[] }>(
      `/api/v1/villages/${villageId}/chronicles`,
    )
    return res.data
  }

  /**
   * 指定月の村史を取得する。
   *
   * @param yearMonth ISO `YYYY-MM-DD` 形式（BE は `LocalDate` を受ける）。
   *                  村史の ID（UUID）ではないので注意。
   */
  async function getChronicle(villageId: string, yearMonth: string) {
    const res = await api<{ data: VillageChronicleResponse }>(
      `/api/v1/villages/${villageId}/chronicles/${yearMonth}`,
    )
    return res.data
  }

  // ==========================================================================
  // ご縁スコア
  //
  // F17.2 Wave3 ⑤でランキング表示は廃止済み（AC-23）。FE からの取得関数は撤去し、
  // 加入前相性表示は useVillageAffinityApi().getMyAffinity() へ置き換えた
  // （docs/features/F17.2_village_events_activation.md §8.2）。
  // ==========================================================================

  // ==========================================================================
  // 巡礼
  // ==========================================================================

  async function getTodaysPilgrimage() {
    const res = await api<{ data: VillagePilgrimageRecommendationResponse }>(
      '/api/v1/me/pilgrimage/today',
    )
    return res.data
  }

  async function recordVisit(recommendationId: string, body?: VillagePilgrimageVisitRecordRequest) {
    const res = await api<{ data: VillagePilgrimageVisitResponse }>(
      `/api/v1/me/pilgrimage/${recommendationId}/visit`,
      { method: 'POST', body },
    )
    return res.data
  }

  async function listMyVisits(page?: number, size?: number) {
    const res = await api<{ data: VillagePilgrimageVisitResponse[] }>(
      `/api/v1/me/pilgrimage/history${buildVillageApiQuery({ page, size })}`,
    )
    return res.data
  }

  // ==========================================================================
  // ニュースレター
  // ==========================================================================

  /**
   * 村のニュースレター設定を取得する。
   * BE: `GET /api/v1/villages/{id}/newsletter` → `NewsletterSettingsResponse`
   * （`{villageId, settings: WEEKLY/MONTHLY の 0〜2 件, optedOut: 個人の受信停止状態}`）。
   */
  async function getNewsletterSettings(villageId: string) {
    const res = await api<{ data: VillageNewsletterSettingsResponse }>(
      `/api/v1/villages/${villageId}/newsletter`,
    )
    return res.data
  }

  /**
   * 指定頻度（WEEKLY / MONTHLY）の配信設定を upsert する（HEADMAN / ELDER のみ）。
   * BE: `PUT /api/v1/villages/{id}/newsletter`。body は `{frequency, isEnabled}`
   * （frequency のみだと 400）。戻りは upsert した **単一** の `NewsletterSettingResponse`。
   */
  async function updateNewsletterSettings(
    villageId: string,
    body: VillageNewsletterSettingUpdateRequest,
  ) {
    const res = await api<{ data: VillageNewsletterSetting }>(
      `/api/v1/villages/${villageId}/newsletter`,
      { method: 'PUT', body },
    )
    return res.data
  }

  /**
   * 当該ユーザーをニュースレターから opt-out する（村人全員操作可）。
   * BE: `POST /opt-out` は **204 No Content**（本体なし）。戻り値なし。
   */
  async function optOut(villageId: string): Promise<void> {
    await api(
      `/api/v1/villages/${villageId}/newsletter/opt-out`,
      { method: 'POST' },
    )
  }

  /**
   * 当該ユーザーの opt-out を解除する（= opt-in に戻す）。
   * BE: `DELETE /opt-out` は **204 No Content**（本体なし）。戻り値なし。
   */
  async function optIn(villageId: string): Promise<void> {
    await api(
      `/api/v1/villages/${villageId}/newsletter/opt-out`,
      { method: 'DELETE' },
    )
  }

  async function listSendLogs(villageId: string, frequency: VillageNewsletterFrequency) {
    const res = await api<{ data: VillageNewsletterSendLogResponse[] }>(
      `/api/v1/villages/${villageId}/newsletter/send-logs?frequency=${frequency}`,
    )
    return res.data
  }

  return {
    createMeetup,
    listMeetups,
    getMeetup,
    updateMeetup,
    confirmMeetup,
    cancelMeetup,
    addCandidateDate,
    removeCandidateDate,
    castVote,
    getVoteSummary,
    // F17.2 Wave1 ②寄合後半戦
    upsertAttendance,
    listAttendances,
    listComments,
    createComment,
    deleteComment,
    listTodos,
    createTodo,
    claimTodo,
    completeTodo,
    releaseTodo,
    listChronicles,
    getChronicle,
    getTodaysPilgrimage,
    recordVisit,
    listMyVisits,
    getNewsletterSettings,
    updateNewsletterSettings,
    optOut,
    optIn,
    listSendLogs,
  }
}
