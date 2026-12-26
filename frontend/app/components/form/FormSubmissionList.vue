<script setup lang="ts">
import type { FormSubmissionResponse } from '~/types/form'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  templateId?: number
  myOnly?: boolean
  canManage?: boolean
}>()

const formApi = useFormApi()
const notification = useNotification()
const { t } = useI18n()
const { formatDate } = useDatetime()

const submissions = ref<FormSubmissionResponse[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const page = ref(0)
const rows = ref(20)
/** 取得失敗は「0件」ではない。空の表へ落とさずエラー状態を出す。 */
const loadError = ref<unknown>(null)

function statusSeverity(status: string) {
  switch (status) {
    case 'DRAFT':
      return 'secondary'
    case 'SUBMITTED':
      return 'info'
    case 'APPROVED':
      return 'success'
    case 'REJECTED':
      return 'danger'
    case 'RETURNED':
      return 'warn'
    default:
      return 'info'
  }
}

const STATUSES = ['DRAFT', 'SUBMITTED', 'APPROVED', 'REJECTED', 'RETURNED']
/** 辞書に無い状態はコードのまま出す。 */
function statusLabel(status: string) {
  return STATUSES.includes(status) ? t(`forms.submission_status.${status}`) : status
}

async function loadSubmissions() {
  loading.value = true
  loadError.value = null
  try {
    if (props.myOnly) {
      const res = await formApi.listMySubmissions(props.scopeType, props.scopeId, {
        page: page.value,
        size: rows.value,
      })
      submissions.value = res.data
      totalRecords.value = res.meta.total
    } else if (props.templateId) {
      const res = await formApi.listTemplateSubmissions(
        props.scopeType,
        props.scopeId,
        props.templateId,
        { page: page.value, size: rows.value },
      )
      submissions.value = res.data
      totalRecords.value = res.meta.total
    }
  } catch (error) {
    submissions.value = []
    loadError.value = error
  } finally {
    loading.value = false
  }
}

async function onApprove(submissionId: number) {
  if (!props.templateId) return
  try {
    await formApi.approveSubmission(props.scopeType, props.scopeId, props.templateId, submissionId)
    notification.success(t('forms.submission.approved'))
    await loadSubmissions()
  } catch {
    notification.error(t('forms.submission.approve_failed'))
  }
}

async function onReject(submissionId: number) {
  if (!props.templateId) return
  try {
    await formApi.rejectSubmission(props.scopeType, props.scopeId, props.templateId, submissionId)
    notification.success(t('forms.submission.rejected'))
    await loadSubmissions()
  } catch {
    notification.error(t('forms.submission.reject_failed'))
  }
}

async function onReturn(submissionId: number) {
  if (!props.templateId) return
  try {
    await formApi.returnSubmission(props.scopeType, props.scopeId, props.templateId, submissionId)
    notification.success(t('forms.submission.returned'))
    await loadSubmissions()
  } catch {
    notification.error(t('forms.submission.return_failed'))
  }
}

async function onDelete(submissionId: number) {
  if (!confirm(t('forms.submission.delete_confirm'))) return
  try {
    await formApi.deleteSubmission(props.scopeType, props.scopeId, submissionId)
    notification.success(t('forms.submission.deleted'))
    await loadSubmissions()
  } catch {
    notification.error(t('forms.delete_failed'))
  }
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  loadSubmissions()
}

function formatSubmissionDate(dateStr: string): string {
  return formatDate(dateStr)
}

onMounted(loadSubmissions)

defineExpose({ refresh: loadSubmissions })
</script>

<template>
  <div>
    <DashboardErrorState
      v-if="loadError"
      :error="loadError"
      :show-retry="true"
      testid="form-submission-list-error-state"
      @retry="loadSubmissions"
    />

    <DataTable
      v-else
      :value="submissions"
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
      <Column header="ID" field="id" style="width: 80px" />
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.submitter')" style="width: 120px">
        <template #body="{ data }"> {{ $t('forms.submission.user', { id: data.submittedBy }) }} </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag class="whitespace-nowrap" :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.attempts')" field="submissionCountForUser" style="width: 100px" />
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.created')" style="width: 120px">
        <template #body="{ data }">
          {{ formatSubmissionDate(data.createdAt) }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('forms.column.updated')" style="width: 120px">
        <template #body="{ data }">
          {{ formatSubmissionDate(data.updatedAt) }}
        </template>
      </Column>
      <Column v-if="canManage" header-class="whitespace-nowrap" :header="$t('forms.column.actions')" style="width: 160px">
        <template #body="{ data }">
          <div v-if="data.status === 'SUBMITTED'" class="flex gap-1">
            <Button
              icon="pi pi-check"
              text
              rounded
              size="small"
              severity="success"
              :title="$t('forms.submission.approve')"
              @click="onApprove(data.id)"
            />
            <Button
              icon="pi pi-times"
              text
              rounded
              size="small"
              severity="danger"
              :title="$t('forms.submission.reject')"
              @click="onReject(data.id)"
            />
            <Button
              icon="pi pi-replay"
              text
              rounded
              size="small"
              severity="warn"
              :title="$t('forms.submission.return')"
              @click="onReturn(data.id)"
            />
          </div>
          <Button
            v-if="data.status === 'DRAFT'"
            icon="pi pi-trash"
            text
            rounded
            size="small"
            severity="danger"
            @click="onDelete(data.id)"
          />
        </template>
      </Column>
      <template #empty>
        <DashboardEmptyState icon="pi pi-inbox" :message="$t('forms.submission.empty')" />
      </template>
    </DataTable>
  </div>
</template>
