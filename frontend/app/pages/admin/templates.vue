<script setup lang="ts">
import type { SystemTemplateResponse, CreateTemplateRequest } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()

const items = ref<SystemTemplateResponse[]>([])
const loading = ref(true)
const showDialog = ref(false)
const form = ref<CreateTemplateRequest>({ name: '', templateJson: '' })

async function load() {
  loading.value = true
  try {
    // Templates don't have a GET list in system-admin, they come from modules or other scope
    // Using available endpoints
    items.value = []
  } catch {
    showError(t('admin_catalog.templates.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  form.value = { name: '', templateJson: '{}' }
  showDialog.value = true
}

async function save() {
  try {
    await systemAdminApi.createTemplate(form.value)
    success(t('admin_catalog.templates.created'))
    showDialog.value = false
    await load()
  } catch {
    showError(t('admin_catalog.templates.save_failed'))
  }
}

async function remove(id: number) {
  try {
    await systemAdminApi.deleteTemplate(id)
    success(t('admin_catalog.templates.deleted'))
    await load()
  } catch {
    showError(t('admin_catalog.templates.delete_failed'))
  }
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_catalog.templates.title')" />
      <Button :label="$t('admin_catalog.templates.create_new')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PageLoading v-if="loading" />

    <DataTable v-else :value="items" striped-rows data-key="id">
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_catalog.templates.empty') }}</div>
      </template>
      <Column field="name" :header="$t('admin_catalog.templates.name')" />
      <Column field="titleTemplate" :header="$t('admin_catalog.templates.column_title_template')" />
      <Column field="scope" :header="$t('admin_catalog.templates.column_scope')" style="width: 100px" />
      <Column :header="$t('admin_catalog.templates.column_duration')" style="width: 120px">
        <template #body="{ data }"> {{ $t('admin_catalog.templates.duration_minutes', { minutes: data.defaultDurationMinutes }) }} </template>
      </Column>
      <Column field="sortOrder" :header="$t('admin_catalog.templates.column_sort_order')" style="width: 80px" />
      <Column :header="$t('admin_catalog.templates.column_fields')" style="width: 100px">
        <template #body="{ data }">
          <Badge :value="String(data.customFieldValues?.length ?? 0)" severity="info" />
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 120px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              icon="pi pi-trash"
              size="small"
              severity="danger"
              text
              @click="remove(data.id)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <Dialog
      v-model:visible="showDialog"
      :header="$t('admin_catalog.templates.dialog_title')"
      :style="{ width: '600px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.templates.name') }}</label>
          <InputText v-model="form.name" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.templates.template_json') }}</label>
          <Textarea v-model="form.templateJson" rows="10" class="w-full font-mono text-sm" />
        </div>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" @click="showDialog = false" />
          <Button :label="$t('button.create')" @click="save" />
        </div>
      </template>
    </Dialog>
  </div>
</template>
