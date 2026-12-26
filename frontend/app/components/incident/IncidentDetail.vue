<script setup lang="ts">
import type {
  IncidentAssignee,
  IncidentResponse,
  IncidentStatus,
  IncidentCommentResponse,
} from '~/types/incident'
import { parseApiError } from '~/utils/apiError'

const props = defineProps<{
  incidentId: number
  canManage?: boolean
}>()

const emit = defineEmits<{
  back: []
  updated: []
}>()

const { t } = useI18n()
const {
  getIncident,
  changeStatus,
  assignIncident,
  listAssigneeCandidates,
  deleteIncident,
  getComments,
} = useIncidentApi()
const { success: showSuccess, error: showError } = useNotification()
const { relativeTime } = useRelativeTime()
const { formatDateTime } = useDatetime()
const { confirmAction, closeConfirm } = useConfirmDialog()
const { statusOptions, getStatusClass, getStatusLabel, getPriorityClass, getPriorityLabel } = useIncidentLabels()

const incident = ref<IncidentResponse | null>(null)
const comments = ref<IncidentCommentResponse[]>([])
const loading = ref(false)
const showStatusDialog = ref(false)
const showAssignDialog = ref(false)
const selectedStatus = ref<IncidentStatus>('REPORTED')
const statusComment = ref('')
const assigneeId = ref<number | null>(null)
const candidates = ref<IncidentAssignee[]>([])
const candidatesLoading = ref(false)
const candidatesFailed = ref(false)
/** 名前を引けない利用者（退会など）は、BE が displayName を null で返す。 */
const displayNameOf = (assignee: IncidentAssignee): string => assignee.displayName ?? t('incident.detail.unknown_user')
const candidateOptions = computed(() => candidates.value.map((c) => ({ ...c, displayName: displayNameOf(c) })))
/** 候補の取得は「最後の要求が勝つ」。閉じた後や開き直した後に届く古い応答は捨てる。 */
let candidatesSeq = 0
const submitting = ref(false)
let unmounted = false
const loadError = ref<'forbidden' | 'unexpected' | null>(null)

async function loadIncident() {
  loading.value = true
  loadError.value = null
  incident.value = null
  comments.value = []
  try {
    const [incRes, comRes] = await Promise.all([
      getIncident(props.incidentId),
      getComments(props.incidentId),
    ])
    incident.value = incRes.data
    comments.value = comRes.data
  } catch (error) {
    const status = (error as { statusCode?: number; status?: number; response?: { status?: number } }).statusCode
      ?? (error as { status?: number }).status
      ?? (error as { response?: { status?: number } }).response?.status
    loadError.value = status === 403 || status === 404 ? 'forbidden' : 'unexpected'
    showError(t('incident.page.load_failed'))
  } finally {
    loading.value = false
  }
}

function openStatusDialog() {
  if (!incident.value) return
  selectedStatus.value = incident.value.status
  statusComment.value = ''
  showStatusDialog.value = true
}

async function onChangeStatus() {
  if (submitting.value) return
  submitting.value = true
  try {
    const res = await changeStatus(props.incidentId, {
      status: selectedStatus.value,
      comment: statusComment.value || undefined,
    })
    incident.value = res.data
    showStatusDialog.value = false
    showSuccess(t('incident.detail.status_changed'))
    emit('updated')
  } catch {
    showError(t('incident.detail.status_change_failed'))
  } finally {
    submitting.value = false
  }
}

async function loadCandidates() {
  const seq = ++candidatesSeq
  candidatesLoading.value = true
  candidatesFailed.value = false
  candidates.value = []
  assigneeId.value = null
  try {
    const res = await listAssigneeCandidates(props.incidentId)
    if (seq === candidatesSeq) candidates.value = res.data
  } catch {
    // 失敗はダイアログ内に出して再試行させる（「候補0件」と混同しない）
    if (seq === candidatesSeq) candidatesFailed.value = true
  } finally {
    if (seq === candidatesSeq) candidatesLoading.value = false
  }
}

function openAssignDialog() {
  showAssignDialog.value = true
  void loadCandidates()
}

async function reloadAssignees() {
  const id = props.incidentId
  try {
    const res = await getIncident(id)
    if (id === props.incidentId) incident.value = res.data
  } catch {
    showError(t('incident.page.load_failed'))
  }
}

async function onAssign() {
  if (assigneeId.value === null || submitting.value) return
  const id = props.incidentId
  submitting.value = true
  try {
    const res = await assignIncident(id, {
      assigneeId: assigneeId.value,
      assigneeType: 'USER',
    })
    if (id !== props.incidentId) return
    incident.value = res.data
    showAssignDialog.value = false
    showSuccess(t('incident.detail.assigned'))
    emit('updated')
  } catch (error) {
    const { code } = parseApiError(error)
    if (code === 'INCIDENT_008' || code === 'INCIDENT_011') {
      showError(t(code === 'INCIDENT_008' ? 'incident.detail.assign_not_eligible' : 'incident.detail.assign_duplicate'))
      // 画面の候補・担当者が古いので取り直す
      void loadCandidates()
      if (code === 'INCIDENT_011') void reloadAssignees()
    } else {
      showError(t('incident.detail.assign_failed'))
    }
  } finally {
    submitting.value = false
  }
}

function onDelete() {
  if (!incident.value) return
  const { id, title } = incident.value
  confirmAction({
    header: t('dialog.confirm_title'),
    message: t('incident.detail.delete_confirm', { title }),
    acceptLabel: t('button.delete'),
    rejectLabel: t('button.cancel'),
    onAccept: () => removeIncident(id, title),
  })
}

/** 処理中に画面を離れていたら、今見ているものの結果と取り違えないよう件名を添え、画面は動かさない。 */
async function removeIncident(id: number, title: string) {
  const hasLeft = () => unmounted || id !== props.incidentId
  try {
    await deleteIncident(id)
    if (hasLeft()) {
      showSuccess(t('incident.detail.deleted'), title)
      return
    }
    showSuccess(t('incident.detail.deleted'))
    emit('back')
  } catch {
    if (hasLeft()) showError(t('incident.page.delete_failed'), title)
    else showError(t('incident.page.delete_failed'))
  }
}

watch(showAssignDialog, (open) => {
  if (!open) candidatesSeq++
})
onMounted(() => loadIncident())
onBeforeUnmount(() => {
  unmounted = true
  closeConfirm()
})
watch(() => props.incidentId, () => {
  closeConfirm()
  showAssignDialog.value = false
  showStatusDialog.value = false
  loadIncident()
})
</script>

<template>
  <div v-if="incident">
    <!-- 戻るボタン + アクション -->
    <div class="mb-4 flex items-center justify-between">
      <Button icon="pi pi-arrow-left" :label="$t('incident.detail.back_to_list')" text size="small" @click="emit('back')" />
      <div v-if="canManage" class="flex items-center gap-1">
        <Button
          icon="pi pi-sync"
          :label="$t('incident.detail.change_status')"
          text
          size="small"
          @click="openStatusDialog"
        />
        <Button
          icon="pi pi-user"
          :label="$t('incident.detail.assign')"
          text
          size="small"
          @click="openAssignDialog"
        />
        <Button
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
    <div class="rounded-xl border border-surface-300 bg-surface-0 p-6 dark:border-surface-600 dark:bg-surface-800">
      <div class="mb-3 flex flex-wrap items-center gap-2">
        <span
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

      <h2 class="mb-2 text-xl font-bold [overflow-wrap:anywhere]">{{ incident.title }}</h2>

      <div class="mb-4 flex flex-wrap items-center gap-3 text-sm text-surface-400">
        <span>{{ $t('incident.detail.reported_at', { time: relativeTime(incident.createdAt) }) }}</span>
        <span>{{ $t('incident.detail.updated_at', { time: relativeTime(incident.updatedAt) }) }}</span>
        <span v-if="incident.slaDeadline">
          {{ $t('incident.list.deadline', { date: formatDateTime(incident.slaDeadline) }) }}
        </span>
      </div>

      <div class="mb-4 flex flex-wrap items-center gap-2 text-sm" data-testid="incident-assignees">
        <span class="text-surface-500">{{ $t('incident.detail.assignees') }}</span>
        <span
          v-for="assignee in incident.assignees"
          :key="assignee.userId"
          class="min-w-0 rounded bg-surface-100 px-2 py-0.5 [overflow-wrap:anywhere] dark:bg-surface-700"
        >
          {{ displayNameOf(assignee) }}
        </span>
        <span v-if="incident.assignees.length === 0" class="text-surface-400">
          {{ $t('incident.detail.unassigned') }}
        </span>
      </div>

      <div v-if="incident.description" class="whitespace-pre-wrap text-sm leading-relaxed [overflow-wrap:anywhere]">
        {{ incident.description }}
      </div>
      <div v-else class="text-sm text-surface-400">{{ $t('incident.detail.no_description') }}</div>
    </div>

    <!-- コメント一覧 -->
    <div class="mt-6">
      <h3 class="mb-3 text-sm font-semibold text-surface-500">
        {{ $t('incident.detail.comment_count', { count: comments.length }) }}
      </h3>
      <div class="flex flex-col gap-3">
        <div
          v-for="comment in comments"
          :key="comment.id"
          class="rounded-lg border border-surface-100 bg-surface-0 p-4 dark:border-surface-600 dark:bg-surface-800"
        >
          <div class="mb-2 flex items-center gap-2 text-xs text-surface-400">
            <span class="font-medium text-surface-600 dark:text-surface-300">
              {{ $t('incident.detail.user', { id: comment.userId }) }}
            </span>
            <span>{{ relativeTime(comment.createdAt) }}</span>
          </div>
          <p class="whitespace-pre-wrap text-sm [overflow-wrap:anywhere]">{{ comment.body }}</p>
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
            class="w-full"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('incident.detail.comment_optional') }}</label>
          <Textarea
            v-model="statusComment"
            auto-resize
            rows="3"
            class="w-full"
            :placeholder="$t('incident.detail.status_reason')"
          />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showStatusDialog = false" />
        <Button :label="$t('incident.detail.change')" :loading="submitting" @click="onChangeStatus" />
      </template>
    </Dialog>

    <!-- 担当者割当ダイアログ -->
    <Dialog
      v-model:visible="showAssignDialog"
      :header="$t('incident.detail.assign')"
      modal
      class="w-full max-w-md"
    >
      <div v-if="candidatesLoading" class="flex justify-center py-4" data-testid="incident-candidates-loading">
        <LoadingBounce />
      </div>
      <div v-else-if="candidatesFailed" class="py-2 text-center">
        <p class="mb-3 text-sm text-surface-600 dark:text-surface-300">{{ $t('incident.detail.candidates_failed') }}</p>
        <Button :label="$t('incident.page.retry')" size="small" @click="loadCandidates" />
      </div>
      <p v-else-if="candidates.length === 0" class="py-2 text-center text-sm text-surface-500">
        {{ $t('incident.detail.no_candidates') }}
      </p>
      <div v-else>
        <label id="incident-assignee-label" for="incident-assignee" class="mb-1 block text-sm font-medium">
          {{ $t('incident.detail.assignee') }}
        </label>
        <Select
          v-model="assigneeId"
          :options="candidateOptions"
          option-label="displayName"
          option-value="userId"
          label-id="incident-assignee"
          aria-labelledby="incident-assignee-label"
          filter
          :placeholder="$t('incident.detail.assignee_placeholder')"
          class="w-full"
        />
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showAssignDialog = false" />
        <Button :label="$t('incident.detail.assign_submit')" :loading="submitting" :disabled="assigneeId === null" @click="onAssign" />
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
