<script setup lang="ts">
import type { AdvertiserAccountDetailResponse, AdvertiserAccountStatus } from '~/types/advertiser'

definePageMeta({ middleware: ['auth', 'system-admin'] })
const advertiserApi = useAdvertiserApi()
const { t } = useI18n()
const { formatDate } = useDatetime()
const { success, error: showError } = useNotification()

const accounts = ref<AdvertiserAccountDetailResponse[]>([])
const loading = ref(true)
/** 取得失敗は「アカウントなし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const loadError = ref<unknown>(null)
const statusFilter = ref<AdvertiserAccountStatus | null>(null)
const showCreditDialog = ref(false)
const selectedAccountId = ref<number>(0)
const newCreditLimit = ref<number>(0)
const showSuspendDialog = ref(false)
const suspendReason = ref('')

const statusOptions = computed(() => [
  { label: t('admin_ads.advertiser_accounts.filter_all'), value: null },
  { label: t('admin_ads.advertiser_accounts.status_pending'), value: 'PENDING' },
  { label: t('admin_ads.advertiser_accounts.status_active'), value: 'ACTIVE' },
  { label: t('admin_ads.advertiser_accounts.status_suspended'), value: 'SUSPENDED' },
])

async function load() {
  loading.value = true
  loadError.value = null
  try {
    const params: Record<string, string> = {}
    if (statusFilter.value) params.status = statusFilter.value
    const res = await advertiserApi.adminGetAdvertiserAccounts(params)
    accounts.value = res.data
  }
  catch (error) {
    accounts.value = []
    loadError.value = error
  }
  finally { loading.value = false }
}

async function approve(id: number) {
  try {
    await advertiserApi.adminApproveAccount(id)
    success(t('admin_ads.advertiser_accounts.approved'))
    await load()
  }
  catch { showError(t('admin_ads.advertiser_accounts.approve_failed')) }
}

function openSuspend(id: number) {
  selectedAccountId.value = id
  suspendReason.value = ''
  showSuspendDialog.value = true
}

async function suspend() {
  try {
    await advertiserApi.adminSuspendAccount(selectedAccountId.value, { reason: suspendReason.value || undefined })
    success(t('admin_ads.advertiser_accounts.suspended'))
    showSuspendDialog.value = false
    await load()
  }
  catch { showError(t('admin_ads.advertiser_accounts.suspend_failed')) }
}

function openCreditLimit(id: number, currentLimit: number) {
  selectedAccountId.value = id
  newCreditLimit.value = currentLimit
  showCreditDialog.value = true
}

async function updateCreditLimit() {
  try {
    await advertiserApi.adminUpdateCreditLimit(selectedAccountId.value, { creditLimit: newCreditLimit.value })
    success(t('admin_ads.advertiser_accounts.credit_updated'))
    showCreditDialog.value = false
    await load()
  }
  catch { showError(t('admin_ads.advertiser_accounts.update_failed')) }
}

function statusSeverity(status: AdvertiserAccountStatus) {
  return status === 'ACTIVE' ? 'success' : status === 'PENDING' ? 'warn' : 'danger'
}

watch(statusFilter, () => load())
onMounted(load)
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_ads.advertiser_accounts.title')" />
      <Select v-model="statusFilter" :options="statusOptions" option-label="label" option-value="value" class="w-40" />
    </div>

    <div v-if="loading" class="flex justify-center py-10"><LoadingBounce /></div>

    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      testid="advertiser-accounts-error-state"
      @retry="load"
    />

    <DataTable v-else :value="accounts" striped-rows>
      <Column field="companyName" :header="$t('admin_ads.advertiser_accounts.column_company')" />
      <Column field="contactEmail" :header="$t('admin_ads.advertiser_accounts.column_email')" />
      <Column field="billingMethod" :header="$t('admin_ads.advertiser_accounts.column_billing')" />
      <Column field="creditLimit" :header="$t('admin_ads.advertiser_accounts.column_credit_limit')">
        <template #body="{ data }">¥{{ data.creditLimit.toLocaleString() }}</template>
      </Column>
      <Column field="status" :header="$t('label.status')">
        <template #body="{ data }">
          <Tag :value="data.status" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column field="createdAt" :header="$t('admin_ads.advertiser_accounts.column_created_at')">
        <template #body="{ data }">{{ formatDate(data.createdAt) }}</template>
      </Column>
      <Column :header="$t('label.actions')">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button v-if="data.status === 'PENDING'" :label="$t('admin_ads.advertiser_accounts.approve')" size="small" severity="success" @click="approve(data.id)" />
            <Button v-if="data.status === 'ACTIVE'" :label="$t('admin_ads.advertiser_accounts.suspend')" size="small" severity="danger" @click="openSuspend(data.id)" />
            <Button icon="pi pi-wallet" size="small" severity="secondary" text @click="openCreditLimit(data.id, data.creditLimit)" />
          </div>
        </template>
      </Column>
    </DataTable>

    <!-- 停止ダイアログ -->
    <Dialog v-model:visible="showSuspendDialog" :header="$t('admin_ads.advertiser_accounts.suspend_dialog_title')" :style="{ width: '400px' }" modal>
      <div class="mb-4">
        <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.advertiser_accounts.suspend_reason') }}</label>
        <Textarea v-model="suspendReason" rows="3" class="w-full" />
      </div>
      <div class="flex justify-end gap-2">
        <Button :label="$t('button.cancel')" severity="secondary" @click="showSuspendDialog = false" />
        <Button :label="$t('admin_ads.advertiser_accounts.suspend_confirm')" severity="danger" @click="suspend" />
      </div>
    </Dialog>

    <!-- 与信枠ダイアログ -->
    <Dialog v-model:visible="showCreditDialog" :header="$t('admin_ads.advertiser_accounts.credit_dialog_title')" :style="{ width: '400px' }" modal>
      <div class="mb-4">
        <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.advertiser_accounts.new_credit_limit') }}</label>
        <InputNumber v-model="newCreditLimit" :min="1" mode="currency" currency="JPY" locale="ja-JP" class="w-full" />
      </div>
      <div class="flex justify-end gap-2">
        <Button :label="$t('button.cancel')" severity="secondary" @click="showCreditDialog = false" />
        <Button :label="$t('button.update')" @click="updateCreditLimit" />
      </div>
    </Dialog>
  </div>
</template>
