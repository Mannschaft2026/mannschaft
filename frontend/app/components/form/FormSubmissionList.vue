<script setup lang="ts">
import type { FormSubmissionResponse } from '~/types/form'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import { once } from '~/utils/once'
import { SUBMISSION_STATUSES, submissionStatusSeverity } from '~/utils/formSubmissionStatus'

/** templateId があれば管理者の一覧（そのフォームの全提出）、無ければ自分の一覧。 */
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: number
  templateId?: number
}>()

const emit = defineEmits<{
  /** 自分の一覧の「開く・提出・提出内容を見る」。親が回答ダイアログを開く。 */
  open: [submission: FormSubmissionResponse]
  /** 管理者の一覧の「提出内容を見る」。 */
  view: [submission: FormSubmissionResponse]
}>()

const formApi = useFormApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { confirmAction } = useConfirmDialog()
const { t } = useI18n()
const { formatDate } = useDatetime()

const isAdminList = computed(() => props.templateId !== undefined)
const submissions = ref<FormSubmissionResponse[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const loadFailed = ref(false)
const loadError = shallowRef<unknown>(null)
const deletingId = ref<number | null>(null)
const page = ref(0)
const rows = ref(20)
let generation = 0

/** 辞書に無い状態はコードのまま出す。 */
function statusLabel(status: string) {
  return SUBMISSION_STATUSES.some(s => s === status) ? t(`forms.submission_status.${status}`) : status
}

function isEditable(submission: FormSubmissionResponse) {
  return submission.status === 'DRAFT' || submission.status === 'RETURNED'
}

/** 提出済み。回答ダイアログで見直せる（直せるかはフォームの設定しだいで、ダイアログが決める）。 */
function isSubmitted(submission: FormSubmissionResponse) {
  return ['SUBMITTED', 'APPROVED', 'REJECTED'].includes(submission.status)
}

async function load(): Promise<void> {
  const current = ++generation
  loading.value = true
  loadFailed.value = false
  try {
    const params = { page: page.value, size: rows.value }
    const res = props.templateId !== undefined
      ? await formApi.listTemplateSubmissions(props.scopeType, props.scopeId, props.templateId, params)
      : await formApi.listMySubmissions(props.scopeType, props.scopeId, params)
    if (current !== generation) return
    // 最後のページの最後の1件を消したときは、前のページを出す。
    if (res.data.length === 0 && page.value > 0) {
      page.value -= 1
      return load()
    }
    submissions.value = res.data
    totalRecords.value = res.meta.total
  } catch (error) {
    if (current !== generation) return
    submissions.value = []
    totalRecords.value = 0
    loadError.value = error
    loadFailed.value = true
  } finally {
    if (current === generation) loading.value = false
  }
}

function onDelete(submissionId: number) {
  confirmAction({
    header: t('dialog.confirm_title'),
    message: t('forms.submission.delete_confirm'),
    onAccept: once(async () => {
      if (deletingId.value !== null) return
      deletingId.value = submissionId
      try {
        await formApi.deleteSubmission(props.scopeType, props.scopeId, submissionId)
        notification.success(t('forms.submission.deleted'))
        await load()
      } catch (error) {
        // 開いたままの古い画面から消した場合。下書き以外は削除できないので、今の状態を見せる。
        if (getLoadErrorHttpStatus(error) === 409) {
          notification.warn(t('forms.submission.delete_not_draft'))
          await load()
        } else {
          handleApiError(error, 'form-submission-delete', t('forms.delete_failed'))
        }
      } finally {
        deletingId.value = null
      }
    }),
  })
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  void load()
}

watch([() => props.scopeType, () => props.scopeId, () => props.templateId], () => {
  page.value = 0
  void load()
})
onMounted(load)

defineExpose({ refresh: load })
</script>

<template>
  <div class="min-w-0">
    <DashboardErrorState
      v-if="loadFailed"
      testid="form-submission-list-error-state"
      :error="loadError"
      :show-retry="true"
      @retry="load"
    />
    <div v-else class="overflow-x-auto">
      <DataTable
        :value="submissions"
        :loading="loading"
        lazy
        paginator
        scrollable
        :first="page * rows"
        :rows="rows"
        :total-records="totalRecords"
        :rows-per-page-options="[10, 20, 50]"
        data-key="id"
        row-hover
        @page="onPage"
      >
        <Column v-if="isAdminList" header-class="whitespace-nowrap" :header="$t('forms.column.submitter')" style="min-width: 8rem">
          <template #body="{ data }: { data: FormSubmissionResponse }">
            {{ data.meta.submittedBy === null ? '—' : $t('forms.submission.user', { id: data.meta.submittedBy }) }}
          </template>
        </Column>
        <Column v-else header-class="whitespace-nowrap" :header="$t('forms.column.name')" style="min-width: 10rem">
          <template #body="{ data }: { data: FormSubmissionResponse }">
            <div class="w-40 [overflow-wrap:anywhere]">{{ data.meta.templateName ?? $t('forms.submission.deleted_template') }}</div>
          </template>
        </Column>
        <Column header-class="whitespace-nowrap" :header="$t('forms.column.status')" style="min-width: 7rem">
          <template #body="{ data }: { data: FormSubmissionResponse }">
            <Tag class="whitespace-nowrap" :value="statusLabel(data.status)" :severity="submissionStatusSeverity(data.status)" />
          </template>
        </Column>
        <Column header-class="whitespace-nowrap" :header="$t('forms.column.attempts')" style="min-width: 6rem">
          <template #body="{ data }: { data: FormSubmissionResponse }">
            <!-- BE の値は「何回目か」なので、まだ提出していない下書きには出さない -->
            {{ data.status === 'DRAFT' ? '—' : data.meta.submissionCountForUser }}
          </template>
        </Column>
        <Column header-class="whitespace-nowrap" :header="$t('forms.column.created')" style="min-width: 7rem">
          <template #body="{ data }: { data: FormSubmissionResponse }">
            {{ formatDate(data.audit.createdAt) }}
          </template>
        </Column>
        <Column header-class="whitespace-nowrap" :header="$t('forms.column.updated')" style="min-width: 7rem">
          <template #body="{ data }: { data: FormSubmissionResponse }">
            {{ formatDate(data.audit.updatedAt) }}
          </template>
        </Column>
        <Column header-class="whitespace-nowrap" :header="$t('forms.column.actions')" style="min-width: 10rem">
          <template #body="{ data }: { data: FormSubmissionResponse }">
            <div class="flex flex-wrap gap-1">
              <Button
                v-if="isAdminList"
                data-testid="submission-view"
                icon="pi pi-eye"
                text
                size="small"
                class="min-h-11 min-w-11"
                :label="$t('forms.submission.view_detail')"
                :aria-label="$t('forms.submission.view_detail')"
                @click="emit('view', data)"
              />
              <template v-else>
                <!-- 削除されたフォームは回答ダイアログを開けない -->
                <template v-if="isEditable(data) && data.meta.templateName !== null">
                  <Button
                    data-testid="submission-open"
                    icon="pi pi-pencil"
                    text
                    size="small"
                    class="min-h-11 min-w-11"
                    :label="$t('button.open')"
                    :aria-label="$t('button.open')"
                    @click="emit('open', data)"
                  />
                  <Button
                    data-testid="submission-submit"
                    icon="pi pi-send"
                    text
                    size="small"
                    class="min-h-11 min-w-11"
                    :label="$t('forms.answer.submit')"
                    :aria-label="$t('forms.answer.submit')"
                    @click="emit('open', data)"
                  />
                </template>
                <Button
                  v-else-if="isSubmitted(data) && data.meta.templateName !== null"
                  data-testid="submission-open"
                  icon="pi pi-eye"
                  text
                  size="small"
                  class="min-h-11 min-w-11"
                  :label="$t('forms.submission.view_detail')"
                  :aria-label="$t('forms.submission.view_detail')"
                  @click="emit('open', data)"
                />
                <Button
                  v-if="data.status === 'DRAFT'"
                  data-testid="submission-delete"
                  icon="pi pi-trash"
                  text
                  size="small"
                  severity="danger"
                  class="min-h-11 min-w-11"
                  :label="$t('button.delete')"
                  :aria-label="$t('button.delete')"
                  :loading="deletingId === data.id"
                  :disabled="deletingId !== null"
                  @click="onDelete(data.id)"
                />
              </template>
            </div>
          </template>
        </Column>
        <template #empty>
          <DashboardEmptyState icon="pi pi-inbox" :message="$t('forms.submission.empty')" />
        </template>
      </DataTable>
    </div>
  </div>
</template>
