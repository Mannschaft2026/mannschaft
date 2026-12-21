import type {
  DailyAttendanceListResponse,
  DailyAttendanceResponse,
  DailyAttendanceUpdateRequest,
  DailyRollCallRequest,
  DailyRollCallSummary,
  DailyRollCallStartCandidatesResponse,
  AttendanceHistoryItem,
} from '~/types/school'
import type { components } from '~/types/generated'

interface ApiResponse<T> {
  data: T
}

/** POST 日次点呼で実サーバーが返す集計。BE は全フィールドを明示設定する。 */
type DailyRollCallSummaryWire = Required<Pick<components['schemas']['DailyRollCallSummary'],
  'attendanceDate' | 'teamId' | 'totalCount' | 'presentCount' | 'absentCount' | 'undecidedCount'>>

export function useDailyRollCallApi() {
  const api = useApi()

  async function getDailyAttendance(
    teamId: string,
    date: string,
  ): Promise<DailyAttendanceListResponse> {
    const res = await api<ApiResponse<DailyAttendanceListResponse>>(
      `/api/v1/teams/${teamId}/attendance/daily?date=${date}`,
    )
    return res.data
  }

  async function getStartCandidates(
    teamId: string,
    date: string,
    page: number,
    size: number,
  ): Promise<DailyRollCallStartCandidatesResponse> {
    const res = await api<ApiResponse<DailyRollCallStartCandidatesResponse>>(
      `/api/v1/teams/${teamId}/attendance/daily/start-candidates?date=${date}&page=${page}&size=${size}`,
    )
    return res.data
  }

  async function submitRollCall(
    teamId: string,
    body: DailyRollCallRequest,
  ): Promise<DailyRollCallSummary> {
    const res = await api<ApiResponse<DailyRollCallSummaryWire>>(
      `/api/v1/teams/${teamId}/attendance/daily/roll-call`,
      { method: 'POST', body },
    )
    // BE の presentCount は ATTENDING と PARTIAL の合算。UI は別々に表示するため、
    // 同じ request の PARTIAL 件数だけを差し引いて復元する。
    const partial = body.entries.filter((entry) => entry.status === 'PARTIAL').length
    return {
      date: res.data.attendanceDate,
      teamId: res.data.teamId,
      total: res.data.totalCount,
      attending: res.data.presentCount - partial,
      partial,
      absent: res.data.absentCount,
      undecided: res.data.undecidedCount,
    }
  }

  async function updateDailyRecord(
    teamId: string,
    recordId: number,
    body: DailyAttendanceUpdateRequest,
  ): Promise<DailyAttendanceResponse> {
    const res = await api<ApiResponse<DailyAttendanceResponse>>(
      `/api/v1/teams/${teamId}/attendance/daily/${recordId}`,
      { method: 'PATCH', body },
    )
    return res.data
  }

  async function getMyAttendanceHistory(
    from: string,
    to: string,
  ): Promise<AttendanceHistoryItem[]> {
    const res = await api<ApiResponse<AttendanceHistoryItem[]>>(
      `/api/v1/me/attendance/daily?from=${from}&to=${to}`,
    )
    return res.data
  }

  return {
    getDailyAttendance,
    getStartCandidates,
    submitRollCall,
    updateDailyRecord,
    getMyAttendanceHistory,
  }
}
