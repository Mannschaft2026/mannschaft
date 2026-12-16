import type { MonthlyStatisticsResponse, StudentTermStatisticsResponse } from '~/types/school'

interface ApiResponse<T> {
  data: T
}

export function useAttendanceStatisticsApi() {
  const api = useApi()

  async function getMonthlyStatistics(
    teamId: string,
    year: number,
    month: number,
  ): Promise<MonthlyStatisticsResponse> {
    const res = await api<ApiResponse<MonthlyStatisticsResponse>>(
      `/api/v1/teams/${teamId}/attendance/statistics/monthly?year=${year}&month=${month}`,
    )
    return res.data
  }

  async function getTermStatistics(
    teamId: number,
    from: string,
    to: string,
  ): Promise<StudentTermStatisticsResponse> {
    const res = await api<ApiResponse<StudentTermStatisticsResponse>>(
      `/api/v1/me/attendance/statistics/term?teamId=${teamId}&from=${from}&to=${to}`,
    )
    return res.data
  }

  async function exportCsv(teamId: string, from: string, to: string): Promise<Blob> {
    const params = new URLSearchParams({ from, to })
    return api(`/api/v1/teams/${teamId}/attendance/export?${params}`, { responseType: 'blob' as const })
  }

  return { getMonthlyStatistics, getTermStatistics, exportCsv }
}
