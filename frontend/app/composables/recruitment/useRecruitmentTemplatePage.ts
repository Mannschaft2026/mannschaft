import type { RecruitmentManagementScope, RecruitmentTemplate } from '~/types/recruitment'
import { createLatestGuard } from '~/utils/latestRequest'

export function useRecruitmentTemplatePage(scope: RecruitmentManagementScope, scopeId: string) {
  const api = useRecruitmentApi()
  const { page, rows, totalRecords, onPage } = usePagination()
  const templates = shallowRef<RecruitmentTemplate[]>([])
  const loading = ref(true)
  const loadError = shallowRef<unknown>(null)
  const request = createLatestGuard()

  async function load() {
    const current = request.next()
    loading.value = true
    loadError.value = null
    try {
      let result = await api.listTemplates(scope, scopeId, page.value, rows.value)
      if (!current()) return
      if (!result.data.length && page.value > 0) {
        page.value = Math.max(0, result.meta.totalPages - 1)
        if (result.meta.total > 0) result = await api.listTemplates(scope, scopeId, page.value, rows.value)
      }
      if (!current()) return
      templates.value = result.data.filter(row =>
        row.id != null && !row.audit?.deletedAt && row.scope?.scopeType === scope && String(row.scope.scopeId) === scopeId,
      )
      totalRecords.value = result.meta.total
    } catch (e) {
      if (current()) loadError.value = e
    } finally {
      if (current()) loading.value = false
    }
  }

  function changePage(event: { page: number; rows: number }) {
    onPage(event)
    void load()
  }

  onBeforeUnmount(() => request.next())

  return { page, rows, totalRecords, templates, loading, loadError, load, changePage }
}
