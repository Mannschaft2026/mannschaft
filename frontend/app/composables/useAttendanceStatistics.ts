import { ref, type Ref } from 'vue'
import { downloadBlob } from '~/utils/downloadBlob'
import type { MonthlyStatisticsResponse, StudentTermStatisticsResponse } from '~/types/school'

export function useAttendanceStatistics(teamId: Ref<string>) {
  const api = useAttendanceStatisticsApi()
  const { resolveTeamNumericId } = useScopeNumericId()
  const { error: notifyError } = useNotification()
  const { t } = useI18n()

  const monthlyStats = ref<MonthlyStatisticsResponse | null>(null)
  const termStats = ref<StudentTermStatisticsResponse | null>(null)
  const loadingMonthly = ref(false)
  const loadingTerm = ref(false)
  const exporting = ref(false)

  async function loadMonthlyStatistics(year: number, month: number): Promise<void> {
    loadingMonthly.value = true
    try {
      monthlyStats.value = await api.getMonthlyStatistics(teamId.value, year, month)
    } catch {
      notifyError(t('school.statistics.title'))
    } finally {
      loadingMonthly.value = false
    }
  }

  async function loadTermStatistics(from: string, to: string): Promise<void> {
    loadingTerm.value = true
    try {
      termStats.value = await api.getTermStatistics(await resolveTeamNumericId(teamId.value), from, to)
    } catch {
      notifyError(t('school.statistics.title'))
    } finally {
      loadingTerm.value = false
    }
  }

  async function downloadCsv(from: string, to: string): Promise<void> {
    if (exporting.value) return
    exporting.value = true
    try {
      const blob = await api.exportCsv(teamId.value, from, to)
      downloadBlob(blob, `attendance_${from}_${to}.csv`)
    } catch {
      notifyError(t('school.statistics.exportError'))
    } finally {
      exporting.value = false
    }
  }

  return {
    monthlyStats,
    termStats,
    loadingMonthly,
    loadingTerm,
    exporting,
    loadMonthlyStatistics,
    loadTermStatistics,
    downloadCsv,
  }
}
