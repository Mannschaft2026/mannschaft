<script setup lang="ts">
import type { FormTemplateResponse, FormTemplateStatus } from '~/types/form'
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'
import { once } from '~/utils/once'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: number
  canEdit: boolean
}>()

const emit = defineEmits<{
  edit: [templateId: number]
  viewSubmissions: [templateId: number]
}>()

const formApi = useFormApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { confirmAction } = useConfirmDialog()
const { t } = useI18n()
const { formatDate, formatDateTime } = useDatetime()

const templates = ref<FormTemplateResponse[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const loadError = shallowRef<unknown>(null)
const page = ref(0)
const rows = ref(20)
/** 公開・終了・削除の実行中の行。連打で二重に送らない。 */
const busyId = ref<number | null>(null)

// 空文字の値は PrimeVue の Select が「未選択」扱いにして何も表示しないため、「全て」にも値を持たせる。
const statusFilter = ref<FormTemplateStatus | 'ALL'>('ALL')

const STATUSES: FormTemplateStatus[] = ['DRAFT', 'PUBLISHED', 'CLOSED']
const statusOptions = computed(() => [
  { label: t('forms.template.all'), value: 'ALL' },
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

/** 辞書に無い状態はコードのまま出す。 */
function statusLabel(status: string) {
  return (STATUSES as string[]).includes(status) ? t(`forms.template_status.${status}`) : status
}

/** 後から出した要求の応答だけを反映する。 */
let generation = 0

async function loadTemplates(): Promise<void> {
  const request = ++generation
  loading.value = true
  loadError.value = null
  try {
    const res = await formApi.listTemplates(props.scopeType, props.scopeId, {
      status: statusFilter.value === 'ALL' ? undefined : statusFilter.value,
      page: page.value,
      size: rows.value,
    })
    if (request !== generation) return
    // 最後のページの行を消したときは、前のページを出す。
    if (res.data.length === 0 && page.value > 0) {
      page.value--
      return await loadTemplates()
    }
    templates.value = res.data
    totalRecords.value = res.meta.total
  } catch (error) {
    if (request !== generation) return
    templates.value = []
    totalRecords.value = 0
    loadError.value = error
    handleApiError(error, 'form-template-list')
  } finally {
    if (request === generation) loading.value = false
  }
}

async function run(templateId: number, action: () => Promise<unknown>, success: string, failure: string) {
  if (busyId.value !== null) return
  busyId.value = templateId
  try {
    await action()
    notification.success(t(success))
    await loadTemplates()
  } catch (error) {
    handleApiError(error, 'form-template-action', t(failure))
    // 状態が食い違っている場合は、最新の一覧を出す。
    if (getLoadErrorHttpStatus(error) === 409 || getApiErrorCode(error) === 'FORM_001') await loadTemplates()
  } finally {
    busyId.value = null
  }
}

function onPublish(template: FormTemplateResponse) {
  const deadline = template.timeline?.deadline
  const passed = !!deadline && new Date(deadline).getTime() < Date.now()
  confirmAction({
    header: t('forms.template.publish'),
    // 締切を過ぎていても公開は止めない。回答できないことは知らせる。
    message: [passed ? t('forms.template.publish_confirm_deadline_passed') : '', t('forms.template.publish_confirm')]
      .filter(Boolean).join(' '),
    onAccept: once(() => run(template.id, () => formApi.publishTemplate(props.scopeType, props.scopeId, template.id),
      'forms.template.published', 'forms.template.publish_failed')),
  })
}

function onClose(templateId: number) {
  confirmAction({
    header: t('forms.template.close'),
    message: t('forms.template.close_confirm'),
    onAccept: once(() => run(templateId, () => formApi.closeTemplate(props.scopeType, props.scopeId, templateId),
      'forms.template.closed', 'forms.template.close_failed')),
  })
}

function onDelete(templateId: number) {
  confirmAction({
    header: t('button.delete'),
    message: t('forms.template.delete_confirm'),
    onAccept: once(() => run(templateId, () => formApi.deleteTemplate(props.scopeType, props.scopeId, templateId),
      'forms.template.deleted', 'forms.delete_failed')),
  })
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

    <!-- 取得失敗は「0件」ではない。空の表へ落とさずエラー状態を出す。 -->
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
          <div class="w-48 [overflow-wrap:anywhere]">{{ data.content?.name || '—' }}</div>
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.description')" style="min-width: 200px">
        <template #body="{ data }">
          <div class="line-clamp-3 w-48 [overflow-wrap:anywhere]">{{ data.content?.description || '—' }}</div>
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag class="whitespace-nowrap" :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
          <small v-if="data.status !== 'DRAFT'" class="mt-1 block text-surface-500">{{ $t('forms.template.locked_note') }}</small>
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
          {{ formatDateTime(data.timeline?.deadline) || '—' }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.created')" style="width: 120px">
        <template #body="{ data }">
          {{ formatDateOrDash(data.audit?.createdAt ?? null) }}
        </template>
      </Column>
      <Column v-if="canEdit" header-class="whitespace-nowrap" :header="$t('forms.column.actions')" style="width: 160px">
        <template #body="{ data }">
          <div class="flex flex-wrap gap-1">
            <Button
              v-if="data.status === 'DRAFT'"
              icon="pi pi-pencil"
              text
              size="small"
              :label="$t('button.edit')"
              :aria-label="$t('forms.editor.edit_title')"
              @click="emit('edit', data.id)"
            />
            <Button
              v-if="data.status === 'DRAFT'"
              icon="pi pi-send"
              text
              size="small"
              severity="success"
              :label="$t('forms.template.publish')"
              :aria-label="$t('forms.template.publish')"
              :disabled="busyId !== null"
              @click="onPublish(data)"
            />
            <Button
              v-if="data.status === 'PUBLISHED'"
              icon="pi pi-lock"
              text
              size="small"
              severity="warn"
              :label="$t('forms.template.close')"
              :aria-label="$t('forms.template.close')"
              :disabled="busyId !== null"
              @click="onClose(data.id)"
            />
            <Button
              v-if="data.status !== 'DRAFT'"
              icon="pi pi-inbox"
              text
              size="small"
              :label="$t('forms.template.view_submissions')"
              :aria-label="$t('forms.template.view_submissions')"
              @click="emit('viewSubmissions', data.id)"
            />
            <Button
              icon="pi pi-trash"
              text
              size="small"
              severity="danger"
              :label="$t('button.delete')"
              :aria-label="$t('button.delete')"
              :disabled="busyId !== null"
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
