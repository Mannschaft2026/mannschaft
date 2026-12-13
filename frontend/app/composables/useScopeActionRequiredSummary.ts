import type { ActionRequiredSummary, ScopeTabType } from '~/types/dashboard-scope'

/**
 * チーム／組織パネルの「要対応」ウィジェットの取得と件数の減算（F22.1 §5）。
 *
 * - ビューポート進入時に GET /dashboard/{scope}/{id}/action-required を 1 回だけ遅延取得する（02 §3.3）
 * - scopeId が変わったら再取得の対象に戻す
 * - 回答・確認に成功した項目は、再取得せずに件数と項目から外す
 */
export function useScopeActionRequiredSummary(scope: () => { scopeType: ScopeTabType; scopeId: string }) {
  const { getActionRequired } = useScopeTabApi()

  const summary = ref<ActionRequiredSummary | null>(null)
  const loading = ref(false)
  const errorKey = ref<string | null>(null)
  const loaded = ref(false)
  const rootEl = ref<HTMLElement | null>(null)
  let observer: IntersectionObserver | null = null

  async function fetchSummary() {
    if (loaded.value || loading.value) return
    loading.value = true
    errorKey.value = null
    try {
      const { scopeType, scopeId } = scope()
      summary.value = await getActionRequired(scopeType, scopeId)
      loaded.value = true
    } catch (e) {
      // 握り潰さない。i18n キーを保持して UI に表示する。
      console.error('[ScopeActionRequiredWidget] fetch failed', e)
      errorKey.value = 'swipeWidgets.actionRequired.loadError'
    } finally {
      loading.value = false
    }
  }

  function observeViewport() {
    if (!import.meta.client || !rootEl.value) return
    observer?.disconnect()
    observer = new IntersectionObserver((entries) => {
      for (const entry of entries) {
        if (entry.isIntersecting) {
          fetchSummary()
          observer?.disconnect()
        }
      }
    })
    observer.observe(rootEl.value)
  }

  watch(
    () => scope().scopeId,
    () => {
      loaded.value = false
      summary.value = null
      if (rootEl.value) observeViewport()
    },
  )
  onMounted(observeViewport)
  onBeforeUnmount(() => observer?.disconnect())

  /** 回答済み・確認済みの項目 1 件を、総数・区分の件数・項目から外す。 */
  function decrementCirculation(removedId?: string) {
    const s = summary.value
    if (!s) return
    s.totalActionCount = Math.max(0, s.totalActionCount - 1)
    s.circulation.unconfirmedCount = Math.max(0, s.circulation.unconfirmedCount - 1)
    if (removedId !== undefined) s.circulation.items = s.circulation.items.filter(i => i.id !== removedId)
  }

  function decrementSurvey(removedId?: number) {
    const s = summary.value
    if (!s) return
    s.totalActionCount = Math.max(0, s.totalActionCount - 1)
    s.survey.unansweredCount = Math.max(0, s.survey.unansweredCount - 1)
    if (removedId !== undefined) s.survey.items = s.survey.items.filter(i => i.id !== removedId)
  }

  function decrementAttendance(removedScheduleId?: number) {
    const s = summary.value
    if (!s) return
    s.totalActionCount = Math.max(0, s.totalActionCount - 1)
    s.attendance.unansweredCount = Math.max(0, s.attendance.unansweredCount - 1)
    if (removedScheduleId !== undefined) {
      s.attendance.items = s.attendance.items.filter(i => i.scheduleId !== removedScheduleId)
    }
  }

  return {
    summary, loading, errorKey, loaded, rootEl,
    fetchSummary, decrementCirculation, decrementSurvey, decrementAttendance,
  }
}
