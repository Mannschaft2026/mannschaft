<script setup lang="ts">
import type {
  IncidentResponse,
  IncidentStatus,
  IncidentCommentResponse,
} from '~/types/incident'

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
  deleteIncident,
  getComments,
} = useIncidentApi()
const { success: showSuccess, error: showError } = useNotification()
const { relativeTime } = useRelativeTime()
const { formatDateTime } = useDatetime()

const incident = ref<IncidentResponse | null>(null)
const comments = ref<IncidentCommentResponse[]>([])
const loading = ref(false)
const showStatusDialog = ref(false)
const showAssignDialog = ref(false)
const selectedStatus = ref<IncidentStatus>('OPEN')
const statusComment = ref('')
const assigneeId = ref<number | undefined>(undefined)
const submitting = ref(false)
const loadError = ref<'forbidden' | 'unexpected' | null>(null)

const statusOptions = computed(() => [
  { label: t('incident.page.status_open'), value: 'OPEN' },
  { label: t('incident.page.status_in_progress'), value: 'IN_PROGRESS' },
  { label: t('incident.page.status_resolved'), value: 'RESOLVED' },
  { label: t('incident.page.status_closed'), value: 'CLOSED' },
])

function getStatusClass(status: IncidentStatus): string {
  switch (status) {
    case 'OPEN': return 'bg-blue-100 text-blue-700 dark:bg-blue-900 dark:text-blue-300'
    case 'IN_PROGRESS': return 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300'
    case 'RESOLVED': return 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300'
    case 'CLOSED': return 'bg-surface-100 text-surface-500 dark:bg-surface-700 dark:text-surface-400'
    default: return 'bg-surface-100'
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

async function onAssign() {
  if (!assigneeId.value || submitting.value) return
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
          @click="showAssignDialog = true"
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
