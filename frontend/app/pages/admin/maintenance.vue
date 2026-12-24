<script setup lang="ts">
import {
  MAINTENANCE_MODES,
  type MaintenanceMode,
  type MaintenanceScheduleResponse,
} from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t, te } = useI18n()
const systemAdminApi = useSystemAdminApi()
const confirm = useConfirm()
const { success } = useNotification()
const { handleApiError } = useErrorHandler()
const { formatDateTime, toLocalInputValue, buildOffsetDateTimeFromLocalInput } = useDatetime()

const emptyForm = () => ({
  title: '',
  message: '',
  mode: 'MAINTENANCE' as MaintenanceMode,
  startsAt: '',
  endsAt: '',
})

const items = ref<MaintenanceScheduleResponse[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingItem = ref<MaintenanceScheduleResponse | null>(null)
const form = ref(emptyForm())
const saving = ref(false)
// 欄のエラーは、一度送ろうとしてから出す
const submitted = ref(false)

const modeOptions = computed(() => MAINTENANCE_MODES.map((value) => ({ label: modeLabel(value), value })))

// BE が知らない値を返したときは生の値を出す
function modeLabel(mode: string) {
  const key = `admin_platform.maintenance.mode_${mode.toLowerCase()}`
  return te(key) ? t(key) : mode
}

function statusLabel(status: string) {
  const key = `admin_platform.maintenance.status_${status.toLowerCase()}`
  return te(key) ? t(key) : status
}

/** 欄の日時を送る形にする。空なら ''、夏時間の開始で存在しない時刻なら null。 */
function toInstant(value: string, original?: string): string | null {
  if (!value) return ''
  // 直していない日時は元の値を返す（秒と、夏時間終了で重複する時刻のどちら側かは欄の値から戻せない）
  if (original && value === toLocalInputValue(original)) return original
  return buildOffsetDateTimeFromLocalInput(value)
}

const startsAt = computed(() => toInstant(form.value.startsAt, editingItem.value?.startsAt))
const endsAt = computed(() => toInstant(form.value.endsAt, editingItem.value?.endsAt))

const errors = computed(() => {
  const required = (field: string) =>
    t('admin_platform.maintenance.error_required', { field: t(`admin_platform.maintenance.${field}`) })
  const nonexistent = t('admin_platform.maintenance.error_nonexistent_time')
  const found: { title?: string; startsAt?: string; endsAt?: string } = {}
  if (!form.value.title.trim()) found.title = required('field_title')
  if (startsAt.value === null) found.startsAt = nonexistent
  else if (!startsAt.value) found.startsAt = required('field_starts_at')
  if (endsAt.value === null) found.endsAt = nonexistent
  else if (!endsAt.value) found.endsAt = required('field_ends_at')
  else if (startsAt.value && Date.parse(startsAt.value) >= Date.parse(endsAt.value)) {
    found.endsAt = t('admin_platform.maintenance.error_period')
  }
  return found
})
const shownErrors = computed(() => (submitted.value ? errors.value : {}))

async function load() {
  loading.value = true
  try {
    const res = await systemAdminApi.getMaintenanceSchedules()
    items.value = res.data
  } catch (e) {
    handleApiError(e, 'admin-maintenance-load', t('admin_platform.maintenance.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  form.value = emptyForm()
  submitted.value = false
  showDialog.value = true
}

function openEdit(item: MaintenanceScheduleResponse) {
  editingItem.value = item
  form.value = {
    title: item.title,
    message: item.message,
    mode: item.mode,
    startsAt: toLocalInputValue(item.startsAt),
    endsAt: toLocalInputValue(item.endsAt),
  }
  submitted.value = false
  showDialog.value = true
}

async function save() {
  if (saving.value) return
  submitted.value = true
  if (Object.keys(errors.value).length > 0 || !startsAt.value || !endsAt.value) return
  const body = { ...form.value, startsAt: startsAt.value, endsAt: endsAt.value }
  saving.value = true
  try {
    if (editingItem.value) {
      await systemAdminApi.updateMaintenanceSchedule(editingItem.value.id, body)
      success(t('admin_platform.maintenance.updated'))
    } else {
      await systemAdminApi.createMaintenanceSchedule(body)
      success(t('admin_platform.maintenance.created'))
    }
    showDialog.value = false
  } catch (e) {
    handleApiError(e, 'admin-maintenance-save', t('admin_platform.maintenance.save_failed'))
    return
  } finally {
    saving.value = false
  }
  await load()
}

async function activate(id: number) {
  try {
    await systemAdminApi.activateMaintenanceSchedule(id)
    success(t('admin_platform.maintenance.started'))
    await load()
  } catch (e) {
    handleApiError(e, 'admin-maintenance-activate', t('admin_platform.maintenance.start_failed'))
  }
}

async function complete(id: number) {
  try {
    await systemAdminApi.completeMaintenanceSchedule(id)
    success(t('admin_platform.maintenance.completed'))
    await load()
  } catch (e) {
    handleApiError(e, 'admin-maintenance-complete', t('admin_platform.maintenance.complete_failed'))
  }
}

function requestRemove(item: MaintenanceScheduleResponse) {
  confirm.require({
    header: t('dialog.confirm_title'),
    message: t('admin_platform.maintenance.delete_confirm', { title: item.title }),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t('button.delete'),
    rejectLabel: t('button.cancel'),
    acceptProps: { severity: 'danger' },
    rejectProps: { severity: 'secondary', outlined: true },
    accept: () => remove(item.id),
  })
}

async function remove(id: number) {
  try {
    await systemAdminApi.deleteMaintenanceSchedule(id)
    success(t('admin_platform.maintenance.deleted'))
    await load()
  } catch (e) {
    handleApiError(e, 'admin-maintenance-delete', t('admin_platform.maintenance.delete_failed'))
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
      <Column :header="$t('admin_platform.maintenance.field_mode')" style="width: 140px">
        <template #body="{ data }">{{ modeLabel(data.mode) }}</template>
      </Column>
      <Column :header="$t('label.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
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
              v-if="data.status === 'SCHEDULED'"
              icon="pi pi-pencil"
              :aria-label="$t('button.edit')"
              size="small"
              severity="secondary"
              text
              @click="openEdit(data)"
            />
            <Button
              v-if="data.status === 'SCHEDULED'"
              icon="pi pi-trash"
              :aria-label="$t('button.delete')"
              size="small"
              severity="danger"
              text
              @click="requestRemove(data)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <Dialog
      v-model:visible="showDialog"
      :header="editingItem ? $t('admin_platform.maintenance.dialog_edit_title') : $t('admin_platform.maintenance.dialog_create_title')"
      :style="{ width: '600px' }"
      :closable="!saving"
      :close-on-escape="!saving"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label for="maintenance-title" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_title') }}</label>
          <InputText
            id="maintenance-title"
            v-model="form.title"
            class="w-full"
            :invalid="!!shownErrors.title"
            :aria-describedby="shownErrors.title ? 'maintenance-title-error' : undefined"
          />
          <p v-if="shownErrors.title" id="maintenance-title-error" class="mt-1 text-xs text-red-600 dark:text-red-400">{{ shownErrors.title }}</p>
        </div>
        <div>
          <label for="maintenance-message" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_message') }}</label>
          <Textarea id="maintenance-message" v-model="form.message" rows="3" class="w-full" />
        </div>
        <div>
          <label id="maintenance-mode-label" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_mode') }}</label>
          <Select
            v-model="form.mode"
            :options="modeOptions"
            aria-labelledby="maintenance-mode-label"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>
        <div class="grid grid-cols-2 gap-4">
          <div>
            <label for="maintenance-starts-at" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_starts_at') }}</label>
            <InputText
              id="maintenance-starts-at"
              v-model="form.startsAt"
              type="datetime-local"
              class="w-full"
              :invalid="!!shownErrors.startsAt"
              :aria-describedby="shownErrors.startsAt ? 'maintenance-starts-at-error' : undefined"
            />
            <p v-if="shownErrors.startsAt" id="maintenance-starts-at-error" class="mt-1 text-xs text-red-600 dark:text-red-400">{{ shownErrors.startsAt }}</p>
          </div>
          <div>
            <label for="maintenance-ends-at" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_ends_at') }}</label>
            <InputText
              id="maintenance-ends-at"
              v-model="form.endsAt"
              type="datetime-local"
              class="w-full"
              :invalid="!!shownErrors.endsAt"
              :aria-describedby="shownErrors.endsAt ? 'maintenance-ends-at-error' : undefined"
            />
            <p v-if="shownErrors.endsAt" id="maintenance-ends-at-error" class="mt-1 text-xs text-red-600 dark:text-red-400">{{ shownErrors.endsAt }}</p>
          </div>
        </div>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" :disabled="saving" @click="showDialog = false" />
          <Button :label="editingItem ? $t('button.update') : $t('button.create')" :loading="saving" @click="save" />
        </div>
      </template>
    </Dialog>
  </div>
</template>
