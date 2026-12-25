<script setup lang="ts">
import type { IncidentSummaryResponse, IncidentStatus } from '~/types/incident'

const props = defineProps<{
  scopeType: string
  scopeId: string
  canManage?: boolean
}>()

const emit = defineEmits<{
  select: [incident: IncidentSummaryResponse]
  create: []
  manageCategories: []
}>()

const { t } = useI18n()
const { listIncidents } = useIncidentApi()
const { resolveScopeNumericId } = useScopeNumericId()
const { relativeTime } = useRelativeTime()
const { formatDateTime } = useDatetime()

const items = ref<IncidentSummaryResponse[]>([])
const loading = ref(false)
const loadError = ref(false)
const filterStatus = ref<IncidentStatus | ''>('')
const page = ref(0)
const size = ref(20)
const totalElements = ref(0)
const totalPages = ref(0)

const statusOptions = computed(() => [
  { label: t('incident.list.all'), value: '' },
  { label: t('incident.page.status_open'), value: 'OPEN' },
  { label: t('incident.page.status_in_progress'), value: 'IN_PROGRESS' },
  { label: t('incident.page.status_resolved'), value: 'RESOLVED' },
  { label: t('incident.page.status_closed'), value: 'CLOSED' },
])

function getStatusClass(status: IncidentStatus): string {
  switch (status) {
    case 'OPEN':
      return 'bg-blue-100 text-blue-700 dark:bg-blue-900 dark:text-blue-300'
    case 'IN_PROGRESS':
      return 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300'
    case 'RESOLVED':
      return 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300'
    case 'CLOSED':
      return 'bg-surface-100 text-surface-500 dark:bg-surface-700 dark:text-surface-400'
    default:
      return 'bg-surface-100'
  }
}

function getStatusLabel(status: IncidentStatus): string {
  const labels: Record<IncidentStatus, string> = {
    OPEN: t('incident.page.status_open'),
    IN_PROGRESS: t('incident.page.status_in_progress'),
    RESOLVED: t('incident.page.status_resolved'),
    CLOSED: t('incident.page.status_closed'),
  }
  return labels[status] || status
}

function getPriorityClass(priority: string): string {
  switch (priority) {
    case 'LOW':
      return 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300'
    case 'MEDIUM':
      return 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300'
    case 'HIGH':
      return 'bg-orange-100 text-orange-700 dark:bg-orange-900 dark:text-orange-300'
    case 'CRITICAL':
      return 'bg-red-100 text-red-700 dark:bg-red-900 dark:text-red-300'
    default:
      return 'bg-surface-100'
  }
}

function getPriorityLabel(priority: string): string {
  const labels: Record<string, string> = { LOW: t('incident.page.priority_low'), MEDIUM: t('incident.page.priority_medium'), HIGH: t('incident.page.priority_high'), CRITICAL: t('incident.page.priority_critical') }
  return labels[priority] || priority
}

async function loadItems() {
  loading.value = true
  loadError.value = false
  try {
    const res = await listIncidents(props.scopeType, await resolveScopeNumericId(props.scopeType, props.scopeId), {
      status: filterStatus.value || undefined,
      page: page.value,
      size: size.value,
    })
    items.value = res.data
    totalElements.value = res.meta.total
    totalPages.value = res.meta.totalPages
  } catch {
    items.value = []
    totalElements.value = 0
    totalPages.value = 0
    loadError.value = true
  } finally {
    loading.value = false
  }
}

function onFilterChange() {
  page.value = 0
  loadItems()
}

function onPageChange(newPage: number) {
  page.value = newPage
  loadItems()
}

function isSlaBreached(item: IncidentSummaryResponse): boolean {
  return item.isSlaBreached
}

function isSlaApproaching(item: IncidentSummaryResponse): boolean {
  if (!item.slaDeadline || item.isSlaBreached) return false
  const deadline = new Date(item.slaDeadline)
  const now = new Date()
  const hoursLeft = (deadline.getTime() - now.getTime()) / (1000 * 60 * 60)
  return hoursLeft > 0 && hoursLeft <= 2
}

onMounted(() => loadItems())
defineExpose({ refresh: loadItems })
</script>

<template>
  <div>
    <!-- ヘッダー -->
    <div class="mb-4 flex flex-wrap items-center justify-between gap-3">
      <h2 class="text-lg font-semibold">{{ $t('incident.page.title') }}</h2>
      <div class="flex items-center gap-2">
        <Button
          v-if="canManage"
          :label="$t('incident.page.category_manage')"
          icon="pi pi-cog"
          text
          size="small"
          @click="emit('manageCategories')"
        />
        <Button
          v-if="canManage"
          :label="$t('incident.list.report')"
          icon="pi pi-plus"
          size="small"
          @click="emit('create')"
        />
      </div>
    </div>

    <!-- フィルタ -->
    <div class="mb-4">
      <Select
        v-model="filterStatus"
        :options="statusOptions"
        option-label="label"
        option-value="value"
        :placeholder="$t('incident.list.filter_placeholder')"
        class="w-48"
        @change="onFilterChange"
      />
    </div>

    <!-- ローディング -->
    <div v-if="loading" class="flex justify-center py-8">
      <LoadingBounce />
    </div>

    <div v-else-if="loadError" class="py-12 text-center">
      <p class="mb-4 text-surface-600 dark:text-surface-300">
        {{ $t('incident.list.load_failed') }}
      </p>
      <div class="flex justify-center gap-2">
        <Button :label="$t('incident.page.retry')" @click="loadItems" />
        <Button :label="$t('incident.list.to_dashboard')" text @click="navigateTo('/dashboard')" />
      </div>
    </div>

    <!-- リスト -->
    <div v-else class="flex flex-col gap-3">
      <button
        v-for="item in items"
        :key="item.id"
        class="flex items-start gap-3 rounded-xl border border-surface-300 bg-surface-0 p-4 text-left transition-shadow hover:shadow-sm dark:border-surface-600 dark:bg-surface-800"
        @click="emit('select', item)"
      >
        <div class="min-w-0 flex-1">
          <div class="mb-1 flex flex-wrap items-center gap-2">
            <span
              :class="getStatusClass(item.status)"
              class="rounded px-1.5 py-0.5 text-xs font-medium"
            >
              {{ getStatusLabel(item.status) }}
            </span>
            <span
              :class="getPriorityClass(item.priority)"
              class="rounded px-1.5 py-0.5 text-xs font-medium"
            >
              {{ getPriorityLabel(item.priority) }}
            </span>
            <!-- SLA 表示 -->
            <span
              v-if="isSlaBreached(item)"
              class="rounded bg-red-100 px-1.5 py-0.5 text-xs font-medium text-red-700 dark:bg-red-900 dark:text-red-300"
            >
              <i class="pi pi-exclamation-triangle mr-1" />{{ $t('incident.page.sla_breached') }}
            </span>
            <span
              v-else-if="isSlaApproaching(item)"
              class="rounded bg-orange-100 px-1.5 py-0.5 text-xs font-medium text-orange-700 dark:bg-orange-900 dark:text-orange-300"
            >
              <i class="pi pi-clock mr-1" />{{ $t('incident.list.sla_approaching') }}
            </span>
          </div>
          <h3 class="text-sm font-semibold">{{ item.title }}</h3>
          <div class="mt-1 text-xs text-surface-400">
            <span>{{ relativeTime(item.createdAt) }}</span>
            <span v-if="item.slaDeadline"> / {{ $t('incident.list.deadline', { date: formatDateTime(item.slaDeadline) }) }}</span>
          </div>
        </div>
        <i class="pi pi-chevron-right mt-1 text-surface-300" />
      </button>
    </div>

    <!-- 空表示 -->
    <div v-if="!loading && !loadError && items.length === 0" class="py-12 text-center">
      <i class="pi pi-shield mb-3 text-4xl text-surface-300" />
      <p class="text-surface-400">{{ $t('incident.list.empty') }}</p>
    </div>

    <!-- ページネーション -->
    <div v-if="totalPages > 1" class="mt-4 flex items-center justify-center gap-2">
      <Button
        icon="pi pi-chevron-left"
        text
        size="small"
        :disabled="page === 0"
        @click="onPageChange(page - 1)"
      />
      <span class="text-sm text-surface-500">
        {{ $t('incident.list.page_info', { page: page + 1, pages: totalPages, total: totalElements }) }}
      </span>
      <Button
        icon="pi pi-chevron-right"
        text
        size="small"
        :disabled="page >= totalPages - 1"
        @click="onPageChange(page + 1)"
      />
    </div>
  </div>
</template>
