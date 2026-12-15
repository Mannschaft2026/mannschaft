import { computed, ref, watch, type Ref } from 'vue'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import type { AtRiskStudentResponse, EvaluationStatus } from '~/types/school'

type RiskListPhase = 'loading' | 'ready' | 'forbidden' | 'error'

export function useAttendanceEvaluation(teamSlug: Ref<string>) {
  const evaluationApi = useAttendanceEvaluationApi()
  const { success, error: notifyError } = useNotification()
  const { t } = useI18n()

  const atRiskStudents = ref<AtRiskStudentResponse[]>([])
  const listPhase = ref<RiskListPhase>('loading')
  const loading = computed(() => listPhase.value === 'loading')
  const evaluating = ref(false)
  const resolving = ref(false)
  const statusFilter = ref<EvaluationStatus[]>([])

  let listRequest = 0

  watch(teamSlug, () => {
    listRequest++
    atRiskStudents.value = []
    listPhase.value = 'loading'
  }, { flush: 'sync' })

  async function loadAtRiskStudents(teamId: string): Promise<void> {
    if (teamId !== teamSlug.value) return
    const request = ++listRequest
    atRiskStudents.value = []
    listPhase.value = 'loading'
    try {
      const students = await evaluationApi.getAtRiskStudents(
        teamId,
        statusFilter.value.length > 0 ? statusFilter.value : undefined,
      )
      if (request !== listRequest) return
      atRiskStudents.value = students
      listPhase.value = 'ready'
    } catch (error) {
      if (request !== listRequest) return
      listPhase.value = getLoadErrorHttpStatus(error) === 403 ? 'forbidden' : 'error'
    }
  }

  async function runEvaluation(studentId: number, ruleId: number, teamId: string): Promise<void> {
    evaluating.value = true
    try {
      await evaluationApi.evaluateStudent(studentId, ruleId)
      success(t('school.requirements.evaluationSuccess'))
      await loadAtRiskStudents(teamId)
    } catch {
      notifyError(t('school.requirements.loadError'))
    } finally {
      evaluating.value = false
    }
  }

  async function resolveViolation(evaluationId: number, note: string, teamId: string): Promise<void> {
    resolving.value = true
    try {
      await evaluationApi.resolveViolation(evaluationId, { resolutionNote: note })
      success(t('school.requirements.resolveSuccess'))
      await loadAtRiskStudents(teamId)
    } catch {
      notifyError(t('school.requirements.loadError'))
    } finally {
      resolving.value = false
    }
  }

  return {
    atRiskStudents,
    loading,
    listPhase,
    evaluating,
    resolving,
    statusFilter,
    loadAtRiskStudents,
    runEvaluation,
    resolveViolation,
  }
}
