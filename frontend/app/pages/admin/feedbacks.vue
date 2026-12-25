<script setup lang="ts">
import type { FeedbackResponse, FeedbackStatus } from '~/types/admin-report'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const adminReportApi = useAdminReportApi()
const scopeStore = useScopeStore()
const { success, error: showError } = useNotification()
const { formatDateTime } = useDatetime()

const feedbacks = ref<FeedbackResponse[]>([])
const loading = ref(false)
const statusFilter = ref<FeedbackStatus | undefined>(undefined)
const page = ref(0)
const totalRecords = ref(0)
const pageSize = 20
// 後から発行した読み込みだけを反映する（絞り込み・スコープを素早く変えたとき古い応答で上書きしない）
let loadSequence = 0
const showRespondDialog = ref(false)
const selectedFeedback = ref<FeedbackResponse | null>(null)
const respondForm = ref({ adminResponse: '', isPublicResponse: false })
const showStatusDialog = ref(false)
const newStatus = ref<FeedbackStatus>('OPEN')

const statusOptions = computed<{ label: string; value: FeedbackStatus }[]>(() => [
  { label: t('admin_support.feedbacks.status_open'), value: 'OPEN' },
  { label: t('admin_support.feedbacks.status_in_progress'), value: 'IN_PROGRESS' },
  { label: t('admin_support.feedbacks.status_responded'), value: 'RESPONDED' },
  { label: t('admin_support.feedbacks.status_closed'), value: 'CLOSED' },
])
const filterOptions = computed(() => [
  { label: t('admin_support.feedbacks.all'), value: undefined },
  ...statusOptions.value,
])

function statusLabel(status: FeedbackStatus) {
  return statusOptions.value.find((option) => option.value === status)?.label ?? status
}

// admin API は scopeType・scopeId が必須（欠落は 400）。チーム／組織スコープのときだけ呼ぶ。
const apiScopeType = computed<'TEAM' | 'ORGANIZATION' | null>(() => {
  if (scopeStore.current.type === 'team') return 'TEAM'
  if (scopeStore.current.type === 'organization') return 'ORGANIZATION'
  return null
})
const apiScopeId = computed(() => {
  const value = Number(scopeStore.current.id)
  return Number.isSafeInteger(value) && value > 0 ? value : null
})
const hasValidScope = computed(() => apiScopeType.value !== null && apiScopeId.value !== null)

// 入口ガード: 対象スコープの ADMIN / DEPUTY_ADMIN（BE の checkAdminOrAbove と同じ。CMP-261121-2127）。
const { ready } = useAdminScopeGuard('DEPUTY_ADMIN')

async function load() {
  const sequence = ++loadSequence
  // 入口ガードの判定が通るまで admin API を呼ばない。
  const scopeType = apiScopeType.value
  const scopeId = apiScopeId.value
  if (!ready.value || scopeType === null || scopeId === null) return
  loading.value = true
  try {
    const res = await adminReportApi.getFeedbacks({
      scopeType,
      scopeId,
      status: statusFilter.value,
      page: page.value,
      size: pageSize,
    })
    if (sequence !== loadSequence) return
    // 状態の変更で現在のページが空になったら前のページへ戻す
    if (res.data.length === 0 && page.value > 0) {
      page.value = Math.max(0, Math.min(page.value - 1, res.meta.totalPages - 1))
      await load()
      return
    }
    feedbacks.value = res.data
    totalRecords.value = res.meta.total
  } catch {
    if (sequence !== loadSequence) return
    feedbacks.value = []
    totalRecords.value = 0
    showError(t('admin_support.feedbacks.load_failed'))
  } finally {
    if (sequence === loadSequence) loading.value = false
  }
}

function onPage(event: { page: number }) {
  page.value = event.page
  load()
}

function openRespond(fb: FeedbackResponse) {
  selectedFeedback.value = fb
  respondForm.value = {
    adminResponse: fb.adminResponse ?? '',
    isPublicResponse: fb.isPublicResponse,
  }
  showRespondDialog.value = true
}

async function respond() {
  if (!selectedFeedback.value) return
  try {
    await adminReportApi.respondToFeedback(selectedFeedback.value.id, respondForm.value)
    success(t('admin_support.feedbacks.responded'))
    showRespondDialog.value = false
    await load()
  } catch {
    showError(t('admin_support.feedbacks.respond_failed'))
  }
}

function openStatusChange(fb: FeedbackResponse) {
  selectedFeedback.value = fb
  newStatus.value = fb.status
  showStatusDialog.value = true
}

async function changeStatus() {
  if (!selectedFeedback.value) return
  try {
    await adminReportApi.updateFeedbackStatus(selectedFeedback.value.id, {
      status: newStatus.value,
    })
    success(t('admin_support.feedbacks.status_changed'))
    showStatusDialog.value = false
    await load()
  } catch {
    showError(t('admin_support.feedbacks.status_change_failed'))
  }
}

function statusSeverity(status: FeedbackStatus) {
  switch (status) {
    case 'OPEN':
      return 'info'
    case 'IN_PROGRESS':
      return 'warn'
    case 'RESPONDED':
      return 'success'
    case 'CLOSED':
      return 'secondary'
  }
}

watch(statusFilter, () => {
  page.value = 0
  load()
})
// スコープを切り替えたら、前のスコープの一覧を残さず1ページ目から読み直す
watch([apiScopeType, apiScopeId], () => {
  page.value = 0
  feedbacks.value = []
  totalRecords.value = 0
  load()
})
whenAdminGuardReady(ready, load)
</script>

<template>
  <div v-if="ready" class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_support.feedbacks.title')" />
      <Select
        v-model="statusFilter"
        :options="filterOptions"
        option-label="label"
        option-value="value"
        :placeholder="$t('label.status')"
        class="w-40"
      />
    </div>

    <PersonalScopeUnsupportedNotice v-if="!hasValidScope" />

    <DataTable
      v-else
      :value="feedbacks"
      :loading="loading"
      lazy
      paginator
      :rows="pageSize"
      :total-records="totalRecords"
      :first="page * pageSize"
      striped-rows
      data-key="id"
      @page="onPage"
    >
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_support.feedbacks.empty') }}</div>
      </template>
      <Column field="category" :header="$t('admin_support.feedbacks.column_category')" style="width: 100px" />
      <Column field="title" :header="$t('admin_support.feedbacks.column_title')" />
      <Column :header="$t('label.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column :header="$t('admin_support.feedbacks.column_votes')" style="width: 80px">
        <template #body="{ data }">
          <span class="font-medium">{{ data.voteCount }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_support.feedbacks.column_anonymous')" style="width: 80px">
        <template #body="{ data }">
          <i
            :class="
              data.isAnonymous ? 'pi pi-check text-green-500' : 'pi pi-minus text-surface-300'
            "
          />
        </template>
      </Column>
      <Column :header="$t('admin_support.feedbacks.column_received_at')" style="width: 140px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDateTime(data.createdAt) }}</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 200px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button :label="$t('admin_support.feedbacks.respond')" size="small" @click="openRespond(data)" />
            <Button
              :label="$t('label.status')"
              size="small"
              severity="secondary"
              @click="openStatusChange(data)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <!-- 回答ダイアログ -->
    <Dialog
      v-model:visible="showRespondDialog"
      :header="$t('admin_support.feedbacks.respond_dialog_title')"
      :style="{ width: '600px' }"
      modal
    >
      <div v-if="selectedFeedback" class="flex flex-col gap-4">
        <div class="rounded border border-surface-300 bg-surface-50 p-3">
          <p class="text-xs text-surface-500">{{ selectedFeedback.category }}</p>
          <p class="font-medium">{{ selectedFeedback.title }}</p>
          <p class="mt-1 text-sm">{{ selectedFeedback.body }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_support.feedbacks.response') }}</label>
          <Textarea v-model="respondForm.adminResponse" rows="4" class="w-full" />
        </div>
        <div class="flex items-center gap-2">
          <Checkbox v-model="respondForm.isPublicResponse" :binary="true" input-id="isPublic" />
          <label for="isPublic" class="text-sm">{{ $t('admin_support.feedbacks.public_response') }}</label>
        </div>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" @click="showRespondDialog = false" />
          <Button :label="$t('admin_support.feedbacks.respond_submit')" @click="respond" />
        </div>
      </template>
    </Dialog>

    <!-- ステータス変更ダイアログ -->
    <Dialog
      v-model:visible="showStatusDialog"
      :header="$t('admin_support.feedbacks.status_dialog_title')"
      :style="{ width: '400px' }"
      modal
    >
      <div class="mb-4">
        <label class="mb-1 block text-sm font-medium">{{ $t('admin_support.feedbacks.new_status') }}</label>
        <Select
          v-model="newStatus"
          :options="statusOptions"
          option-label="label"
          option-value="value"
          class="w-full"
        />
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" @click="showStatusDialog = false" />
          <Button :label="$t('admin_support.feedbacks.change_submit')" @click="changeStatus" />
        </div>
      </template>
    </Dialog>
  </div>
</template>
