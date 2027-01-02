import type { components } from '~/types/generated'
import { buildApiQuery } from '~/utils/apiQuery'

export type AuthoringCandidates = components['schemas']['ShiftAuthoringCandidatesResponse']

/** 日付・権限・画面の世代が変わった要求は反映しない。 */
export function useShiftAuthoringCandidates(scheduleId: Ref<number>, date: Ref<string>, enabled: Ref<boolean>) {
  const api = useApi()
  const candidates = ref<NonNullable<AuthoringCandidates['candidates']>>([])
  const loading = ref(false)
  const error = shallowRef<unknown>()
  let generation = 0
  let disposed = false
  async function reload(): Promise<void> {
    const request = ++generation
    candidates.value = []
    error.value = undefined
    loading.value = false
    if (disposed || !enabled.value || !date.value) return
    const requestedDate = date.value
    const requestedSchedule = scheduleId.value
    loading.value = true
    const current = (): boolean => !disposed && request === generation && enabled.value && date.value === requestedDate && scheduleId.value === requestedSchedule
    try {
      const response = await api<{ data: AuthoringCandidates }>(`/api/v1/shifts/schedules/${requestedSchedule}/authoring-candidates?${buildApiQuery({ date: requestedDate })}`)
      if (!current()) return
      if (response.data?.date !== requestedDate || !Array.isArray(response.data.candidates)) throw new Error('invalid_authoring_candidates_response')
      candidates.value = response.data.candidates
    } catch (cause) {
      if (current()) error.value = cause
    } finally {
      if (current()) loading.value = false
    }
  }
  watch([scheduleId, date, enabled], () => { void reload() }, { immediate: true, flush: 'sync' })
  onScopeDispose(() => { disposed = true; generation++ })
  return { candidates, loading, error, reload }
}
