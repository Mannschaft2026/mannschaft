import { ref, type Ref } from 'vue'
import { isAttendanceForbiddenError } from '~/composables/useAttendancePermissions'
import { createLatestGuard } from '~/utils/latestRequest'
import type {
  DailyAttendanceResponse,
  DailyRollCallEntry,
  DailyRollCallSummary,
  DailyRollCallStartCandidatesResponse,
} from '~/types/school'

export function useDailyRollCall(teamId: Ref<string>) {
  const api = useDailyRollCallApi()
  const { success: notifySuccess } = useNotification()
  const { handleApiError } = useErrorHandler()
  const { t } = useI18n()

  const records = ref<DailyAttendanceResponse[]>([])
  const startCandidates = ref<DailyRollCallStartCandidatesResponse | null>(null)
  const loading = ref(false)
  const submitting = ref(false)
  const lastSummary = ref<DailyRollCallSummary | null>(null)
  const loadFailed = ref(false)
  const conflict = ref(false)
  // 閲覧が 403 のとき true。握りつぶさず画面で「権限がありません」を明示する（AC-18）
  const forbidden = ref(false)
  const latestRequest = createLatestGuard()

  async function loadRecords(date: string): Promise<void> {
    const isLatest = latestRequest.next()
    const requestedTeamId = teamId.value
    loading.value = true
    // 前の日付・失敗の状態を持ち越さない（取得失敗と成功0件を区別するため）。
    loadFailed.value = false
    records.value = []
    try {
      const res = await api.getDailyAttendance(requestedTeamId, date)
      if (!isLatest() || requestedTeamId !== teamId.value) return
      records.value = res.records
      forbidden.value = false
    } catch (e) {
      if (!isLatest() || requestedTeamId !== teamId.value) return
      if (isAttendanceForbiddenError(e)) {
        forbidden.value = true
        return
      }
      loadFailed.value = true
      handleApiError(e, 'school.attendance.dailyRollCall.load')
    } finally {
      if (isLatest()) loading.value = false
    }
  }

  function resetForScope(): void {
    latestRequest.next()
    loading.value = false
    records.value = []
    startCandidates.value = null
    forbidden.value = false
    loadFailed.value = false
    conflict.value = false
  }

  async function loadStartCandidates(date: string, page: number, size: number): Promise<boolean> {
    const isLatest = latestRequest.next()
    const requestedTeamId = teamId.value
    loading.value = true
    loadFailed.value = false
    startCandidates.value = null
    try {
      const res = await api.getStartCandidates(requestedTeamId, date, page, size)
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
      handleApiError(e, 'school.attendance.dailyRollCall.load')
      return false
    } finally {
      if (isLatest()) loading.value = false
    }
  }

  async function submitRollCall(
    date: string,
    entries: DailyRollCallEntry[],
    isCurrent: () => boolean = () => true,
    onForbidden?: () => void,
  ): Promise<DailyRollCallSummary | null> {
    // 二重送信防止: 提出中の再呼び出しは API を叩かない
    if (submitting.value) return null
    submitting.value = true
    conflict.value = false
    try {
      const summary = await api.submitRollCall(teamId.value, {
        attendanceDate: date,
        entries,
      })
      if (!isCurrent()) return null
      lastSummary.value = summary
      notifySuccess(t('school.attendance.dailyRollCall.submitSuccess'))
      return summary
    } catch (e) {
      if (!isCurrent()) return null
      if (isAttendanceForbiddenError(e)) onForbidden?.()
      if (isConflictError(e)) {
        conflict.value = true
        return null
      }
      handleApiError(e, 'school.attendance.dailyRollCall.submit')
      return null
    } finally {
      submitting.value = false
    }
  }

  return {
    records,
    startCandidates,
    loading,
    submitting,
    lastSummary,
    loadFailed,
    conflict,
    forbidden,
    loadRecords,
    loadStartCandidates,
    resetForScope,
    submitRollCall,
  }
}

function isConflictError(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'statusCode' in error
    && (error as { statusCode?: unknown }).statusCode === 409
}
