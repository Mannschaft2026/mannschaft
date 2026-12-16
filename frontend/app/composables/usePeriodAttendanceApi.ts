import type {
  PeriodAttendanceListResponse,
  PeriodAttendanceResponse,
  PeriodAttendanceRequest,
  PeriodAttendanceSummary,
  PeriodAttendanceUpdateRequest,
  PeriodCandidatesResponse,
  StudentTimelineResponse,
  ChildSchoolAttendanceTimeline,
  PeriodAttendanceStartCandidatesResponse,
} from '~/types/school'

interface ApiResponse<T> {
  data: T
}

export function usePeriodAttendanceApi() {
  const api = useApi()

  async function getPeriodAttendance(
    teamId: string,
    date: string,
    periodNumber: number,
  ): Promise<PeriodAttendanceListResponse> {
    const res = await api<ApiResponse<PeriodAttendanceListResponse>>(
      `/api/v1/teams/${teamId}/attendance/periods?date=${date}&periodNumber=${periodNumber}`,
    )
    return res.data
  }

  async function getPeriodCandidates(
    teamId: string,
    periodNumber: number,
    date: string,
  ): Promise<PeriodCandidatesResponse> {
    const res = await api<ApiResponse<PeriodCandidatesResponse>>(
      `/api/v1/teams/${teamId}/attendance/periods/${periodNumber}/candidates?date=${date}`,
    )
    return res.data
  }

  async function getStartCandidates(
    teamId: string,
    periodNumber: number,
    date: string,
    page: number,
    size: number,
  ): Promise<PeriodAttendanceStartCandidatesResponse> {
    const res = await api<ApiResponse<PeriodAttendanceStartCandidatesResponse>>(
      `/api/v1/teams/${teamId}/attendance/periods/${periodNumber}/start-candidates?date=${date}&page=${page}&size=${size}`,
    )
    return res.data
  }

  async function submitPeriodAttendance(
    teamId: string,
    periodNumber: number,
    body: PeriodAttendanceRequest,
  ): Promise<PeriodAttendanceSummary> {
    const res = await api<ApiResponse<PeriodAttendanceSummary>>(
      `/api/v1/teams/${teamId}/attendance/periods/${periodNumber}`,
      { method: 'POST', body },
    )
    return res.data
  }

  async function updatePeriodRecord(
    teamId: string,
    recordId: number,
    body: PeriodAttendanceUpdateRequest,
  ): Promise<PeriodAttendanceResponse> {
    const res = await api<ApiResponse<PeriodAttendanceResponse>>(
      `/api/v1/teams/${teamId}/attendance/periods/${recordId}`,
      { method: 'PATCH', body },
    )
    return res.data
  }

  async function getMyTimeline(date: string): Promise<StudentTimelineResponse> {
    const res = await api<ApiResponse<StudentTimelineResponse>>(
      `/api/v1/me/attendance/timeline?date=${date}`,
    )
    return res.data
  }

  /** 保護者本人として指定したケア対象の学校出欠を取得する。 */
  async function getChildTimeline(
    studentUserId: number,
    date: string,
    signal: AbortSignal,
  ): Promise<ChildSchoolAttendanceTimeline> {
    const res = await api<ApiResponse<ChildSchoolAttendanceTimeline>>(
      `/api/v1/me/attendance/children/${studentUserId}/timeline`,
      { query: { date }, signal },
    )
    return res.data
  }

  return {
    getPeriodAttendance,
    getPeriodCandidates,
    getStartCandidates,
    submitPeriodAttendance,
    updatePeriodRecord,
    getMyTimeline,
    getChildTimeline,
  }
}
