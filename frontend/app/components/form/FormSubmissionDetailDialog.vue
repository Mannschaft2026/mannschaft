<script setup lang="ts">
import type {
  FormSubmissionResponse,
  FormTemplateResponse,
  SubmissionStatus,
  SubmissionValueResponse,
} from '~/types/form'
import { isDeadlinePassed } from '~/utils/formDeadline'
import { parseOptionsJson } from '~/utils/formOptions'
import { formatNumericLocalDate } from '~/utils/localDate'
import { SUBMISSION_STATUSES, submissionStatusSeverity } from '~/utils/formSubmissionStatus'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import { once } from '~/utils/once'

const props = defineProps<{
  visible: boolean
  scopeType: 'team' | 'organization'
  scopeId: number
  template: FormTemplateResponse
  submissionId: number | null
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  /** 状態が変わった（または食い違いが分かった）ので、一覧を取り直してほしい。 */
  changed: []
}>()

type Action = 'approve' | 'reject' | 'return'

const formApi = useFormApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { confirmAction } = useConfirmDialog()
const { t, locale } = useI18n()
const { formatDateTime } = useDatetime()

const submission = ref<FormSubmissionResponse | null>(null)
const loading = ref(false)
const loadError = shallowRef<unknown>(null)
const running = ref<Action | null>(null)
/** 開き直しや別の提出への切替のあとに届いた古い応答を捨てるための番号。 */
let generation = 0

async function load() {
  const id = props.submissionId
  if (id === null) return
  const request = ++generation
  loading.value = true
  loadError.value = null
  try {
    const res = await formApi.getSubmission(props.scopeType, props.scopeId, id)
    if (request === generation) submission.value = res.data
  } catch (error) {
    if (request !== generation) return
    submission.value = null
    loadError.value = error
    handleApiError(error, 'form-submission-detail', t('forms.submission.load_failed'))
  } finally {
    if (request === generation) loading.value = false
  }
}

watch(
  () => [props.visible, props.submissionId] as const,
  ([visible]) => {
    generation++
    if (!visible) return
    submission.value = null
    loadError.value = null
    void load()
  },
  { immediate: true },
)

/** 承認・却下・差戻しは、承認制のフォームの提出済みだけ。 */
const actionable = computed(() =>
  props.template.workflow.requiresApproval && submission.value?.status === 'SUBMITTED')

function statusLabel(status: SubmissionStatus) {
  return SUBMISSION_STATUSES.includes(status) ? t(`forms.submission_status.${status}`) : status
}

/** 保存先の内部のパスは見せず、末尾のファイル名だけを出す。 */
const fileName = (key: string) => key.split('/').pop() || key

function formatValue(value: SubmissionValueResponse | undefined): string {
  if (!value) return '—'
  switch (value.fieldType) {
    case 'NUMBER':
      return value.numberValue === null ? '—' : String(value.numberValue)
    case 'DATE':
      return value.dateValue ? formatNumericLocalDate(value.dateValue, locale.value) : '—'
    case 'CHECKBOX':
      if (value.textValue === null) return '—'
      return t(value.textValue === 'true' ? 'forms.submission.checked' : 'forms.submission.unchecked')
    case 'FILE':
    case 'SIGNATURE':
      return value.fileKey ? fileName(value.fileKey) : '—'
    case 'MULTI_SELECT': {
      const parsed = parseOptionsJson(value.textValue)
      if (!parsed.broken && parsed.options.length > 0) {
        return new Intl.ListFormat(locale.value, { type: 'conjunction', style: 'narrow' }).format(parsed.options)
      }
      return value.textValue || '—'
    }
    default:
      return value.textValue || '—'
  }
}

/** テンプレートの項目の順に並べ、テンプレートから消えた項目の回答は後ろに残す。 */
const answers = computed(() => {
  const values = submission.value?.values ?? []
  const byKey = new Map(values.map(v => [v.fieldKey, v]))
  const defined = [...props.template.fields].sort((a, b) => a.sortOrder - b.sortOrder)
    .filter(field => field.fieldType !== 'LABEL')
    .map(field => ({ key: field.fieldKey, label: field.fieldLabel, text: formatValue(byKey.get(field.fieldKey)) }))
  const definedKeys = new Set(props.template.fields.map(f => f.fieldKey))
  const rest = values.filter(v => !definedKeys.has(v.fieldKey))
    .map(v => ({ key: v.fieldKey, label: v.fieldKey, text: formatValue(v) }))
  return [...defined, ...rest]
})

const ACTIONS = {
  approve: { api: formApi.approveSubmission, confirm: 'forms.submission.approve_confirm', label: 'forms.submission.approve', success: 'forms.submission.approved', failure: 'forms.submission.approve_failed' },
  reject: { api: formApi.rejectSubmission, confirm: 'forms.submission.reject_confirm', label: 'forms.submission.reject', success: 'forms.submission.rejected', failure: 'forms.submission.reject_failed' },
  return: { api: formApi.returnSubmission, confirm: 'forms.submission.return_confirm', label: 'forms.submission.return', success: 'forms.submission.returned', failure: 'forms.submission.return_failed' },
} as const

async function run(action: Action, submissionId: number) {
  if (running.value) return
  running.value = action
  const { api, success, failure } = ACTIONS[action]
  try {
    await api(props.scopeType, props.scopeId, props.template.id, submissionId)
    notification.success(t(success))
    emit('changed')
    await load()
  } catch (error) {
    handleApiError(error, `form-submission-${action}`, t(failure))
    // 409 は他の操作が先に状態を変えた。最新の状態を取り直す。
    if (getLoadErrorHttpStatus(error) === 409) {
      emit('changed')
      await load()
    }
  } finally {
    running.value = null
  }
}

/** 公開終了・締切超過では BE が差戻しの再提出も断る。締切は開いた後にも過ぎるので、押した時点で判定する。 */
function confirmMessageKey(action: Action) {
  const closed = props.template.status !== 'PUBLISHED' || isDeadlinePassed(props.template)
  return action === 'return' && closed ? 'forms.submission.return_confirm_closed' : ACTIONS[action].confirm
}

function confirmRun(action: Action) {
  const target = submission.value
  if (!target || running.value) return
  confirmAction({
    header: t(ACTIONS[action].label),
    message: t(confirmMessageKey(action)),
    onAccept: once(() => run(action, target.id)),
  })
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="$t('forms.submission.detail_title')"
    :style="{ width: '600px', maxWidth: '95vw' }"
    modal
    :closable="running === null"
    :close-on-escape="running === null"
    @update:visible="emit('update:visible', $event)"
  >
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
    <div v-else-if="submission" class="flex flex-col gap-4 [overflow-wrap:anywhere]">
      <dl class="grid grid-cols-2 gap-2 text-sm">
        <div>
          <dt class="text-surface-500">{{ $t('forms.column.submitter') }}</dt>
          <dd data-testid="submission-submitter">
            {{ submission.meta.submittedBy === null ? '—' : $t('forms.submission.user', { id: submission.meta.submittedBy }) }}
          </dd>
        </div>
        <div>
          <dt class="text-surface-500">{{ $t('forms.column.status') }}</dt>
          <dd><Tag :value="statusLabel(submission.status)" :severity="submissionStatusSeverity(submission.status)" /></dd>
        </div>
        <div>
          <dt class="text-surface-500">{{ $t('forms.column.attempts') }}</dt>
          <dd>{{ submission.status === 'DRAFT' ? '—' : submission.meta.submissionCountForUser }}</dd>
        </div>
        <div>
          <dt class="text-surface-500">{{ $t('forms.column.created') }}</dt>
          <dd>{{ formatDateTime(submission.audit.createdAt) }}</dd>
        </div>
        <div>
          <dt class="text-surface-500">{{ $t('forms.column.updated') }}</dt>
          <dd>{{ formatDateTime(submission.audit.updatedAt) }}</dd>
        </div>
      </dl>

      <dl class="flex flex-col gap-3 border-t pt-3">
        <div v-for="answer in answers" :key="answer.key" data-testid="submission-value">
          <dt class="text-sm font-medium">{{ answer.label }}</dt>
          <dd class="whitespace-pre-wrap break-words text-sm">{{ answer.text }}</dd>
        </div>
      </dl>
    </div>

    <template #footer>
      <div v-if="actionable && !loading" class="flex flex-wrap justify-end gap-2">
        <Button
          :label="$t('forms.submission.return')"
          icon="pi pi-replay"
          severity="warn"
          outlined
          :loading="running === 'return'"
          :disabled="running !== null"
          @click="confirmRun('return')"
        />
        <Button
          :label="$t('forms.submission.reject')"
          icon="pi pi-times"
          severity="danger"
          outlined
          :loading="running === 'reject'"
          :disabled="running !== null"
          @click="confirmRun('reject')"
        />
        <Button
          :label="$t('forms.submission.approve')"
          icon="pi pi-check"
          severity="success"
          :loading="running === 'approve'"
          :disabled="running !== null"
          @click="confirmRun('approve')"
        />
      </div>
    </template>
  </Dialog>
</template>
