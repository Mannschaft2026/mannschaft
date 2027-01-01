<script setup lang="ts">
import type { CreditLimitRequestDetailResponse, CreditLimitRequestStatus } from '~/types/advertiser'

definePageMeta({ middleware: ['auth', 'system-admin'] })
const advertiserApi = useAdvertiserApi()
const { t } = useI18n()
const { formatDate } = useDatetime()
const { success, error: showError } = useNotification()

const requests = ref<CreditLimitRequestDetailResponse[]>([])
const loading = ref(true)
/** 取得失敗は「申請なし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const loadError = ref<unknown>(null)
const statusFilter = ref<CreditLimitRequestStatus | null>(null)
const showRejectDialog = ref(false)
const selectedRequestId = ref<number>(0)
const rejectNote = ref('')

const statusOptions = computed(() => [
  { label: t('admin_ads.credit_limit_requests.filter_all'), value: null },
  { label: t('admin_ads.credit_limit_requests.status_pending'), value: 'PENDING' },
  { label: t('admin_ads.credit_limit_requests.status_approved'), value: 'APPROVED' },
  { label: t('admin_ads.credit_limit_requests.status_rejected'), value: 'REJECTED' },
])

async function load() {
  loading.value = true
  loadError.value = null
  try {
    const params: Record<string, string> = {}
    if (statusFilter.value) params.status = statusFilter.value
    const res = await advertiserApi.adminGetCreditLimitRequests(params)
    requests.value = res.data
  }
  catch (error) {
    requests.value = []
    loadError.value = error
  }
  finally { loading.value = false }
}

async function approve(id: number) {
  try {
    await advertiserApi.adminApproveCreditLimitRequest(id)
    success(t('admin_ads.credit_limit_requests.approved'))
    await load()
  }
  catch { showError(t('admin_ads.credit_limit_requests.approve_failed')) }
}

function openReject(id: number) {
  selectedRequestId.value = id
  rejectNote.value = ''
  showRejectDialog.value = true
}

async function reject() {
  try {
    await advertiserApi.adminRejectCreditLimitRequest(selectedRequestId.value, {
      reviewNote: rejectNote.value || undefined,
    })
    success(t('admin_ads.credit_limit_requests.rejected'))
    showRejectDialog.value = false
    await load()
  }
  catch { showError(t('admin_ads.credit_limit_requests.reject_failed')) }
}

function statusSeverity(status: CreditLimitRequestStatus) {
  return status === 'APPROVED' ? 'success' : status === 'REJECTED' ? 'danger' : 'warn'
}

watch(statusFilter, () => load())
onMounted(load)
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_ads.credit_limit_requests.title')" />
      <Select v-model="statusFilter" :options="statusOptions" option-label="label" option-value="value" class="w-40" />
    </div>

    <div v-if="loading" class="flex justify-center py-10"><LoadingBounce /></div>

    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      testid="ad-credit-limit-requests-error-state"
      @retry="load"
    />

    <DataTable v-else :value="requests" striped-rows>
      <Column field="companyName" :header="$t('admin_ads.credit_limit_requests.column_advertiser')" />
      <Column field="currentLimit" :header="$t('admin_ads.credit_limit_requests.column_current_limit')">
        <template #body="{ data }">¥{{ data.currentLimit.toLocaleString() }}</template>
      </Column>
      <Column field="requestedLimit" :header="$t('admin_ads.credit_limit_requests.column_requested_limit')">
        <template #body="{ data }">¥{{ data.requestedLimit.toLocaleString() }}</template>
      </Column>
      <Column field="reason" :header="$t('admin_ads.credit_limit_requests.column_reason')" style="max-width: 200px">
        <template #body="{ data }">
          <span class="line-clamp-2">{{ data.reason }}</span>
        </template>
      </Column>
      <Column field="status" :header="$t('label.status')">
        <template #body="{ data }">
          <Tag :value="data.status" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column field="createdAt" :header="$t('admin_ads.credit_limit_requests.column_created_at')">
        <template #body="{ data }">{{ formatDate(data.createdAt) }}</template>
      </Column>
      <Column :header="$t('label.actions')">
        <template #body="{ data }">
          <div v-if="data.status === 'PENDING'" class="flex gap-1">
            <Button :label="$t('admin_ads.credit_limit_requests.approve')" size="small" severity="success" @click="approve(data.id)" />
            <Button :label="$t('admin_ads.credit_limit_requests.reject')" size="small" severity="danger" @click="openReject(data.id)" />
          </div>
          <span v-else-if="data.reviewNote" class="text-xs text-surface-400">{{ data.reviewNote }}</span>
        </template>
      </Column>
    </DataTable>

    <Dialog v-model:visible="showRejectDialog" :header="$t('admin_ads.credit_limit_requests.reject_dialog_title')" :style="{ width: '400px' }" modal>
      <div class="mb-4">
        <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.credit_limit_requests.reject_reason') }}</label>
        <Textarea v-model="rejectNote" rows="3" class="w-full" :placeholder="$t('admin_ads.credit_limit_requests.reject_reason_placeholder')" />
      </div>
      <div class="flex justify-end gap-2">
        <Button :label="$t('button.cancel')" severity="secondary" @click="showRejectDialog = false" />
        <Button :label="$t('admin_ads.credit_limit_requests.reject_confirm')" severity="danger" @click="reject" />
      </div>
    </Dialog>
  </div>
</template>
