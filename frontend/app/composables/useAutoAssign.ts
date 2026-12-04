import type {
  AssignmentRun,
  AssignmentParameters,
  AssignmentStrategyType,
} from '~/types/shift'

export function useAutoAssign(scheduleId: Ref<number>) {
  const shiftApi = useShiftApi()
  const runs = ref<AssignmentRun[]>([])
  const isRunning = ref(false)

  async function runAutoAssign(
    targetScheduleId: number,
    strategy: AssignmentStrategyType,
    params: AssignmentParameters,
  ): Promise<void> {
    isRunning.value = true
    try {
      const res = await shiftApi.runAutoAssign(targetScheduleId, {
        strategy,
        parameters: { ...params },
      })
      const run = (res as { data: AssignmentRun }).data
      if (scheduleId.value === targetScheduleId) {
        runs.value = [run, ...runs.value.filter((existing) => existing.id !== run.id)]
      }
    } finally {
      isRunning.value = false
    }
  }

  async function confirmAutoAssign(
    targetScheduleId: number,
    runId: number,
    assignmentIds: number[],
    scheduleVersion: number,
  ): Promise<void> {
    await shiftApi.confirmAutoAssign(targetScheduleId, { runId, assignmentIds, scheduleVersion })
  }

  async function revokeAutoAssign(targetScheduleId: number, runId: number): Promise<void> {
    await shiftApi.revokeAutoAssign(targetScheduleId, runId)
  }

  async function fetchRuns(targetScheduleId = scheduleId.value): Promise<void> {
    const res = await shiftApi.getAssignmentRuns(targetScheduleId)
    if (scheduleId.value === targetScheduleId) {
      runs.value = (res as { data: AssignmentRun[] }).data
    }
  }

  async function fetchRunDetail(runId: number): Promise<AssignmentRun> {
    const res = await shiftApi.getAssignmentRunDetail(runId)
    return (res as { data: AssignmentRun }).data
  }

  async function confirmVisualReview(runId: number, note?: string): Promise<void> {
    await shiftApi.confirmVisualReview(runId, note)
  }

  return {
    runs,
    isRunning,
    runAutoAssign,
    confirmAutoAssign,
    revokeAutoAssign,
    fetchRuns,
    fetchRunDetail,
    confirmVisualReview,
  }
}
