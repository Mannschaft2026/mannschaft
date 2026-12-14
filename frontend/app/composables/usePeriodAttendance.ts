import { ref, type Ref } from 'vue'
import { isAttendanceForbiddenError } from '~/composables/useAttendancePermissions'
import { createLatestGuard } from '~/utils/latestRequest'
import type {
  CandidateItem,
  PeriodAttendanceEntry,
  PeriodAttendanceSummary,
  PeriodAttendanceStartCandidatesResponse,
} from '~/types/school'

export function usePeriodAttendance(teamId: Ref<string>) {
  const api = usePeriodAttendanceApi()
  const { success: notifySuccess } = useNotification()
  const { handleApiError } = useErrorHandler()
  const { t } = useI18n()

  const candidates = ref<CandidateItem[]>([])
  const startCandidates = ref<PeriodAttendanceStartCandidatesResponse | null>(null)
  const loading = ref(false)
  const submitting = ref(false)
  const lastSummary = ref<PeriodAttendanceSummary | null>(null)
  const loadFailed = ref(false)
  const conflict = ref(false)
  // 閲覧が 403 のとき true。握りつぶさず画面で「権限がありません」を明示する（AC-18）
  const forbidden = ref(false)
  const latestRequest = createLatestGuard()

  async function loadCandidates(periodNumber: number, date: string): Promise<void> {
    const isLatest = latestRequest.next()
    const requestedTeamId = teamId.value
    loading.value = true
    try {
      const res = await api.getPeriodCandidates(requestedTeamId, periodNumber, date)
      if (!isLatest() || requestedTeamId !== teamId.value) return
      candidates.value = res.candidates
      forbidden.value = false
    } catch (e) {
      if (!isLatest() || requestedTeamId !== teamId.value) return
      if (isAttendanceForbiddenError(e)) {
        forbidden.value = true
        return
      }
      handleApiError(e, 'school.attendance.period.load')
    } finally {
      if (isLatest()) loading.value = false
    }
  }

  function resetForScope(): void {
    latestRequest.next()
    loading.value = false
    candidates.value = []
    startCandidates.value = null
    forbidden.value = false
    loadFailed.value = false
    conflict.value = false
  }

  async function loadStartCandidates(
    periodNumber: number,
    date: string,
    page: number,
    size: number,
  ): Promise<boolean> {
    const isLatest = latestRequest.next()
    const requestedTeamId = teamId.value
    loading.value = true
    loadFailed.value = false
    startCandidates.value = null
    try {
      const res = await api.getStartCandidates(requestedTeamId, periodNumber, date, page, size)
      if (!isLatest() || requestedTeamId !== teamId.value) return false
      startCandidates.value = res
      forbidden.value = false
      return true
    } catch (e) {
      if (!isLatest() || requestedTeamId !== teamId.value) return false
      if (isAttendanceForbiddenError(e)) {
        forbidden.value = true
        return false
      }
      loadFailed.value = true
      handleApiError(e, 'school.attendance.period.load')
      return false
    } finally {
      if (isLatest()) loading.value = false
    }
  }

  async function submitPeriodAttendance(
    periodNumber: number,
    date: string,
    entries: PeriodAttendanceEntry[],
    isCurrent: () => boolean = () => true,
    onForbidden?: () => void,
  ): Promise<PeriodAttendanceSummary | null> {
    // 二重送信防止: 提出中の再呼び出しは API を叩かない
    if (submitting.value) return null
    submitting.value = true
    conflict.value = false
    try {
      const summary = await api.submitPeriodAttendance(teamId.value, periodNumber, {
        attendanceDate: date,
        entries,
      })
      if (!isCurrent()) return null
      lastSummary.value = summary
      notifySuccess(t('school.attendance.period.submitSuccess'))
      return summary
    } catch (e) {
      if (!isCurrent()) return null
      if (isAttendanceForbiddenError(e)) onForbidden?.()
      if (isConflictError(e)) {
        conflict.value = true
        return null
      }
      handleApiError(e, 'school.attendance.period.submit')
      return null
    } finally {
      submitting.value = false
    }
  }

  return {
    candidates,
    startCandidates,
    loading,
    submitting,
    lastSummary,
    loadFailed,
    conflict,
    forbidden,
    loadCandidates,
    loadStartCandidates,
    resetForScope,
    submitPeriodAttendance,
  }
}

function isConflictError(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'statusCode' in error
    && (error as { statusCode?: unknown }).statusCode === 409
}
