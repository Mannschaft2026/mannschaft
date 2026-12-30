<script setup lang="ts">
import type { ModuleEventQuarantine } from '~/composables/useModuleEventAdminApi'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const auth = useAuthStore()
const api = useModuleEventAdminApi()
const { handleApiError } = useErrorHandler()
const notification = useNotification()
const { formatDateTime } = useDatetime()
const { page, rows, totalRecords, onPage } = usePagination(20)
const items = ref<ModuleEventQuarantine[]>([])
const loading = ref(false)
const loadError = shallowRef<unknown>()
const selected = ref<ModuleEventQuarantine | null>(null)
const submitting = ref(false)
const resumeFailure = ref<string | null>(null)
const requiresRecheck = ref(false)
const targetAvailable = ref(true)
const acceptedId = ref<string | null>(null)
let loadGeneration = 0
let actionGeneration = 0
let alive = true
useHead({ title: () => t('moduleEvents.title') })

async function load(): Promise<boolean> {
  if (!alive || !auth.isSystemAdmin) return false
  const generation = ++loadGeneration
  const size = rows.value
  let requestedPage = page.value
  loading.value = true
  loadError.value = undefined
  try {
    let response = await api.fetchQuarantined(requestedPage, size)
    if (generation !== loadGeneration || !alive || !auth.isSystemAdmin) return false
    const lastPage = Math.max(0, (response.meta?.totalPages ?? 0) - 1)
    if (requestedPage > lastPage) {
      requestedPage = lastPage
      response = await api.fetchQuarantined(requestedPage, size)
      if (generation !== loadGeneration || !alive || !auth.isSystemAdmin) return false
    }
    // 一覧・ページ情報・エラー・loadingを同じ取得世代で確定する。
    items.value = response.data ?? []
    page.value = requestedPage
    totalRecords.value = response.meta?.total ?? 0
    return true
  } catch (error) {
    if (generation !== loadGeneration || !alive || !auth.isSystemAdmin) return false
    loadError.value = error
    handleApiError(error, '隔離イベント一覧取得')
    return false
  } finally {
    if (generation === loadGeneration) loading.value = false
  }
}

function changePage(event: { page: number; rows: number }) {
  if (submitting.value || selected.value) return
  onPage(event)
  void load()
}

function requestResume(item: ModuleEventQuarantine) {
  if (loading.value || submitting.value || selected.value || !auth.isSystemAdmin || !item.publicationId) return
  selected.value = { ...item }
  resumeFailure.value = null
  requiresRecheck.value = false
  targetAvailable.value = true
}

function cancelResume() {
  if (submitting.value || loading.value) return
  selected.value = null
}

async function recheck() {
  if (submitting.value || loading.value || !selected.value) return
  const id = selected.value.publicationId
  const generation = actionGeneration
  requiresRecheck.value = true
  if (await load() && alive && auth.isSystemAdmin && generation === actionGeneration && selected.value?.publicationId === id) {
    requiresRecheck.value = false
    targetAvailable.value = items.value.some(item => item.publicationId === id)
  }
}

function failureMessage(error: unknown): string {
  const statusError = error as { statusCode?: number; status?: number; response?: { status?: number } } | null
  const status = statusError?.statusCode ?? statusError?.status ?? statusError?.response?.status
  return t(`moduleEvents.failures.${[400, 401, 403, 404, 409].includes(status ?? 0) ? status : 'unknown'}`)
}

async function resume(reason: string) {
  const id = selected.value?.publicationId
  if (!id || submitting.value || loading.value || requiresRecheck.value || !targetAvailable.value || !auth.isSystemAdmin) return
  const generation = ++actionGeneration
  const current = () => alive && auth.isSystemAdmin && generation === actionGeneration && selected.value?.publicationId === id
  submitting.value = true
  try {
    try {
      await api.resume(id, reason)
    } catch (error) {
      if (!current()) return
      requiresRecheck.value = true
      resumeFailure.value = failureMessage(error)
      handleApiError(error, '隔離イベント再開', resumeFailure.value)
      return
    }
    if (!current()) return
    // 204の受付と、その後のGETの成否は独立。フォームへ戻して再送させない。
    acceptedId.value = id
    selected.value = null
    notification.success(t('moduleEvents.accepted'))
    await load()
  } finally {
    if (alive && generation === actionGeneration) submitting.value = false
  }
}

function displayTime(value: string | null | undefined): string {
  return value ? formatDateTime(value) : t('moduleEvents.unavailable')
}

onMounted(load)
watch(() => auth.isSystemAdmin, (allowed) => {
  if (allowed) return
  loadGeneration++
  actionGeneration++
  loading.value = false
  submitting.value = false
  selected.value = null
  acceptedId.value = null
})
onBeforeUnmount(() => { alive = false; loadGeneration++; actionGeneration++ })
</script>

<template>
  <div v-if="auth.isSystemAdmin" class="mx-auto w-full min-w-0 max-w-screen-xl space-y-4">
    <PageHeader :title="t('moduleEvents.title')" :subtitle="t('moduleEvents.description')" back-to="/system-admin" />
    <Message severity="warn" :closable="false">{{ t('moduleEvents.safety') }}</Message>
    <Message v-if="acceptedId" severity="success" :closable="false" data-testid="module-event-accepted">
      <p>{{ t('moduleEvents.accepted') }}</p>
      <p class="break-all font-mono text-sm">{{ acceptedId }}</p>
      <p>{{ t('moduleEvents.acceptedHint') }}</p>
    </Message>
    <SectionCard>
      <div class="mb-3 flex flex-wrap items-center justify-between gap-3">
        <p v-if="!loading && !loadError" data-testid="module-event-total">{{ t('moduleEvents.total', { count: totalRecords }) }}</p>
        <Button :label="t('moduleEvents.reload')" icon="pi pi-refresh" severity="secondary" :disabled="loading || submitting || !!selected" data-testid="module-event-reload" @click="load" />
      </div>
      <PageLoading v-if="loading" data-testid="module-event-loading" />
      <DashboardErrorState v-else-if="loadError" :error="loadError" :show-retry="true" testid="module-event-list-error" @retry="load" />
      <DashboardEmptyState v-else-if="items.length === 0" :message="t('moduleEvents.empty')" data-testid="module-event-empty" />
      <template v-else>
        <ul class="divide-y divide-surface-200 dark:divide-surface-700">
          <li v-for="(item, index) in items" :key="item.publicationId ?? index" class="min-w-0 space-y-3 py-4" data-testid="module-event-row">
            <dl class="grid min-w-0 grid-cols-1 gap-3 text-sm md:grid-cols-2 lg:grid-cols-4">
              <div v-for="field in ['publicationId', 'eventType', 'listenerId', 'failureCode'] as const" :key="field" class="min-w-0">
                <dt class="font-semibold">{{ t(`moduleEvents.${field}`) }}</dt>
                <dd class="break-all font-mono">{{ item[field] ?? t('moduleEvents.unavailable') }}</dd>
              </div>
              <div v-for="field in ['publicationDate', 'lastAttemptAt', 'quarantinedAt'] as const" :key="field">
                <dt class="font-semibold">{{ t(`moduleEvents.${field}`) }}</dt>
                <dd>{{ displayTime(item[field]) }}</dd>
              </div>
              <div>
                <dt class="font-semibold">{{ t('moduleEvents.retryCount') }}</dt>
                <dd>{{ item.retryCount ?? t('moduleEvents.unavailable') }}</dd>
              </div>
            </dl>
            <Button :label="t('moduleEvents.resume')" icon="pi pi-play" severity="warn" :disabled="submitting || !!selected || !item.publicationId" data-testid="module-event-open-resume" @click="requestResume(item)" />
          </li>
        </ul>
        <fieldset :disabled="submitting || !!selected" class="min-w-0">
          <Paginator :first="page * rows" :rows="rows" :total-records="totalRecords" :page-link-size="3" template="PrevPageLink PageLinks NextPageLink" @page="changePage" />
        </fieldset>
      </template>
    </SectionCard>
    <SystemAdminModuleEventResumeDialog
      v-if="selected?.publicationId"
      :publication-id="selected.publicationId"
      :busy="submitting"
      :checking="loading"
      :failure="resumeFailure"
      :requires-recheck="requiresRecheck"
      :available="targetAvailable"
      @cancel="cancelResume"
      @resume="resume"
      @recheck="recheck"
    />
  </div>
</template>
