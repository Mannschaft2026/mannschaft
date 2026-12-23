<script setup lang="ts">
import type {
  MaintenanceScheduleResponse,
  CreateMaintenanceScheduleRequest,
  MaintenanceMode,
} from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()
const { formatDateTime } = useDatetime()

const MAINTENANCE_MODES: MaintenanceMode[] = ['READ_ONLY', 'MAINTENANCE']

const items = ref<MaintenanceScheduleResponse[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingItem = ref<MaintenanceScheduleResponse | null>(null)
const form = ref<CreateMaintenanceScheduleRequest>({
  title: '',
  message: '',
  mode: 'READ_ONLY',
  startsAt: '',
  endsAt: '',
})

async function load() {
  loading.value = true
  try {
    const res = await systemAdminApi.getMaintenanceSchedules()
    items.value = res.data
  } catch {
    showError(t('admin_platform.maintenance.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  form.value = { title: '', message: '', mode: 'READ_ONLY', startsAt: '', endsAt: '' }
  showDialog.value = true
}

function openEdit(item: MaintenanceScheduleResponse) {
  editingItem.value = item
  form.value = {
    title: item.title,
    message: item.message,
    mode: item.mode,
    startsAt: item.startsAt,
    endsAt: item.endsAt,
  }
  showDialog.value = true
}

async function save() {
  try {
    if (editingItem.value) {
      await systemAdminApi.updateMaintenanceSchedule(editingItem.value.id, form.value)
      success(t('admin_platform.maintenance.updated'))
    } else {
      await systemAdminApi.createMaintenanceSchedule(form.value)
      success(t('admin_platform.maintenance.created'))
    }
    showDialog.value = false
    await load()
  } catch {
    showError(t('admin_platform.maintenance.save_failed'))
  }
}

async function activate(id: number) {
  try {
    await systemAdminApi.activateMaintenanceSchedule(id)
    success(t('admin_platform.maintenance.started'))
    await load()
  } catch {
    showError(t('admin_platform.maintenance.start_failed'))
  }
}

async function complete(id: number) {
  try {
    await systemAdminApi.completeMaintenanceSchedule(id)
    success(t('admin_platform.maintenance.completed'))
    await load()
  } catch {
    showError(t('admin_platform.maintenance.complete_failed'))
  }
}

async function remove(id: number) {
  try {
    await systemAdminApi.deleteMaintenanceSchedule(id)
    success(t('admin_platform.maintenance.deleted'))
    await load()
  } catch {
    showError(t('admin_platform.maintenance.delete_failed'))
  }
}

function statusSeverity(status: string) {
  switch (status) {
    case 'SCHEDULED':
      return 'info'
    case 'ACTIVE':
      return 'warn'
    case 'COMPLETED':
      return 'success'
    case 'CANCELLED':
      return 'secondary'
    default:
      return 'secondary'
  }
}

function modeLabel(mode: string) {
  switch (mode) {
    case 'READ_ONLY':
      return t('admin_platform.maintenance.mode_read_only')
    case 'MAINTENANCE':
      return t('admin_platform.maintenance.mode_maintenance')
    default:
      return mode
  }
}

const modeOptions = computed(() =>
  MAINTENANCE_MODES.map((mode) => ({ label: modeLabel(mode), value: mode })),
)

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_platform.maintenance.title')" />
      <Button :label="$t('admin_platform.maintenance.create_new')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PageLoading v-if="loading" />

    <DataTable v-else :value="items" striped-rows data-key="id">
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_platform.maintenance.empty') }}</div>
      </template>
      <Column field="title" :header="$t('admin_platform.maintenance.field_title')" />
      <Column field="mode" :header="$t('admin_platform.maintenance.field_mode')" style="width: 170px">
        <template #body="{ data }">
          <span class="whitespace-nowrap">{{ modeLabel(data.mode) }}</span>
        </template>
      </Column>
      <Column :header="$t('label.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag :value="data.status" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column :header="$t('admin_platform.maintenance.field_starts_at')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDateTime(data.startsAt) }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_platform.maintenance.field_ends_at')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDateTime(data.endsAt) }}</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 280px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              v-if="data.status === 'SCHEDULED'"
              :label="$t('admin_platform.maintenance.start')"
              size="small"
              severity="warn"
              @click="activate(data.id)"
            />
            <Button
              v-if="data.status === 'ACTIVE'"
              :label="$t('admin_platform.maintenance.complete')"
              size="small"
              severity="success"
              @click="complete(data.id)"
            />
            <Button
              icon="pi pi-pencil"
              size="small"
              severity="secondary"
              text
              @click="openEdit(data)"
            />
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
      :header="editingItem ? $t('admin_platform.maintenance.dialog_edit_title') : $t('admin_platform.maintenance.dialog_create_title')"
      :style="{ width: '600px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_title') }}</label>
          <InputText v-model="form.title" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_message') }}</label>
          <Textarea v-model="form.message" rows="3" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_mode') }}</label>
          <Select
            v-model="form.mode"
            :options="modeOptions"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>
        <div class="grid grid-cols-2 gap-4">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_starts_at') }}</label>
            <InputText v-model="form.startsAt" type="datetime-local" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_ends_at') }}</label>
            <InputText v-model="form.endsAt" type="datetime-local" class="w-full" />
          </div>
        </div>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" @click="showDialog = false" />
          <Button :label="editingItem ? $t('button.update') : $t('button.create')" @click="save" />
        </div>
      </template>
    </Dialog>
  </div>
</template>
