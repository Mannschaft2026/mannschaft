import type {
  CreateShiftScheduleRequest,
  ManualRemindResponse,
  ShiftScheduleResponse,
  ShiftStatusImpactAction,
  ShiftStatusImpactResponse,
  UpdateShiftScheduleRequest,
} from '~/types/shift'

export function useShiftApi() {
  const api = useApi()
  const BASE = '/api/v1/shifts/schedules'

  /**
   * チームのシフトスケジュール一覧を取得する。
   * @param teamId チーム ID
   * @param from  期間開始日（YYYY-MM-DD）省略可
   * @param to    期間終了日（YYYY-MM-DD）省略可
   */
  async function listSchedules(
    teamId: number,
    from?: string,
    to?: string,
  ): Promise<ShiftScheduleResponse[]> {
    const query = new URLSearchParams()
    query.set('teamId', String(teamId))
    if (from) query.set('from', from)
    if (to) query.set('to', to)
    const res = await api<{ data: ShiftScheduleResponse[] }>(`${BASE}?${query.toString()}`)
    return res.data
  }

  /**
   * シフトスケジュール詳細を取得する。
   * @param scheduleId スケジュール ID
   */
  async function getSchedule(scheduleId: number): Promise<ShiftScheduleResponse> {
    const res = await api<{ data: ShiftScheduleResponse }>(`${BASE}/${scheduleId}`)
    return res.data
  }

  /**
   * シフトスケジュール詳細を取得する（board.vue 互換エイリアス）。
   * @param scheduleId スケジュール ID
   */
  async function getShiftSchedule(scheduleId: number): Promise<{ data: ShiftScheduleResponse }> {
    return api<{ data: ShiftScheduleResponse }>(`${BASE}/${scheduleId}`)
  }

  /**
   * シフトスケジュールを作成する。
   * @param teamId  チーム ID
   * @param payload 作成リクエスト
   */
  async function createSchedule(
    teamId: number,
    payload: CreateShiftScheduleRequest,
  ): Promise<ShiftScheduleResponse> {
    const query = new URLSearchParams()
    query.set('teamId', String(teamId))
    const res = await api<{ data: ShiftScheduleResponse }>(`${BASE}?${query.toString()}`, {
      method: 'POST',
      body: payload,
    })
    return res.data
  }

  /**
   * シフトスケジュールを更新する。
   * @param scheduleId スケジュール ID
   * @param payload    更新リクエスト
   */
  async function updateSchedule(
    scheduleId: number,
    payload: UpdateShiftScheduleRequest,
  ): Promise<ShiftScheduleResponse> {
    const res = await api<{ data: ShiftScheduleResponse }>(`${BASE}/${scheduleId}`, {
      method: 'PATCH',
      body: payload,
    })
    return res.data
  }

  /**
   * シフトスケジュールを削除する（論理削除）。
   * @param scheduleId スケジュール ID
   */
  async function deleteSchedule(scheduleId: number): Promise<void> {
    await api(`${BASE}/${scheduleId}`, { method: 'DELETE' })
  }

  /**
   * シフトスケジュールのステータスを遷移する。
   * @param scheduleId スケジュール ID
   * @param status     遷移先ステータス
   */
  async function transitionStatus(
    scheduleId: number,
    status: string,
  ): Promise<ShiftScheduleResponse> {
    const query = new URLSearchParams()
    query.set('status', status)
    const res = await api<{ data: ShiftScheduleResponse }>(
      `${BASE}/${scheduleId}/transition?${query.toString()}`,
      { method: 'POST' },
    )
    return res.data
  }

  /**
   * アーカイブ済みシフト表を公開に戻す（ARCHIVED → PUBLISHED。CMP-261203-1211）。
   * 汎用の遷移 API は ARCHIVED → PUBLISHED を 409 で拒否するため、解除は専用 API で行う。
   * 期間終了から7日以内（409 SHIFT_050）・公開履歴あり（409 SHIFT_051）のときだけ成功する。通知は出ない。
   * @param scheduleId スケジュール ID
   */
  async function unarchiveSchedule(scheduleId: number): Promise<ShiftScheduleResponse> {
    const res = await api<{ data: ShiftScheduleResponse }>(`${BASE}/${scheduleId}/unarchive`, {
      method: 'POST',
    })
    return res.data
  }

  /**
   * アーカイブ／アーカイブ解除の影響件数（ToDo の取消・再開件数）を取得する。確認ダイアログ用の見込み値。
   * @param scheduleId スケジュール ID
   * @param action     ARCHIVE（PUBLISHED のシフト表）または UNARCHIVE（ARCHIVED のシフト表）
   */
  async function getStatusImpact(
    scheduleId: number,
    action: ShiftStatusImpactAction,
  ): Promise<ShiftStatusImpactResponse> {
    const query = new URLSearchParams()
    query.set('action', action)
    const res = await api<{ data: ShiftStatusImpactResponse }>(
      `${BASE}/${scheduleId}/status-impact?${query.toString()}`,
    )
    return res.data
  }

  /**
   * シフトスケジュールを複製する。
   * @param scheduleId 複製元スケジュール ID
   */
  async function duplicateSchedule(scheduleId: number): Promise<ShiftScheduleResponse> {
    const res = await api<{ data: ShiftScheduleResponse }>(`${BASE}/${scheduleId}/duplicate`, {
      method: 'POST',
    })
    return res.data
  }

  /** 希望未提出者へ手動リマインドを送信する。 */
  async function remindUnsubmitted(scheduleId: number): Promise<ManualRemindResponse> {
    const res = await api<{ data: ManualRemindResponse }>(`${BASE}/${scheduleId}/remind`, {
      method: 'POST',
    })
    return res.data
  }

  return {
    listSchedules,
    getSchedule,
    getShiftSchedule,
    createSchedule,
    updateSchedule,
    deleteSchedule,
    transitionStatus,
    unarchiveSchedule,
    getStatusImpact,
    duplicateSchedule,
    remindUnsubmitted,
  }
}
