<script setup lang="ts">
import type { TaxSettingResponse, CreateTaxSettingRequest, UpdateTaxSettingRequest } from '~/types/tax-setting'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const { getTaxSettings, createTaxSetting, updateTaxSetting, deleteTaxSetting } = useTaxSettingApi()
const { success, error: showError } = useNotification()
const { formatDate } = useDatetime()

const taxSettings = ref<TaxSettingResponse[]>([])
const loading = ref(true)
/** 取得失敗は「税率なし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const loadFailed = ref(false)

// ダイアログ制御
const showDialog = ref(false)
const editingId = ref<number | null>(null)
const submitting = ref(false)
const confirmDelete = ref(false)
const deleteTarget = ref<TaxSettingResponse | null>(null)

const emptyForm = (): CreateTaxSettingRequest => ({
  name: '',
  rate: 10,
  isIncludedInPrice: true,
  isActive: true,
})
const form = ref<CreateTaxSettingRequest>(emptyForm())

const dialogHeader = computed(() => editingId.value ? t('admin_catalog.tax_settings.dialog_edit_title') : t('admin_catalog.tax_settings.add'))

async function load() {
  loading.value = true
  loadFailed.value = false
  try {
    const res = await getTaxSettings()
    taxSettings.value = res.data
  }
  catch {
    taxSettings.value = []
    loadFailed.value = true
  }
  finally { loading.value = false }
}

function openCreate() {
  editingId.value = null
  form.value = emptyForm()
  showDialog.value = true
}

function openEdit(item: TaxSettingResponse) {
  editingId.value = item.id
  form.value = {
    name: item.name,
    rate: item.rate,
    isIncludedInPrice: item.isIncludedInPrice,
    isActive: item.isActive,
  }
  showDialog.value = true
}

async function submit() {
  if (!form.value.name) return
  submitting.value = true
  try {
    if (editingId.value) {
      const body: UpdateTaxSettingRequest = { ...form.value }
      await updateTaxSetting(editingId.value, body)
      success(t('admin_catalog.tax_settings.updated'))
    }
    else {
      await createTaxSetting(form.value)
      success(t('admin_catalog.tax_settings.added'))
    }
    showDialog.value = false
    await load()
  }
  catch {
    showError(editingId.value ? t('admin_catalog.tax_settings.update_failed') : t('admin_catalog.tax_settings.add_failed'))
  }
  finally { submitting.value = false }
}

function openDelete(item: TaxSettingResponse) {
  deleteTarget.value = item
  confirmDelete.value = true
}

async function handleDelete() {
  if (!deleteTarget.value) return
  try {
    await deleteTaxSetting(deleteTarget.value.id)
    success(t('admin_catalog.tax_settings.deleted'))
    confirmDelete.value = false
    deleteTarget.value = null
    await load()
  }
  catch { showError(t('admin_catalog.tax_settings.delete_failed')) }
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_catalog.tax_settings.title')" />
      <Button :label="$t('admin_catalog.tax_settings.add')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PageLoading v-if="loading" />

    <DashboardErrorState
      v-else-if="loadFailed"
      testid="tax-settings-error-state"
      @retry="load"
    />

    <DataTable
      v-else
      :value="taxSettings"
      data-key="id"
      striped-rows
    >
      <template #empty>
        <DashboardEmptyState icon="pi pi-percentage" :message="$t('admin_catalog.tax_settings.empty')" />
      </template>

      <Column field="name" :header="$t('admin_catalog.tax_settings.name')" />

      <Column :header="$t('admin_catalog.tax_settings.column_rate')" style="width: 120px">
        <template #body="{ data }">
          {{ data.rate }}%
        </template>
      </Column>

      <Column :header="$t('admin_catalog.tax_settings.column_display')" style="width: 140px">
        <template #body="{ data }">
          <Tag
            :value="data.isIncludedInPrice ? $t('admin_catalog.tax_settings.tax_included') : $t('admin_catalog.tax_settings.tax_excluded')"
            :severity="data.isIncludedInPrice ? 'info' : 'warning'"
          />
        </template>
      </Column>

      <Column :header="$t('label.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag
            :value="data.isActive ? $t('admin_catalog.tax_settings.active') : $t('admin_catalog.tax_settings.inactive')"
            :severity="data.isActive ? 'success' : 'secondary'"
          />
        </template>
      </Column>

      <Column :header="$t('admin_catalog.tax_settings.column_updated_at')" style="width: 140px">
        <template #body="{ data }">
          <span class="text-sm">
            {{ formatDate(data.updatedAt) }}
          </span>
        </template>
      </Column>

      <Column :header="$t('label.actions')" style="width: 140px">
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
              @click="openDelete(data)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <!-- 作成/編集ダイアログ -->
    <Dialog
      v-model:visible="showDialog"
      :header="dialogHeader"
      :style="{ width: '480px' }"
      modal
      :draggable="false"
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.tax_settings.name') }} <span class="text-red-500">*</span>
          </label>
          <InputText
            v-model="form.name"
            class="w-full"
            :placeholder="$t('admin_catalog.tax_settings.name_placeholder')"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.tax_settings.rate_percent') }}<span class="text-red-500">*</span>
          </label>
          <InputNumber
            v-model="form.rate"
            :min="0"
            :max="100"
            :max-fraction-digits="2"
            suffix="%"
            class="w-full"
          />
        </div>
        <div class="flex items-center gap-3">
          <ToggleSwitch v-model="form.isIncludedInPrice" />
          <label class="text-sm font-medium">
            {{ form.isIncludedInPrice ? $t('admin_catalog.tax_settings.show_tax_included') : $t('admin_catalog.tax_settings.show_tax_excluded') }}
          </label>
        </div>
        <div class="flex items-center gap-3">
          <ToggleSwitch v-model="form.isActive" />
          <label class="text-sm font-medium">
            {{ form.isActive ? $t('admin_catalog.tax_settings.active') : $t('admin_catalog.tax_settings.inactive') }}
          </label>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" text @click="showDialog = false" />
        <Button
          :label="editingId ? $t('admin_catalog.tax_settings.submit_update') : $t('admin_catalog.tax_settings.submit_add')"
          icon="pi pi-check"
          :loading="submitting"
          :disabled="!form.name"
          @click="submit"
        />
      </template>
    </Dialog>

    <!-- 削除確認ダイアログ -->
    <Dialog
      v-model:visible="confirmDelete"
      :header="$t('admin_catalog.tax_settings.delete_title')"
      :style="{ width: '400px' }"
      modal
      :draggable="false"
    >
      <p>
        {{ $t('admin_catalog.tax_settings.delete_confirm', { name: deleteTarget?.name, rate: deleteTarget?.rate }) }}
      </p>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" text @click="confirmDelete = false" />
        <Button :label="$t('admin_catalog.tax_settings.submit_delete')" icon="pi pi-trash" severity="danger" @click="handleDelete" />
      </template>
    </Dialog>
  </div>
</template>
