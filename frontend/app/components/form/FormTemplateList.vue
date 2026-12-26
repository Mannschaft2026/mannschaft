<script setup lang="ts">
import type { FormTemplateResponse } from '~/types/form'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  canEdit: boolean
}>()

const formApi = useFormApi()
const notification = useNotification()
const { t } = useI18n()
const { formatDate } = useDatetime()

const templates = ref<FormTemplateResponse[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const page = ref(0)
const rows = ref(20)
/** 取得失敗は「0件」ではない。空の表へ落とさずエラー状態を出す。 */
const loadError = ref<unknown>(null)

const statusFilter = ref('')

const statusOptions = computed(() => [
  { label: t('forms.template.all'), value: '' },
  ...STATUSES.map(value => ({ label: statusLabel(value), value })),
])

function statusSeverity(status: string) {
  switch (status) {
    case 'DRAFT':
      return 'secondary'
    case 'PUBLISHED':
      return 'success'
    case 'CLOSED':
      return 'warn'
    default:
      return 'info'
  }
}

const STATUSES = ['DRAFT', 'PUBLISHED', 'CLOSED']
/** 辞書に無い状態はコードのまま出す。 */
function statusLabel(status: string) {
  return STATUSES.includes(status) ? t(`forms.template_status.${status}`) : status
}

async function loadTemplates() {
  loading.value = true
  loadError.value = null
  try {
    const res = await formApi.listTemplates(props.scopeType, props.scopeId, {
      status: statusFilter.value || undefined,
      page: page.value,
      size: rows.value,
    })
    templates.value = res.data
    totalRecords.value = res.meta.total
  } catch (error) {
    templates.value = []
    loadError.value = error
  } finally {
    loading.value = false
  }
}

async function onPublish(templateId: number) {
  try {
    await formApi.publishTemplate(props.scopeType, props.scopeId, templateId)
    notification.success(t('forms.template.published'))
    await loadTemplates()
  } catch {
    notification.error(t('forms.template.publish_failed'))
  }
}

async function onClose(templateId: number) {
  try {
    await formApi.closeTemplate(props.scopeType, props.scopeId, templateId)
    notification.success(t('forms.template.closed'))
    await loadTemplates()
  } catch {
    notification.error(t('forms.template.close_failed'))
  }
}

async function onDelete(templateId: number) {
  if (!confirm(t('forms.template.delete_confirm'))) return
  try {
    await formApi.deleteTemplate(props.scopeType, props.scopeId, templateId)
    notification.success(t('forms.template.deleted'))
    await loadTemplates()
  } catch {
    notification.error(t('forms.delete_failed'))
  }
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  loadTemplates()
}

function formatDateOrDash(dateStr: string | null): string {
  if (!dateStr) return '—'
  return formatDate(dateStr)
}

watch(statusFilter, () => {
  page.value = 0
  loadTemplates()
})

onMounted(loadTemplates)

defineExpose({ refresh: loadTemplates })
</script>

<template>
  <div>
    <!-- フィルター -->
    <div class="mb-4 flex flex-wrap items-end gap-3">
      <div class="w-40">
        <label class="mb-1 block text-xs font-medium">{{ $t('forms.column.status') }}</label>
        <Select
          v-model="statusFilter"
          :options="statusOptions"
          option-label="label"
          option-value="value"
          class="w-full"
        />
      </div>
    </div>

    <DashboardErrorState
      v-if="loadError"
      :error="loadError"
      :show-retry="true"
      testid="form-template-list-error-state"
      @retry="loadTemplates"
    />

    <DataTable
      v-else
      :value="templates"
      :loading="loading"
      lazy
      paginator
      :first="page * rows"
      :rows="rows"
      :total-records="totalRecords"
      :rows-per-page-options="[10, 20, 50]"
      data-key="id"
      row-hover
      @page="onPage"
    >
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.name')" style="min-width: 200px">
        <template #body="{ data }">
          {{ data.content?.name || '—' }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.description')" style="min-width: 200px">
        <template #body="{ data }">
          {{ data.content?.description || '—' }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag class="whitespace-nowrap" :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.submissions')" style="width: 120px">
        <template #body="{ data }">
          {{ data.stats?.submissionCount
          }}<span v-if="data.stats?.targetCount" class="text-surface-400"> / {{ data.stats?.targetCount }}</span>
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.deadline')" style="width: 120px">
        <template #body="{ data }">
          {{ formatDateOrDash(data.timeline?.deadline ?? null) }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.created')" style="width: 120px">
        <template #body="{ data }">
          {{ formatDateOrDash(data.createdAt) }}
        </template>
      </Column>
      <Column v-if="canEdit" header-class="whitespace-nowrap" :header="$t('forms.column.actions')" style="width: 160px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              v-if="data.status === 'DRAFT'"
              icon="pi pi-send"
              text
              rounded
              size="small"
              severity="success"
              :title="$t('forms.template.publish')"
              @click="onPublish(data.id)"
            />
            <Button
              v-if="data.status === 'PUBLISHED'"
              icon="pi pi-lock"
              text
              rounded
              size="small"
              severity="warn"
              :title="$t('forms.template.close')"
              @click="onClose(data.id)"
            />
            <Button
              icon="pi pi-trash"
              text
              rounded
              size="small"
              severity="danger"
              @click="onDelete(data.id)"
            />
          </div>
        </template>
      </Column>
      <template #empty>
        <DashboardEmptyState icon="pi pi-file-edit" :message="$t('forms.template.empty')" />
      </template>
    </DataTable>
  </div>
</template>
