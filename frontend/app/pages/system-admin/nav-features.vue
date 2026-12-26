<script setup lang="ts">
import Button from 'primevue/button'
import Column from 'primevue/column'
import DataTable from 'primevue/datatable'
import Dialog from 'primevue/dialog'
import InputNumber from 'primevue/inputnumber'
import InputText from 'primevue/inputtext'
import Tag from 'primevue/tag'
import ToggleSwitch from 'primevue/toggleswitch'

import type { NavFeatureAdminItem, NavFeatureCreateRequest, NavFeatureUpdateRequest } from '~/types/nav'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { listNavFeatures, createNavFeature, updateNavFeature, deleteNavFeature } = useNavSettingsApi()
const { showSuccess, showError } = useNotification()
const { t } = useI18n()

const KEY_PATTERN = '^[a-z0-9-]+$'

const features = ref<NavFeatureAdminItem[]>([])
const loading = ref(false)

// 新規追加ダイアログ
const showCreateDialog = ref(false)
const createForm = ref<NavFeatureCreateRequest>({
  key: '',
  labelKey: '',
  icon: 'pi pi-circle',
  path: '/',
  fixed: false,
  enabled: true,
  subscriptionRequired: false,
  sortOrder: 50,
  mobileVisible: true,
})

// 編集ダイアログ
const showEditDialog = ref(false)
const editingKey = ref('')
const editForm = ref<NavFeatureUpdateRequest>({
  labelKey: '',
  icon: '',
  path: '',
  fixed: false,
  enabled: true,
  subscriptionRequired: false,
  sortOrder: 0,
  mobileVisible: true,
})

async function load() {
  loading.value = true
  try {
    features.value = await listNavFeatures()
  } catch {
    showError(t('admin_system.nav_features.load_failed'))
  } finally {
    loading.value = false
  }
}

async function toggleEnabled(item: NavFeatureAdminItem) {
  try {
    await updateNavFeature(item.key, {
      labelKey: item.labelKey,
      icon: item.icon,
      path: item.path,
      fixed: item.fixed,
      enabled: !item.enabled,
      subscriptionRequired: item.subscriptionRequired,
      sortOrder: item.sortOrder,
      mobileVisible: item.mobileVisible,
    })
    await load()
    showSuccess(t(item.enabled ? 'admin_system.nav_features.disabled_done' : 'admin_system.nav_features.enabled_done'))
  } catch {
    showError(t('admin_system.nav_features.update_failed'))
  }
}

function openEdit(item: NavFeatureAdminItem) {
  editingKey.value = item.key
  editForm.value = {
    labelKey: item.labelKey,
    icon: item.icon,
    path: item.path,
    fixed: item.fixed,
    enabled: item.enabled,
    subscriptionRequired: item.subscriptionRequired,
    sortOrder: item.sortOrder,
    mobileVisible: item.mobileVisible,
  }
  showEditDialog.value = true
}

async function submitEdit() {
  try {
    await updateNavFeature(editingKey.value, editForm.value)
    showEditDialog.value = false
    await load()
    showSuccess(t('admin_system.nav_features.updated'))
  } catch {
    showError(t('admin_system.nav_features.update_failed'))
  }
}

async function submitCreate() {
  try {
    await createNavFeature(createForm.value)
    showCreateDialog.value = false
    createForm.value = {
      key: '',
      labelKey: '',
      icon: 'pi pi-circle',
      path: '/',
      fixed: false,
      enabled: true,
      subscriptionRequired: false,
      sortOrder: 50,
      mobileVisible: true,
    }
    await load()
    showSuccess(t('admin_system.nav_features.added'))
  } catch {
    showError(t('admin_system.nav_features.add_failed'))
  }
}

async function remove(item: NavFeatureAdminItem) {
  if (!confirm(t('admin_system.nav_features.delete_confirm', { key: item.key }))) return
  try {
    await deleteNavFeature(item.key)
    await load()
    showSuccess(t('admin_system.nav_features.deleted'))
  } catch {
    showError(t('admin_system.nav_features.delete_failed'))
  }
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-4xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_system.nav_features.title')" />
      <Button :label="$t('admin_system.nav_features.add_item')" icon="pi pi-plus" size="small" @click="showCreateDialog = true" />
    </div>

    <PageLoading v-if="loading" size="40px" />
    <div v-else>
      <DataTable :value="features" striped-rows class="text-sm">
        <Column field="key" :header="$t('admin_system.nav_features.key')" />
        <Column field="labelKey" :header="$t('admin_system.nav_features.label_key')" />
        <Column field="icon" :header="$t('admin_system.nav_features.icon')">
          <template #body="{ data }">
            <i :class="data.icon" />
          </template>
        </Column>
        <Column field="path" :header="$t('admin_system.nav_features.path')" />
        <Column field="sortOrder" :header="$t('admin_system.nav_features.order')" />
        <Column :header="$t('admin_system.nav_features.fixed')">
          <template #body="{ data }">
            <i v-if="data.fixed" class="pi pi-lock text-surface-400" />
          </template>
        </Column>
        <Column :header="$t('admin_system.nav_features.paid')">
          <template #body="{ data }">
            <Tag v-if="data.subscriptionRequired" :value="$t('admin_system.nav_features.paid')" severity="warn" rounded />
          </template>
        </Column>
        <Column :header="$t('admin_system.nav_features.enabled')">
          <template #body="{ data }">
            <ToggleSwitch :model-value="data.enabled" @update:model-value="() => toggleEnabled(data)" />
          </template>
        </Column>
        <Column :header="$t('label.actions')">
          <template #body="{ data }">
            <div class="flex gap-1">
              <Button icon="pi pi-pencil" text rounded size="small" @click="openEdit(data)" />
              <Button
                icon="pi pi-trash"
                text
                rounded
                size="small"
                severity="danger"
                :disabled="data.fixed"
                @click="remove(data)"
              />
            </div>
          </template>
        </Column>
      </DataTable>
    </div>

    <!-- 新規追加ダイアログ -->
    <Dialog v-model:visible="showCreateDialog" :header="$t('admin_system.nav_features.dialog_create')" :style="{ width: '480px' }" modal>
      <div class="flex flex-col gap-3">
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.key_with_pattern', { pattern: KEY_PATTERN }) }}</label>
          <InputText v-model="createForm.key" class="w-full" :placeholder="$t('admin_system.nav_features.example', { value: 'reservation-management' })" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.label_key') }}</label>
          <InputText v-model="createForm.labelKey" class="w-full" :placeholder="$t('admin_system.nav_features.example', { value: 'nav.reservationManagement' })" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.icon') }}</label>
          <InputText v-model="createForm.icon" class="w-full" :placeholder="$t('admin_system.nav_features.example', { value: 'pi pi-bookmark' })" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.path') }}</label>
          <InputText v-model="createForm.path" class="w-full" :placeholder="$t('admin_system.nav_features.example', { value: '/reservations' })" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.sort_order') }}</label>
          <InputNumber v-model="createForm.sortOrder" class="w-full" :min="0" :max="9999" />
        </div>
        <div class="flex flex-wrap gap-4">
          <div class="flex items-center gap-2">
            <ToggleSwitch v-model="createForm.enabled" />
            <span class="text-sm">{{ $t('admin_system.nav_features.enabled') }}</span>
          </div>
          <div class="flex items-center gap-2">
            <ToggleSwitch v-model="createForm.subscriptionRequired" />
            <span class="text-sm">{{ $t('admin_system.nav_features.paid_required') }}</span>
          </div>
          <div class="flex items-center gap-2">
            <ToggleSwitch v-model="createForm.mobileVisible" />
            <span class="text-sm">{{ $t('admin_system.nav_features.mobile_visible') }}</span>
          </div>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showCreateDialog = false" />
        <Button :label="$t('admin_system.nav_features.add')" icon="pi pi-check" @click="submitCreate" />
      </template>
    </Dialog>

    <!-- 編集ダイアログ -->
    <Dialog v-model:visible="showEditDialog" :header="$t('admin_system.nav_features.dialog_edit', { key: editingKey })" :style="{ width: '480px' }" modal>
      <div class="flex flex-col gap-3">
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.label_key') }}</label>
          <InputText v-model="editForm.labelKey" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.icon') }}</label>
          <InputText v-model="editForm.icon" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.path') }}</label>
          <InputText v-model="editForm.path" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ $t('admin_system.nav_features.sort_order') }}</label>
          <InputNumber v-model="editForm.sortOrder" class="w-full" :min="0" :max="9999" />
        </div>
        <div class="flex flex-wrap gap-4">
          <div class="flex items-center gap-2">
            <ToggleSwitch v-model="editForm.enabled" />
            <span class="text-sm">{{ $t('admin_system.nav_features.enabled') }}</span>
          </div>
          <div class="flex items-center gap-2">
            <ToggleSwitch v-model="editForm.subscriptionRequired" />
            <span class="text-sm">{{ $t('admin_system.nav_features.paid_required') }}</span>
          </div>
          <div class="flex items-center gap-2">
            <ToggleSwitch v-model="editForm.mobileVisible" />
            <span class="text-sm">{{ $t('admin_system.nav_features.mobile_visible') }}</span>
          </div>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showEditDialog = false" />
        <Button :label="$t('button.update')" icon="pi pi-check" @click="submitEdit" />
      </template>
    </Dialog>
  </div>
</template>
