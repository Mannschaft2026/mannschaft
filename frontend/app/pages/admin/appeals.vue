<script setup lang="ts">
import type { AppealStatus, ModerationAppeal } from '~/types/moderation'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const { getAppeals, reviewAppeal } = useModerationApi()
const { error: showError, success: showSuccess } = useNotification()
const { formatDateTime } = useDatetime()

const appeals = ref<ModerationAppeal[]>([])
const loading = ref(false)
const statusFilter = ref<AppealStatus | undefined>(undefined)
const page = ref(0)
const totalRecords = ref(0)
const pageSize = 20
// 後から発行した読み込みだけを反映する（絞り込みを素早く変えたとき古い応答で上書きしない）
let loadSequence = 0

// ダイアログ
const dialogVisible = ref(false)
const dialogAction = ref<'ACCEPTED' | 'REJECTED'>('ACCEPTED')
const selectedAppeal = ref<ModerationAppeal | null>(null)
const reviewNote = ref('')
const submitting = ref(false)

const statusOptions = computed(() => [
  { label: t('admin_support.appeals.all'), value: undefined },
  { label: t('admin_support.appeals.invited'), value: 'INVITED' },
  { label: t('admin_support.appeals.pending'), value: 'PENDING' },
  { label: t('admin_support.appeals.accepted'), value: 'ACCEPTED' },
  { label: t('admin_support.appeals.rejected'), value: 'REJECTED' },
])

async function load() {
  const sequence = ++loadSequence
  loading.value = true
  try {
    const res = await getAppeals({ status: statusFilter.value, page: page.value, size: pageSize })
    if (sequence !== loadSequence) return
    // 審査で現在のページが空になったら前のページへ戻す
    if (res.data.length === 0 && page.value > 0) {
      page.value = Math.max(0, Math.min(page.value - 1, res.meta.totalPages - 1))
      await load()
      return
    }
    appeals.value = res.data
    totalRecords.value = res.meta.total
  } catch {
    if (sequence !== loadSequence) return
    appeals.value = []
    totalRecords.value = 0
    showError(t('admin_support.appeals.load_failed'))
  } finally {
    if (sequence === loadSequence) loading.value = false
  }
}

function onPage(event: { page: number }) {
  page.value = event.page
  load()
}

function openDialog(appeal: ModerationAppeal, action: 'ACCEPTED' | 'REJECTED') {
  selectedAppeal.value = appeal
  dialogAction.value = action
  reviewNote.value = ''
  dialogVisible.value = true
}

async function submitReview() {
  if (!selectedAppeal.value) return
  submitting.value = true
  try {
    await reviewAppeal(selectedAppeal.value.id, {
      status: dialogAction.value,
      reviewNote: reviewNote.value,
    })
    showSuccess(dialogAction.value === 'ACCEPTED' ? t('admin_support.appeals.accept_done') : t('admin_support.appeals.reject_done'))
    dialogVisible.value = false
    await load()
  } catch {
    showError(t('admin_support.appeals.review_failed'))
  } finally {
    submitting.value = false
  }
}

function getStatusSeverity(status: AppealStatus) {
  switch (status) {
    case 'INVITED':
      return 'info'
    case 'PENDING':
      return 'warn'
    case 'ACCEPTED':
      return 'success'
    case 'REJECTED':
      return 'danger'
    default:
      return 'secondary'
  }
}

function getStatusLabel(status: AppealStatus) {
  switch (status) {
    case 'INVITED':
      return t('admin_support.appeals.invited')
    case 'PENDING':
      return t('admin_support.appeals.pending')
    case 'ACCEPTED':
      return t('admin_support.appeals.accepted')
    case 'REJECTED':
      return t('admin_support.appeals.rejected')
    default:
      return status
  }
}

watch(statusFilter, () => {
  page.value = 0
  load()
})
onMounted(() => load())
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-6 flex items-center justify-between">
      <h1 class="text-2xl font-bold">{{ $t('admin_support.appeals.title') }}</h1>
      <Select
        v-model="statusFilter"
        :options="statusOptions"
        option-label="label"
        option-value="value"
        :placeholder="$t('label.status')"
        class="w-36"
      />
    </div>

    <DataTable
      :value="appeals"
      :loading="loading"
      data-key="id"
      striped-rows
      lazy
      paginator
      :rows="pageSize"
      :total-records="totalRecords"
      :first="page * pageSize"
      @page="onPage"
    >
      <template #empty>
        <div class="py-12 text-center">
          <i class="pi pi-inbox mb-3 text-4xl text-surface-300" />
          <p class="text-surface-400">{{ $t('admin_support.appeals.empty') }}</p>
        </div>
      </template>

      <Column field="id" header="ID" style="width: 80px" />

      <Column :header="$t('admin_support.appeals.column_target')" style="width: 120px">
        <template #body="{ data }">
          <span class="text-sm">{{ $t('admin_support.appeals.report_ref', { id: data.reportId }) }}</span>
        </template>
      </Column>

      <Column :header="$t('admin_support.appeals.column_applicant')">
        <template #body="{ data }">
          <span class="text-sm font-medium">{{ data.displayName ?? $t('confirmable.withdrawn_user') }}</span>
          <span class="ml-1 text-xs text-surface-400">(ID: {{ data.userId }})</span>
        </template>
      </Column>

      <Column :header="$t('admin_support.appeals.column_reason')">
        <template #body="{ data }">
          <span class="line-clamp-2 max-w-xs text-sm">{{ data.appealReason ?? '-' }}</span>
        </template>
      </Column>

      <Column :header="$t('label.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag :value="getStatusLabel(data.status)" :severity="getStatusSeverity(data.status)" />
        </template>
      </Column>

      <Column :header="$t('admin_support.appeals.column_created_at')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDateTime(data.createdAt) }}</span>
        </template>
      </Column>

      <Column :header="$t('label.actions')" style="width: 160px">
        <template #body="{ data }">
          <div v-if="data.status === 'PENDING'" class="flex gap-2">
            <Button
              :label="$t('admin_support.appeals.accept')"
              icon="pi pi-check"
              size="small"
              severity="success"
              @click="openDialog(data, 'ACCEPTED')"
            />
            <Button
              :label="$t('admin_support.appeals.reject')"
              icon="pi pi-times"
              size="small"
              severity="danger"
              @click="openDialog(data, 'REJECTED')"
            />
          </div>
          <span v-else-if="data.status === 'INVITED'" class="text-xs text-surface-400">-</span>
          <span v-else class="text-xs text-surface-400">{{ $t('admin_support.appeals.handled') }}</span>
        </template>
      </Column>
    </DataTable>

    <!-- 承認/却下ダイアログ -->
    <Dialog
      v-model:visible="dialogVisible"
      :header="dialogAction === 'ACCEPTED' ? $t('admin_support.appeals.dialog_accept_title') : $t('admin_support.appeals.dialog_reject_title')"
      modal
      style="width: 460px"
    >
      <div v-if="selectedAppeal" class="flex flex-col gap-4">
        <p class="text-sm">
          <span class="mr-3">{{ $t('admin_support.appeals.report_ref', { id: selectedAppeal.reportId }) }}</span>
          <span class="font-medium">{{ selectedAppeal.displayName ?? $t('confirmable.withdrawn_user') }}</span>
          <span class="ml-1 text-xs text-surface-400">(ID: {{ selectedAppeal.userId }})</span>
        </p>
        <div class="rounded-lg bg-surface-50 p-3 dark:bg-surface-800">
          <p class="mb-1 text-xs font-medium text-surface-400">{{ $t('admin_support.appeals.appeal_text') }}</p>
          <p class="text-sm">{{ selectedAppeal.appealReason ?? '-' }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_support.appeals.review_note') }}</label>
          <Textarea
            v-model="reviewNote"
            :placeholder="$t('admin_support.appeals.review_note_placeholder')"
            rows="3"
            class="w-full"
          />
        </div>
      </div>
      <template #footer>
        <Button
          :label="$t('button.cancel')"
          severity="secondary"
          :disabled="submitting"
          @click="dialogVisible = false"
        />
        <Button
          :label="dialogAction === 'ACCEPTED' ? $t('admin_support.appeals.accept_submit') : $t('admin_support.appeals.reject_submit')"
          :severity="dialogAction === 'ACCEPTED' ? 'success' : 'danger'"
          :loading="submitting"
          @click="submitReview"
        />
      </template>
    </Dialog>
  </div>
</template>
