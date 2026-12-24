<script setup lang="ts">
import type {
  StoragePlanResponse,
  CreateStoragePlanRequest,
  TeamStorageUsageResponse,
} from '~/types/storage-plan'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const {
  getStoragePlans,
  createStoragePlan,
  updateStoragePlan,
  deleteStoragePlan,
  getStorageUsage,
} = useStoragePlanApi()
const { success, error: showError } = useNotification()

const plans = ref<StoragePlanResponse[]>([])
const usageList = ref<TeamStorageUsageResponse[]>([])
const loading = ref(true)
const activeTab = ref(0)

// 作成・編集ダイアログ
const showDialog = ref(false)
const editingId = ref<number | null>(null)
const submitting = ref(false)
const emptyForm = (): CreateStoragePlanRequest => ({
  name: '', freeQuotaBytes: 0, monthlyPrice: 0, yearlyPrice: 0, overageUnitPrice: 0, hardCapBytes: 0,
})
const form = ref<CreateStoragePlanRequest>(emptyForm())

function formatBytes(bytes: number): string {
  if (bytes === 0) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB', 'TB']
  const i = Math.floor(Math.log(bytes) / Math.log(1024))
  return `${(bytes / Math.pow(1024, i)).toFixed(1)} ${units[i]}`
}

function formatYen(value: number): string {
  return `¥${value.toLocaleString('ja-JP')}`
}

function usageSeverity(percent: number): string {
  if (percent >= 90) return 'danger'
  if (percent >= 70) return 'warning'
  return 'success'
}

async function loadPlans() {
  loading.value = true
  try {
    const res = await getStoragePlans()
    plans.value = res.data
  } catch {
    showError(t('admin_catalog.storage_plans.load_failed'))
  } finally {
    loading.value = false
  }
}

async function loadUsage() {
  try {
    const res = await getStorageUsage()
    usageList.value = res.data
  } catch {
    showError(t('admin_catalog.storage_plans.usage_load_failed'))
  }
}

function openCreate() {
  editingId.value = null
  form.value = emptyForm()
  showDialog.value = true
}

function openEdit(plan: StoragePlanResponse) {
  editingId.value = plan.id
  const { name, freeQuotaBytes, monthlyPrice, yearlyPrice, overageUnitPrice, hardCapBytes } = plan
  form.value = { name, freeQuotaBytes, monthlyPrice, yearlyPrice, overageUnitPrice, hardCapBytes }
  showDialog.value = true
}

async function submitForm() {
  if (!form.value.name) return
  submitting.value = true
  try {
    if (editingId.value) {
      await updateStoragePlan(editingId.value, form.value)
      success(t('admin_catalog.storage_plans.updated'))
    } else {
      await createStoragePlan(form.value)
      success(t('admin_catalog.storage_plans.created'))
    }
    showDialog.value = false
    await loadPlans()
  } catch {
    showError(editingId.value ? t('admin_catalog.storage_plans.update_failed') : t('admin_catalog.storage_plans.create_failed'))
  } finally {
    submitting.value = false
  }
}

async function handleDelete(id: number) {
  try {
    await deleteStoragePlan(id)
    success(t('admin_catalog.storage_plans.deleted'))
    await loadPlans()
  } catch {
    showError(t('admin_catalog.storage_plans.delete_failed'))
  }
}

onMounted(async () => {
  await Promise.all([loadPlans(), loadUsage()])
})
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_catalog.storage_plans.title')" />
      <Button :label="$t('admin_catalog.storage_plans.create_new')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <TabView v-model:active-index="activeTab">
      <!-- プラン一覧タブ -->
      <TabPanel :header="$t('admin_catalog.storage_plans.tab_plans')" value="0">
        <PageLoading v-if="loading" size="40px" />

        <DataTable v-else :value="plans" data-key="id" striped-rows>
          <template #empty>
            <DashboardEmptyState icon="pi pi-database" :message="$t('admin_catalog.storage_plans.empty')" />
          </template>

          <Column field="name" :header="$t('admin_catalog.storage_plans.name')" />

          <Column :header="$t('admin_catalog.storage_plans.column_free_quota')" style="width: 120px">
            <template #body="{ data }">
              {{ formatBytes(data.freeQuotaBytes) }}
            </template>
          </Column>

          <Column :header="$t('admin_catalog.storage_plans.column_monthly_price')" style="width: 110px">
            <template #body="{ data }">
              {{ formatYen(data.monthlyPrice) }}
            </template>
          </Column>

          <Column :header="$t('admin_catalog.storage_plans.column_yearly_price')" style="width: 110px">
            <template #body="{ data }">
              {{ formatYen(data.yearlyPrice) }}
            </template>
          </Column>

          <Column :header="$t('admin_catalog.storage_plans.column_overage_price')" style="width: 110px">
            <template #body="{ data }">
              {{ formatYen(data.overageUnitPrice) }}/GB
            </template>
          </Column>

          <Column :header="$t('admin_catalog.storage_plans.column_hard_cap')" style="width: 130px">
            <template #body="{ data }">
              {{ formatBytes(data.hardCapBytes) }}
            </template>
          </Column>

          <Column :header="$t('admin_catalog.storage_plans.column_state')" style="width: 80px">
            <template #body="{ data }">
              <Tag
                :value="data.isActive ? $t('admin_catalog.storage_plans.active') : $t('admin_catalog.storage_plans.inactive')"
                :severity="data.isActive ? 'success' : 'secondary'"
              />
            </template>
          </Column>

          <Column :header="$t('label.actions')" style="width: 120px">
            <template #body="{ data }">
              <div class="flex gap-1">
                <Button
                  v-tooltip="$t('button.edit')"
                  icon="pi pi-pencil"
                  size="small"
                  severity="secondary"
                  text
                  @click="openEdit(data)"
                />
                <Button
                  v-tooltip="$t('button.delete')"
                  icon="pi pi-trash"
                  size="small"
                  severity="danger"
                  text
                  @click="handleDelete(data.id)"
                />
              </div>
            </template>
          </Column>
        </DataTable>
      </TabPanel>

      <!-- チーム使用状況タブ -->
      <TabPanel :header="$t('admin_catalog.storage_plans.tab_usage')" value="1">
        <DataTable :value="usageList" data-key="teamId" striped-rows>
          <template #empty>
            <DashboardEmptyState icon="pi pi-chart-bar" :message="$t('admin_catalog.storage_plans.usage_empty')" />
          </template>

          <Column field="teamName" :header="$t('admin_catalog.storage_plans.column_team')" />
          <Column field="planName" :header="$t('admin_catalog.storage_plans.column_plan')" style="width: 140px" />

          <Column :header="$t('admin_catalog.storage_plans.column_used')" style="width: 180px">
            <template #body="{ data }">
              {{ formatBytes(data.usedBytes) }} / {{ formatBytes(data.totalBytes) }}
            </template>
          </Column>

          <Column :header="$t('admin_catalog.storage_plans.column_usage_rate')" style="width: 200px">
            <template #body="{ data }">
              <div class="flex items-center gap-2">
                <ProgressBar
                  :value="data.usagePercent"
                  :show-value="false"
                  class="h-2 flex-1"
                  :class="{ 'p-progressbar-danger': data.usagePercent >= 90 }"
                />
                <Tag
                  :value="`${data.usagePercent}%`"
                  :severity="usageSeverity(data.usagePercent)"
                  class="min-w-[3.5rem] text-center"
                />
              </div>
            </template>
          </Column>
        </DataTable>
      </TabPanel>
    </TabView>

    <!-- 作成・編集ダイアログ -->
    <Dialog
      v-model:visible="showDialog"
      :header="editingId ? $t('admin_catalog.storage_plans.dialog_edit_title') : $t('admin_catalog.storage_plans.dialog_create_title')"
      :style="{ width: '520px' }"
      modal
      :draggable="false"
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.storage_plans.name') }} <span class="text-red-500">*</span>
          </label>
          <InputText v-model="form.name" class="w-full" :placeholder="$t('admin_catalog.storage_plans.name_placeholder')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.storage_plans.free_quota_bytes') }}</label>
          <InputNumber v-model="form.freeQuotaBytes" :min="0" class="w-full" />
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.storage_plans.monthly_price_yen') }}</label>
            <InputNumber v-model="form.monthlyPrice" :min="0" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.storage_plans.yearly_price_yen') }}</label>
            <InputNumber v-model="form.yearlyPrice" :min="0" class="w-full" />
          </div>
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.storage_plans.overage_price_yen') }}</label>
            <InputNumber v-model="form.overageUnitPrice" :min="0" :max-fraction-digits="2" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.storage_plans.hard_cap_bytes') }}</label>
            <InputNumber v-model="form.hardCapBytes" :min="0" class="w-full" />
          </div>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" text @click="showDialog = false" />
        <Button
          :label="editingId ? $t('admin_catalog.storage_plans.submit_update') : $t('admin_catalog.storage_plans.submit_create')"
          icon="pi pi-check"
          :loading="submitting"
          :disabled="!form.name"
          @click="submitForm"
        />
      </template>
    </Dialog>
  </div>
</template>
