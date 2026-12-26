<script setup lang="ts">
import type {
  IncidentResponse,
  IncidentStatus,
  IncidentCommentResponse,
  IncidentStatusHistoryResponse,
} from '~/types/incident'

const props = defineProps<{
  incidentId: number
  canManage?: boolean
}>()

const emit = defineEmits<{
  back: []
  updated: []
  edit: []
}>()

const { t } = useI18n()
const {
  getIncident,
  changeStatus,
  assignIncident,
  deleteIncident,
  getComments,
  getStatusHistories,
} = useIncidentApi()
const { getStatusLabel, getStatusClass } = useIncidentStatus()
const { success: showSuccess, error: showError } = useNotification()
const { relativeTime } = useRelativeTime()
const { formatDateTime } = useDatetime()

const incident = ref<IncidentResponse | null>(null)
const comments = ref<IncidentCommentResponse[]>([])
const histories = ref<IncidentStatusHistoryResponse[]>([])
const historyLoadFailed = ref(false)
const loading = ref(false)
const showStatusDialog = ref(false)
const showAssignDialog = ref(false)
const selectedStatus = ref<IncidentStatus | null>(null)
const statusComment = ref('')
const assigneeId = ref<number | undefined>(undefined)
const submitting = ref(false)
const loadError = ref<'forbidden' | 'unexpected' | null>(null)

const statusOptions = computed(() =>
  (incident.value?.allowedTransitions ?? []).map((status) => ({ label: getStatusLabel(status), value: status })),
)
const commentRequired = computed(() => selectedStatus.value === 'REOPENED')
const canSubmitStatus = computed(
  () => !!selectedStatus.value && (!commentRequired.value || !!statusComment.value.trim()),
)

function getPriorityClass(priority: string): string {
  switch (priority) {
    case 'LOW': return 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300'
    case 'MEDIUM': return 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300'
    case 'HIGH': return 'bg-orange-100 text-orange-700 dark:bg-orange-900 dark:text-orange-300'
    case 'CRITICAL': return 'bg-red-100 text-red-700 dark:bg-red-900 dark:text-red-300'
    default: return 'bg-surface-100'
  }
}

function getPriorityLabel(priority: string): string {
  const labels: Record<string, string> = { LOW: t('incident.page.priority_low'), MEDIUM: t('incident.page.priority_medium'), HIGH: t('incident.page.priority_high'), CRITICAL: t('incident.page.priority_critical') }
  return labels[priority] || priority
}

function errorStatus(error: unknown): number | undefined {
  const e = error as { statusCode?: number; status?: number; response?: { status?: number } }
  return e.statusCode ?? e.status ?? e.response?.status
}

async function loadIncident() {
  loading.value = true
  loadError.value = null
  incident.value = null
  comments.value = []
  histories.value = []
  historyLoadFailed.value = false
  try {
    // 履歴だけの失敗は loadHistories が履歴欄に閉じ込める
    const [incRes, comRes] = await Promise.all([
      getIncident(props.incidentId),
      getComments(props.incidentId),
      // 閲覧できない件で同じ通知が重ならないよう、初回は履歴欄の表示だけにする
      loadHistories({ notify: false }),
    ])
    incident.value = incRes.data
    comments.value = comRes.data
  } catch (error) {
    const status = errorStatus(error)
    loadError.value = status === 403 || status === 404 ? 'forbidden' : 'unexpected'
    showError(t('incident.page.load_failed'))
  } finally {
    loading.value = false
  }
}

async function loadHistories({ notify = true } = {}) {
  historyLoadFailed.value = false
  try {
    histories.value = (await getStatusHistories(props.incidentId)).data
  } catch {
    histories.value = []
    historyLoadFailed.value = true
    if (notify) showError(t('incident.page.load_failed'))
  }
}

/** 編集の保存後に、表示を保ったまま本体を取り直す。 */
async function refresh() {
  try {
    incident.value = (await getIncident(props.incidentId)).data
  } catch {
    showError(t('incident.page.load_failed'))
  }
}
defineExpose({ refresh })

function openStatusDialog() {
  const allowed = incident.value?.allowedTransitions ?? []
  if (allowed.length === 0) return
  // 複数あるときは選ばせる（押しただけで意図しない遷移をしないように）
  selectedStatus.value = allowed.length === 1 ? allowed[0]! : null
  statusComment.value = ''
  showStatusDialog.value = true
}

/** 取り直しで選択中の遷移が選べなくなったら未選択に戻し、何も選べなければ閉じる。 */
function syncSelectedStatus() {
  const allowed = incident.value?.allowedTransitions ?? []
  if (allowed.length === 0) showStatusDialog.value = false
  else if (selectedStatus.value && !allowed.includes(selectedStatus.value)) selectedStatus.value = null
}

async function onChangeStatus() {
  // 閉じる途中のダイアログにもボタンは残るので、閉じ始めた後は送らない
  const status = selectedStatus.value
  if (!showStatusDialog.value || submitting.value || !status || !canSubmitStatus.value) return
  submitting.value = true
  try {
    const res = await changeStatus(props.incidentId, {
      status,
      comment: statusComment.value.trim() || undefined,
    })
    incident.value = res.data
    showStatusDialog.value = false
    showSuccess(t('incident.detail.status_changed'))
    emit('updated')
    await loadHistories()
  } catch (error) {
    showError(errorStatus(error) === 409
      ? t('incident.detail.status_conflict')
      : t('incident.detail.status_change_failed'))
    // 他の人の変更などで画面が古い可能性があるので、本体と履歴を取り直す
    await Promise.all([refresh(), loadHistories()])
    syncSelectedStatus()
  } finally {
    submitting.value = false
  }
}

async function onAssign() {
  if (!showAssignDialog.value || !assigneeId.value || submitting.value) return
  submitting.value = true
  try {
    const res = await assignIncident(props.incidentId, {
      assigneeId: assigneeId.value,
      assigneeType: 'USER',
    })
    incident.value = res.data
    showAssignDialog.value = false
    assigneeId.value = undefined
    showSuccess(t('incident.detail.assigned'))
    emit('updated')
  } catch {
    showError(t('incident.detail.assign_failed'))
  } finally {
    submitting.value = false
  }
}

async function onDelete() {
  try {
    await deleteIncident(props.incidentId)
    showSuccess(t('incident.detail.deleted'))
    emit('back')
  } catch {
    showError(t('incident.page.delete_failed'))
  }
}

onMounted(() => loadIncident())
watch(() => props.incidentId, () => loadIncident())
</script>

<template>
  <div v-if="incident">
    <!-- 戻るボタン + アクション -->
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <Button icon="pi pi-arrow-left" :label="$t('incident.detail.back_to_list')" text size="small" @click="emit('back')" />
      <div class="flex flex-wrap items-center justify-end gap-1">
        <Button
          v-if="incident.canEdit"
          icon="pi pi-pencil"
          :label="$t('button.edit')"
          text
          size="small"
          @click="emit('edit')"
        />
        <Button
          v-if="incident.allowedTransitions.length > 0"
          icon="pi pi-sync"
          :label="$t('incident.detail.change_status')"
          text
          size="small"
          @click="openStatusDialog"
        />
        <Button
          v-if="canManage"
          icon="pi pi-user"
          :label="$t('incident.detail.assign')"
          text
          size="small"
          @click="showAssignDialog = true"
        />
        <Button
          v-if="canManage"
          icon="pi pi-trash"
          :label="$t('button.delete')"
          text
          size="small"
          severity="danger"
          @click="onDelete"
        />
      </div>
    </div>

    <!-- インシデント本体 -->
    <div class="rounded-xl border border-surface-300 bg-surface-0 p-6 [overflow-wrap:anywhere] dark:border-surface-600 dark:bg-surface-800">
      <div class="mb-3 flex flex-wrap items-center gap-2">
        <span
          data-testid="incident-status"
          :class="getStatusClass(incident.status)"
          class="rounded px-2 py-0.5 text-xs font-medium"
        >
          {{ getStatusLabel(incident.status) }}
        </span>
        <span
          :class="getPriorityClass(incident.priority)"
          class="rounded px-2 py-0.5 text-xs font-medium"
        >
          {{ getPriorityLabel(incident.priority) }}
        </span>
        <span
          v-if="incident.isSlaBreached"
          class="rounded bg-red-100 px-2 py-0.5 text-xs font-medium text-red-700 dark:bg-red-900 dark:text-red-300"
        >
          <i class="pi pi-exclamation-triangle mr-1" />{{ $t('incident.page.sla_breached') }}
        </span>
      </div>

      <h2 class="mb-2 text-xl font-bold">{{ incident.title }}</h2>

      <div class="mb-4 flex flex-wrap items-center gap-3 text-sm text-surface-400">
        <span>{{ $t('incident.detail.reported_at', { time: relativeTime(incident.createdAt) }) }}</span>
        <span>{{ $t('incident.detail.updated_at', { time: relativeTime(incident.updatedAt) }) }}</span>
        <span v-if="incident.slaDeadline">
          {{ $t('incident.list.deadline', { date: formatDateTime(incident.slaDeadline) }) }}
        </span>
      </div>

      <div v-if="incident.description" class="whitespace-pre-wrap text-sm leading-relaxed">
        {{ incident.description }}
      </div>
      <div v-else class="text-sm text-surface-400">{{ $t('incident.detail.no_description') }}</div>
    </div>

    <!-- ステータス変更履歴 -->
    <div class="mt-6" data-testid="incident-status-history">
      <h3 class="mb-3 text-sm font-semibold text-surface-500">
        {{ $t('incident.detail.status_history') }}
      </h3>
      <ul class="flex flex-col gap-3 [overflow-wrap:anywhere]">
        <li
          v-for="history in histories"
          :key="history.id"
          class="rounded-lg border border-surface-100 bg-surface-0 p-4 dark:border-surface-600 dark:bg-surface-800"
        >
          <div class="flex flex-wrap items-center gap-2 text-sm">
            <template v-if="history.fromStatus">
              <span>{{ getStatusLabel(history.fromStatus) }}</span>
              <i class="pi pi-arrow-right text-xs text-surface-400" />
            </template>
            <span class="font-medium">{{ getStatusLabel(history.toStatus) }}</span>
          </div>
          <div class="mt-1 flex flex-wrap items-center gap-2 text-xs text-surface-400">
            <span class="font-medium text-surface-600 dark:text-surface-300">{{ history.user.displayName }}</span>
            <span>{{ formatDateTime(history.createdAt) }}</span>
          </div>
          <p v-if="history.comment" class="mt-2 whitespace-pre-wrap text-sm">{{ history.comment }}</p>
        </li>
      </ul>
      <div v-if="historyLoadFailed" class="py-4 text-center text-sm text-surface-400">
        <p class="mb-2">{{ $t('incident.page.load_failed') }}</p>
        <Button :label="$t('incident.page.retry')" size="small" @click="loadHistories()" />
      </div>
      <div v-else-if="histories.length === 0" class="py-4 text-center text-sm text-surface-400">
        {{ $t('incident.detail.no_status_history') }}
      </div>
    </div>

    <!-- コメント一覧 -->
    <div class="mt-6">
      <h3 class="mb-3 text-sm font-semibold text-surface-500">
        {{ $t('incident.detail.comment_count', { count: comments.length }) }}
      </h3>
      <div class="flex flex-col gap-3 [overflow-wrap:anywhere]">
        <div
          v-for="comment in comments"
          :key="comment.id"
          class="rounded-lg border border-surface-100 bg-surface-0 p-4 dark:border-surface-600 dark:bg-surface-800"
        >
          <div class="mb-2 flex items-center gap-2 text-xs text-surface-400">
            <span class="font-medium text-surface-600 dark:text-surface-300">
              {{ comment.user.displayName }}
            </span>
            <span>{{ relativeTime(comment.createdAt) }}</span>
          </div>
          <p class="whitespace-pre-wrap text-sm">{{ comment.body }}</p>
        </div>
      </div>
      <div v-if="comments.length === 0" class="py-4 text-center text-sm text-surface-400">
        {{ $t('incident.detail.no_comments') }}
      </div>
    </div>

    <!-- ステータス変更ダイアログ -->
    <Dialog
      v-model:visible="showStatusDialog"
      :header="$t('incident.detail.change_status')"
      modal
      class="w-full max-w-md"
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('incident.detail.new_status') }}</label>
          <Select
            v-model="selectedStatus"
            :options="statusOptions"
            option-label="label"
            option-value="value"
            :placeholder="$t('incident.detail.status_placeholder')"
            class="w-full"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ commentRequired ? $t('incident.detail.comment_required') : $t('incident.detail.comment_optional') }}</label>
          <Textarea
            v-model="statusComment"
            auto-resize
            rows="3"
            maxlength="500"
            :required="commentRequired"
            class="w-full"
            :placeholder="$t('incident.detail.status_reason')"
          />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showStatusDialog = false" />
        <Button :label="$t('incident.detail.change')" :loading="submitting" :disabled="!canSubmitStatus" @click="onChangeStatus" />
      </template>
    </Dialog>

    <!-- 担当者割当ダイアログ -->
    <Dialog
      v-model:visible="showAssignDialog"
      :header="$t('incident.detail.assign')"
      modal
      class="w-full max-w-md"
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('incident.detail.user_id') }}</label>
          <InputNumber v-model="assigneeId" class="w-full" :placeholder="$t('incident.detail.user_id_placeholder')" />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showAssignDialog = false" />
        <Button :label="$t('incident.detail.assign_submit')" :loading="submitting" :disabled="!assigneeId" @click="onAssign" />
      </template>
    </Dialog>
  </div>

  <div v-else-if="loading" class="flex justify-center py-12">
    <LoadingBounce />
  </div>

  <div v-else-if="loadError === 'forbidden'" class="py-12 text-center">
    <p class="mb-4 text-surface-600 dark:text-surface-300">{{ $t('incident.detail.not_found') }}</p>
    <Button :label="$t('incident.detail.back_to_list')" @click="emit('back')" />
  </div>

  <div v-else-if="loadError === 'unexpected'" class="py-12 text-center">
    <p class="mb-4 text-surface-600 dark:text-surface-300">{{ $t('incident.page.load_failed') }}</p>
    <div class="flex justify-center gap-2">
      <Button :label="$t('incident.page.retry')" @click="loadIncident" />
      <Button :label="$t('incident.detail.back_to_list')" text @click="emit('back')" />
    </div>
  </div>
</template>
