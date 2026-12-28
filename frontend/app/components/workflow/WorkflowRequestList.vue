<script setup lang="ts">
import type { WorkflowRequestResponse } from '~/types/workflow'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
}>()

const emit = defineEmits<{
  select: [requestId: number]
}>()

const { t } = useI18n()
const workflowApi = useWorkflowApi()
const { formatDate } = useDatetime()
const { statusLabel, statusSeverity } = useWorkflowStatus()
const { handleApiError } = useErrorHandler()

const requests = ref<WorkflowRequestResponse[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const page = ref(0)
const rows = ref(20)

// PrimeVue の Select は空文字を「未選択」扱いにするため、「全て」は専用の値にする
const filterId = useId()
const ALL = 'ALL'
const statusFilter = ref<string>(ALL)

const statusOptions = computed(() => [
  { label: t('workflow.list.all'), value: ALL },
  ...WORKFLOW_REQUEST_STATUSES.map((value) => ({ label: statusLabel(value), value })),
])

const loadError = ref<unknown>(null)

async function loadRequests() {
  loading.value = true
  loadError.value = null
  try {
    const res = await workflowApi.listRequests(props.scopeType, props.scopeId, {
      status: statusFilter.value === ALL ? undefined : statusFilter.value,
      page: page.value,
      size: rows.value,
    })
    requests.value = res.data
    totalRecords.value = res.meta.total
  } catch (error) {
    loadError.value = error
    handleApiError(error, 'ワークフロー申請一覧の取得')
  } finally {
    loading.value = false
  }
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  loadRequests()
}

function formatRequestDate(dateStr: string | null): string {
  if (!dateStr) return '—'
  return formatDate(dateStr)
}

watch(statusFilter, () => {
  page.value = 0
  loadRequests()
})

onMounted(loadRequests)

defineExpose({ refresh: loadRequests })
</script>

<template>
  <div>
    <!-- フィルター -->
    <div class="mb-4 flex flex-wrap items-end gap-3">
      <div class="w-40">
        <label :for="filterId" class="mb-1 block text-xs font-medium">{{ $t('label.status') }}</label>
        <Select
          v-model="statusFilter"
          :label-id="filterId"
          :options="statusOptions"
          option-label="label"
          option-value="value"
          class="w-full"
        />
      </div>
    </div>

    <DashboardErrorState v-if="loadError" :error="loadError" show-retry @retry="loadRequests" />
    <DataTable
      v-else
      :value="requests"
      :loading="loading"
      lazy
      paginator
      :rows="rows"
      :total-records="totalRecords"
      :rows-per-page-options="[10, 20, 50]"
      data-key="id"
      row-hover
      :pt="{ thead: { class: 'whitespace-nowrap' } }"
      @page="onPage"
    >
      <Column :header="$t('workflow.common.title')" field="title" style="min-width: 200px">
        <template #body="{ data }">
          <NuxtLink
            :to="`/${props.scopeType === 'team' ? 'teams' : 'organizations'}/${props.scopeId}/workflows/${data.id}`"
            class="block min-w-48 font-medium [overflow-wrap:anywhere] hover:text-primary"
            @click.prevent="emit('select', data.id)"
          >
            {{ data.title || $t('workflow.common.request_fallback', { id: data.id }) }}
          </NuxtLink>
        </template>
      </Column>
      <Column :header="$t('label.status')" field="status" style="width: 120px">
        <template #body="{ data }">
          <Tag :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" class="whitespace-nowrap" />
        </template>
      </Column>
      <Column :header="$t('workflow.list.step')" style="width: 100px">
        <template #body="{ data }">
          {{ data.currentStepOrder ?? '—' }}
        </template>
      </Column>
      <Column :header="$t('workflow.list.requested_at')" style="width: 120px">
        <template #body="{ data }">
          {{ formatRequestDate(data.requestedAt) }}
        </template>
      </Column>
      <Column :header="$t('workflow.list.created_at')" style="width: 120px">
        <template #body="{ data }">
          {{ formatRequestDate(data.createdAt) }}
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 80px">
        <template #body="{ data }">
          <Button icon="pi pi-eye" text rounded size="small" :aria-label="$t('workflow.list.view')" @click="emit('select', data.id)" />
        </template>
      </Column>
      <template #empty>
        <DashboardEmptyState icon="pi pi-file" :message="$t('workflow.list.empty')" />
      </template>
    </DataTable>
  </div>
</template>
