<script setup lang="ts">
import type {
  StoragePlanResponse,
  StorageScopeType,
  StorageUsageSort,
  SystemStorageUsageResponse,
} from '~/types/storage-plan'
import { formatBytes } from '~/utils/formatBytes'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import {
  CAPACITY_UNITS,
  MAX_INCLUDED_BYTES,
  fromCapacity,
  toCapacity,
  type Capacity,
  type CapacityUnit,
} from '~/utils/storageCapacity'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const { getStoragePlans, updateStoragePlan, getStorageUsage } = useStoragePlanApi()
const { success, error: showError } = useNotification()
const { confirmAction } = useConfirmDialog()

const activeTab = ref(0)
const scopeTypes: StorageScopeType[] = ['ORGANIZATION', 'TEAM', 'PERSONAL']
const scopeLabel = (type: StorageScopeType) => t(`admin_catalog.storage_plans.scope_${type}`)

// ---- プラン一覧 ----
const plans = ref<StoragePlanResponse[]>([])
const plansLoading = ref(true)
const plansError = ref<unknown>(null)

async function loadPlans() {
  plansLoading.value = true
  plansError.value = null
  try {
    plans.value = (await getStoragePlans()).data
  } catch (error) {
    plansError.value = error
  } finally {
    plansLoading.value = false
  }
}

// ---- 使用状況 ----
const PAGE_SIZE = 20
const usage = ref<SystemStorageUsageResponse[]>([])
const usageTotal = ref(0)
const usagePage = ref(0)
const usageLoading = ref(true)
const usageError = ref<unknown>(null)
/** Select は null を未選択として空欄にするので、「すべて」も値を持たせる。 */
const scopeFilter = ref<StorageScopeType | 'ALL'>('ALL')
const overOnly = ref(false)
const sort = ref<StorageUsageSort>('USAGE_RATE')
// 絞り込みを続けて変えたときに、遅れて返った古い応答で上書きしない
let usageRequest = 0

async function loadUsage() {
  const request = ++usageRequest
  usageLoading.value = true
  usageError.value = null
  try {
    const res = await getStorageUsage({
      ...(scopeFilter.value !== 'ALL' ? { scopeType: scopeFilter.value } : {}),
      overOnly: overOnly.value,
      sort: sort.value,
      page: usagePage.value,
      size: PAGE_SIZE,
    })
    if (request !== usageRequest) return
    usage.value = res.data
    usageTotal.value = res.meta.total
  } catch (error) {
    if (request === usageRequest) usageError.value = error
  } finally {
    if (request === usageRequest) usageLoading.value = false
  }
}

watch([scopeFilter, overOnly, sort], () => {
  usagePage.value = 0
  loadUsage()
})

function onUsagePage(event: { page: number }) {
  usagePage.value = event.page
  loadUsage()
}

const scopeOptions = computed(() => [
  { value: 'ALL', label: t('admin_catalog.storage_plans.filter_all') },
  ...scopeTypes.map((type) => ({ value: type, label: scopeLabel(type) })),
])
const sortOptions = computed(() => [
  { value: 'USAGE_RATE', label: t('admin_catalog.storage_plans.sort_usage_rate') },
  { value: 'USED_BYTES', label: t('admin_catalog.storage_plans.sort_used_bytes') },
])

/** 個人名は扱わないので、個人は ID で示す。名前の無いチーム・組織は削除済み。 */
function targetLabel(row: SystemStorageUsageResponse): string {
  if (row.scopeName) return row.scopeName
  const key = row.scopeType === 'PERSONAL' ? 'target_id' : 'target_deleted'
  return t(`admin_catalog.storage_plans.${key}`, { id: row.scopeId })
}

function usageSeverity(percent: number): string {
  if (percent >= 90) return 'danger'
  if (percent >= 70) return 'warn'
  return 'success'
}

// ---- 編集 ----
const showDialog = ref(false)
const editing = ref<StoragePlanResponse | null>(null)
const submitting = ref(false)
const form = ref<{ name: string; value: number | null; unit: CapacityUnit }>({ name: '', value: 0, unit: 'B' })

/** 容量に手を付けていなければ、単位変換を通さず元のバイト数を返す。 */
const newBytes = computed(() => {
  const plan = editing.value
  const { value, unit } = form.value
  if (!plan || value === null) return null
  const original = toCapacity(plan.includedBytes)
  if (value === original.value && unit === original.unit) return plan.includedBytes
  return fromCapacity({ value, unit })
})
const nameValid = computed(() => {
  const name = form.value.name.trim()
  return name.length > 0 && name.length <= 100
})
const bytesValid = computed(
  () => newBytes.value !== null && newBytes.value >= 1 && newBytes.value <= MAX_INCLUDED_BYTES,
)

const capacityText = ({ value, unit }: Capacity) => `${value} ${unit}`

function openEdit(plan: StoragePlanResponse) {
  editing.value = plan
  form.value = { name: plan.name, ...toCapacity(plan.includedBytes) }
  showDialog.value = true
}

async function save(plan: StoragePlanResponse, includedBytes: number) {
  submitting.value = true
  try {
    await updateStoragePlan(plan.id, {
      name: form.value.name.trim(),
      includedBytes,
      expectedName: plan.name,
      expectedIncludedBytes: plan.includedBytes,
    })
    success(t('admin_catalog.storage_plans.updated'))
    showDialog.value = false
    await Promise.all([loadPlans(), loadUsage()])
  } catch (error) {
    if (getLoadErrorHttpStatus(error) === 409) {
      showError(t('admin_catalog.storage_plans.update_conflict'))
      showDialog.value = false
      await loadPlans()
      return
    }
    showError(t('admin_catalog.storage_plans.update_failed'))
  } finally {
    submitting.value = false
  }
}

function submit() {
  const plan = editing.value
  const bytes = newBytes.value
  if (!plan || bytes === null || !nameValid.value || !bytesValid.value) return
  if (bytes === plan.includedBytes) {
    save(plan, bytes)
    return
  }
  const lines = [
    t('admin_catalog.storage_plans.confirm_message', {
      before: capacityText(toCapacity(plan.includedBytes)),
      after: capacityText({ value: form.value.value!, unit: form.value.unit }),
    }),
  ]
  if (bytes < plan.includedBytes) lines.push(t('admin_catalog.storage_plans.confirm_decrease'))
  confirmAction({
    header: t('admin_catalog.storage_plans.confirm_title'),
    message: lines.join('\n'),
    onAccept: () => save(plan, bytes),
  })
}

onMounted(() => {
  loadPlans()
  loadUsage()
})
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4">
      <PageHeader :title="$t('admin_catalog.storage_plans.title')" />
    </div>

    <TabView v-model:active-index="activeTab">
      <!-- プラン一覧タブ -->
      <TabPanel :header="$t('admin_catalog.storage_plans.tab_plans')" value="0">
        <PageLoading v-if="plansLoading" size="40px" />
        <DashboardErrorState
          v-else-if="plansError"
          :error="plansError"
          :title="$t('admin_catalog.storage_plans.load_failed')"
          testid="storage-plans-error"
          @retry="loadPlans"
        />
        <DataTable v-else :value="plans" data-key="id" striped-rows table-style="min-width: 36rem">
          <template #empty>
            <DashboardEmptyState icon="pi pi-database" :message="$t('admin_catalog.storage_plans.empty')" />
          </template>

          <Column field="name" :header="$t('admin_catalog.storage_plans.name')" />

          <Column :header="$t('admin_catalog.storage_plans.column_scope')">
            <template #body="{ data }">{{ scopeLabel(data.scopeLevel) }}</template>
          </Column>

          <Column :header="$t('admin_catalog.storage_plans.column_free_quota')">
            <template #body="{ data }">{{ capacityText(toCapacity(data.includedBytes)) }}</template>
          </Column>

          <Column :header="$t('admin_catalog.storage_plans.column_default')">
            <template #body="{ data }">
              <Tag v-if="data.isDefault" :value="$t('admin_catalog.storage_plans.default_plan')" />
            </template>
          </Column>

          <Column :header="$t('label.actions')" style="width: 80px">
            <template #body="{ data }">
              <Button
                v-tooltip="$t('button.edit')"
                :aria-label="$t('button.edit')"
                :data-testid="`plan-edit-${data.id}`"
                icon="pi pi-pencil"
                size="small"
                severity="secondary"
                text
                @click="openEdit(data)"
              />
            </template>
          </Column>
        </DataTable>
      </TabPanel>

      <!-- 使用状況タブ -->
      <TabPanel :header="$t('admin_catalog.storage_plans.tab_usage')" value="1">
        <p class="mb-3 text-sm text-surface-500">{{ $t('admin_catalog.storage_plans.usage_note') }}</p>
        <div class="mb-3 flex flex-wrap items-center gap-4">
          <Select
            v-model="scopeFilter"
            :options="scopeOptions"
            option-label="label"
            option-value="value"
            :aria-label="$t('admin_catalog.storage_plans.column_type')"
            data-testid="usage-scope"
          />
          <Select
            v-model="sort"
            :options="sortOptions"
            option-label="label"
            option-value="value"
            :aria-label="$t('admin_catalog.storage_plans.sort_label')"
            data-testid="usage-sort"
          />
          <label class="flex items-center gap-2 text-sm">
            <Checkbox v-model="overOnly" binary data-testid="usage-over-only" />
            {{ $t('admin_catalog.storage_plans.over_only') }}
          </label>
        </div>

        <DashboardErrorState
          v-if="usageError"
          :error="usageError"
          :title="$t('admin_catalog.storage_plans.usage_load_failed')"
          testid="storage-usage-error"
          @retry="loadUsage"
        />
        <DataTable
          v-else
          :value="usage"
          :loading="usageLoading"
          :rows="PAGE_SIZE"
          :first="usagePage * PAGE_SIZE"
          :total-records="usageTotal"
          lazy
          paginator
          striped-rows
          table-style="min-width: 44rem"
          @page="onUsagePage"
        >
          <template #empty>
            <DashboardEmptyState
              v-if="!usageLoading"
              icon="pi pi-chart-bar"
              :message="$t('admin_catalog.storage_plans.usage_empty')"
            />
          </template>

          <Column :header="$t('admin_catalog.storage_plans.column_type')">
            <template #body="{ data }">{{ scopeLabel(data.scopeType) }}</template>
          </Column>
          <Column :header="$t('admin_catalog.storage_plans.column_target')">
            <template #body="{ data }">{{ targetLabel(data) }}</template>
          </Column>
          <Column field="planName" :header="$t('admin_catalog.storage_plans.column_plan')" />
          <Column :header="$t('admin_catalog.storage_plans.column_used')">
            <template #body="{ data }">
              {{ formatBytes(data.usedBytes) }} / {{ formatBytes(data.includedBytes) }}
            </template>
          </Column>
          <Column :header="$t('admin_catalog.storage_plans.column_usage_rate')" style="width: 220px">
            <template #body="{ data }">
              <div class="flex items-center gap-2">
                <ProgressBar
                  :value="Math.min(data.usagePercent, 100)"
                  :show-value="false"
                  class="h-2 flex-1"
                />
                <Tag
                  :value="`${data.usagePercent.toFixed(1)}%`"
                  :severity="usageSeverity(data.usagePercent)"
                  class="min-w-[3.5rem] text-center"
                />
              </div>
            </template>
          </Column>
        </DataTable>
      </TabPanel>
    </TabView>

    <!-- 編集ダイアログ -->
    <Dialog
      v-model:visible="showDialog"
      :header="$t('admin_catalog.storage_plans.dialog_edit_title')"
      :style="{ width: 'min(520px, 95vw)' }"
      modal
      :draggable="false"
    >
      <div class="flex flex-col gap-4">
        <div>
          <label for="plan-name" class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.storage_plans.name') }} <span class="text-red-500">*</span>
          </label>
          <InputText id="plan-name" v-model="form.name" data-testid="plan-name" maxlength="100" class="w-full" />
        </div>
        <div>
          <label for="plan-capacity" class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.storage_plans.column_free_quota') }} <span class="text-red-500">*</span>
          </label>
          <div class="flex gap-2">
            <InputNumber
              v-model="form.value"
              input-id="plan-capacity"
              data-testid="plan-capacity"
              :min="0"
              :max-fraction-digits="3"
              class="flex-1"
            />
            <Select
              v-model="form.unit"
              :options="[...CAPACITY_UNITS]"
              :aria-label="$t('admin_catalog.storage_plans.capacity_unit')"
              data-testid="plan-unit"
              class="w-28"
            />
          </div>
          <small v-if="!bytesValid" class="text-red-500">
            {{ $t('admin_catalog.storage_plans.capacity_invalid') }}
          </small>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" text @click="showDialog = false" />
        <Button
          :label="$t('admin_catalog.storage_plans.submit_update')"
          data-testid="plan-submit"
          icon="pi pi-check"
          :loading="submitting"
          :disabled="!nameValid || !bytesValid"
          @click="submit"
        />
      </template>
    </Dialog>
  </div>
</template>
