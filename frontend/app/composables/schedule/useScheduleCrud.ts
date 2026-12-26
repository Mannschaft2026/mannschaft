/**
 * 共有スケジュール CRUD / カテゴリ / 招待 / カレンダー月次 / グローバル操作。
 *
 * 提供する関数:
 * - CRUD:       listSchedules / getSchedule / createSchedule / updateSchedule / deleteSchedule / cancelSchedule / duplicateSchedule
 * - カテゴリ:   getCategories / createCategory / updateCategory / deleteCategory
 * - 招待:       getScheduleInvitations / acceptScheduleInvitation / rejectScheduleInvitation / confirmScheduleInvitation
 * - カレンダー: getCalendarMonth / getCalendarRange
 * - グローバル: remindSchedule
 *
 * 出欠回答（respondToSchedule）は useScheduleAttendance.respondAttendance に一本化済み
 * （PATCH /api/v1/schedules/{id}/responses への重複実装だったため削除）。
 */
import type { ScheduleInvitationResponse } from '~/types/schedule'
import type { components } from '~/types/generated'

type CreateEventCategoryRequest = components['schemas']['CreateEventCategoryRequest']
type UpdateEventCategoryRequest = components['schemas']['UpdateEventCategoryRequest']
type CalendarLayerResponse = components['schemas']['CalendarLayerResponse']
type CalendarLayerUpdateRequest = components['schemas']['CalendarLayerUpdateRequest']

/** レイヤー設定 API のパススコープ種別（F03.19 §4.4）。PERSONAL の scopeId は常に 0。 */
export type CalendarLayerScopeType = 'PERSONAL' | 'TEAM' | 'ORGANIZATION'

export function useScheduleCrud() {
  const api = useApi()
  const { buildDayStartStr, buildDayEndStr } = useDatetime()

  function buildBase(scopeType: 'team' | 'organization', scopeId: string) {
    return scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
  }

  // === Shared Schedule CRUD ===
  async function listSchedules(
    scopeType: 'team' | 'organization',
    scopeId: string,
    params?: {
      from?: string
      to?: string
      status?: string
      categoryId?: number
      page?: number
      size?: number
    },
  ) {
    const query = new URLSearchParams()
    if (params?.from) query.set('from', params.from)
    if (params?.to) query.set('to', params.to)
    if (params?.status) query.set('status', params.status)
    if (params?.categoryId) query.set('categoryId', String(params.categoryId))
    query.set('page', String(params?.page ?? 0))
    query.set('size', String(params?.size ?? 50))
    // BE（Org/TeamScheduleController#listSchedules）は ApiResponse<List<ScheduleResponse>> を返し、
    // meta を一切送らない。かつてここに meta を宣言していたが実体が無く、
    // 読めば常に undefined になる幽霊フィールドだった（CMP-260912-1823）。
    return api<{ data: unknown[] }>(`${buildBase(scopeType, scopeId)}/schedules?${query}`)
  }

  async function getSchedule(
    scopeType: 'team' | 'organization',
    scopeId: string,
    scheduleId: number,
  ) {
    return api<{ data: unknown }>(`${buildBase(scopeType, scopeId)}/schedules/${scheduleId}`)
  }

  async function createSchedule(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: Record<string, unknown>,
  ) {
    return api<{ data: unknown }>(`${buildBase(scopeType, scopeId)}/schedules`, {
      method: 'POST',
      body,
    })
  }

  async function updateSchedule(
    scopeType: 'team' | 'organization',
    scopeId: string,
    scheduleId: number,
    body: Record<string, unknown>,
    updateScope?: 'THIS_ONLY' | 'THIS_AND_FOLLOWING',
  ) {
    const query = updateScope ? `?updateScope=${updateScope}` : ''
    return api<{ data: unknown }>(`${buildBase(scopeType, scopeId)}/schedules/${scheduleId}${query}`, {
      method: 'PATCH',
      body,
    })
  }

  async function deleteSchedule(
    scopeType: 'team' | 'organization',
    scopeId: string,
    scheduleId: number,
    editScope?: string,
  ) {
    const query = editScope ? `?editScope=${editScope}` : ''
    return api(`${buildBase(scopeType, scopeId)}/schedules/${scheduleId}${query}`, {
      method: 'DELETE',
    })
  }

  async function cancelSchedule(
    scopeType: 'team' | 'organization',
    scopeId: string,
    scheduleId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/schedules/${scheduleId}/cancel`, {
      method: 'POST',
    })
  }

  // === 機能55: 予約タスク取消（PENDING のみ・204/404/409） ===
  async function cancelScheduledTask(
    scopeType: 'team' | 'organization',
    scopeId: string,
    scheduleId: number,
    taskId: string,
  ) {
    return api(
      `${buildBase(scopeType, scopeId)}/schedules/${scheduleId}/scheduled-tasks/${taskId}`,
      { method: 'DELETE' },
    )
  }

  // === Duplicate ===
  async function duplicateSchedule(
    scopeType: 'team' | 'organization',
    scopeId: string,
    scheduleId: number,
  ) {
    return api<{ data: unknown }>(
      `${buildBase(scopeType, scopeId)}/schedules/${scheduleId}/duplicate`,
      { method: 'POST' },
    )
  }

  // === Calendar View ===
  async function getCalendarMonth(
    year: number,
    month: number,
    scopeType?: string,
    scopeId?: number,
  ) {
    const pad = (n: number) => String(n).padStart(2, '0')
    const lastDay = new Date(year, month, 0).getDate()
    // 暦日の月境界をユーザーTZの 00:00:00 / 23:59:59 として送る（Issue #2508 Phase 2）。
    // ナイーブ連結は America/Santiago 等の「深夜0時にTZが切り替わる地域」で非存在時刻となり、
    // 範囲の下端が1時間欠ける。
    const from = buildDayStartStr(`${year}-${pad(month)}-01`)
    const to = buildDayEndStr(`${year}-${pad(month)}-${pad(lastDay)}`)
    if (scopeType === 'TEAM' && scopeId) {
      const query = new URLSearchParams()
      query.set('from', from)
      query.set('to', to)
      return api<{ data: unknown }>(`/api/v1/teams/${scopeId}/schedules?${query}`)
    }
    const query = new URLSearchParams()
    query.set('from', from)
    query.set('to', to)
    return api<{ data: unknown }>(`/api/v1/my/calendar?${query}`)
  }

  async function getCalendarRange(from: string, to: string) {
    const query = new URLSearchParams()
    query.set('from', from)
    query.set('to', to)
    return api<{ data: unknown }>(`/api/v1/my/calendar?${query}`)
  }

  /**
   * 統合カレンダーのレイヤー一覧（所属スコープ＋解決済み色＋表示可否）。
   * 予定の有無に依存せず全所属を返す（F03.19 §4.3・AC-01/AC-02）。月移動での再取得は不要（AC-03）。
   */
  async function getMyCalendarLayers() {
    return api<{ data: CalendarLayerResponse[] }>('/api/v1/me/calendar-layers')
  }

  /**
   * レイヤー設定の部分更新（F03.19 §4.4）。
   *
   * **部分更新セマンティクス**: 送らなかった項目は現在値のまま。
   * `color` だけ送れば `hidden` は保たれる（AC-08b）。`color: null` は「変更しない」であって
   * 「自動色へ戻す」ではない — 自動色へ戻すのは {@link deleteMyCalendarLayer}（§4.5）。
   * そのため本関数は `color`/`hidden` に `null` を積まず、**指定されたキーだけを送る**。
   */
  async function updateMyCalendarLayer(
    scopeType: CalendarLayerScopeType,
    scopeId: number,
    patch: CalendarLayerUpdateRequest,
  ) {
    const body: CalendarLayerUpdateRequest = {}
    if (patch.color !== undefined) body.color = patch.color
    if (patch.hidden !== undefined) body.hidden = patch.hidden
    return api<{ data: CalendarLayerResponse }>(
      `/api/v1/me/calendar-layers/${scopeType}/${scopeId}`,
      { method: 'PATCH', body },
    )
  }

  /**
   * レイヤー設定の削除＝自動色へ戻す（F03.19 §4.5）。
   * 設定行が無くても 204（冪等）。応答本文は無い。
   */
  async function deleteMyCalendarLayer(scopeType: CalendarLayerScopeType, scopeId: number) {
    return api(`/api/v1/me/calendar-layers/${scopeType}/${scopeId}`, { method: 'DELETE' })
  }

  // === Event Categories ===
  async function getCategories(scopeType: 'team' | 'organization', scopeId: string) {
    return api<{ data: unknown[] }>(`${buildBase(scopeType, scopeId)}/event-categories`)
  }

  async function createCategory(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: CreateEventCategoryRequest,
  ) {
    return api<{ data: unknown }>(`${buildBase(scopeType, scopeId)}/event-categories`, {
      method: 'POST',
      body,
    })
  }

  // 更新・削除はチーム・組織共通の入口（EventCategoryCommonController）。スコープ配下の URL は無い。
  async function updateCategory(categoryId: number, body: UpdateEventCategoryRequest) {
    return api<{ data: unknown }>(`/api/v1/event-categories/${categoryId}`, { method: 'PATCH', body })
  }

  async function deleteCategory(categoryId: number) {
    return api(`/api/v1/event-categories/${categoryId}`, { method: 'DELETE' })
  }

  // === Global Schedule Actions ===
  async function remindSchedule(scheduleId: number) {
    return api(`/api/v1/schedules/${scheduleId}/remind`, { method: 'POST' })
  }

  // === Schedule Invitations ===
  async function getScheduleInvitations(scopeType: 'team' | 'organization', scopeId: string) {
    return api<{ data: ScheduleInvitationResponse[] }>(
      `${buildBase(scopeType, scopeId)}/schedule-invitations`,
    )
  }

  async function acceptScheduleInvitation(
    scopeType: 'team' | 'organization',
    scopeId: string,
    invitationId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/schedule-invitations/${invitationId}/accept`, {
      method: 'POST',
    })
  }

  async function rejectScheduleInvitation(
    scopeType: 'team' | 'organization',
    scopeId: string,
    invitationId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/schedule-invitations/${invitationId}/reject`, {
      method: 'POST',
    })
  }

  async function confirmScheduleInvitation(teamId: string, invitationId: number) {
    return api(`/api/v1/teams/${teamId}/schedule-invitations/${invitationId}/confirm`, {
      method: 'POST',
    })
  }

  return {
    listSchedules,
    getSchedule,
    createSchedule,
    updateSchedule,
    deleteSchedule,
    cancelSchedule,
    cancelScheduledTask,
    duplicateSchedule,
    getCalendarMonth,
    getCalendarRange,
    getMyCalendarLayers,
    updateMyCalendarLayer,
    deleteMyCalendarLayer,
    getCategories,
    createCategory,
    updateCategory,
    deleteCategory,
    remindSchedule,
    getScheduleInvitations,
    acceptScheduleInvitation,
    rejectScheduleInvitation,
    confirmScheduleInvitation,
  }
}
