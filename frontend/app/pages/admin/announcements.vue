<script setup lang="ts">
import type { AnnouncementResponse, CreateAnnouncementRequest } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()
const { formatDateTime } = useDatetime()

const items = ref<AnnouncementResponse[]>([])
const loading = ref(true)
const totalRecords = ref(0)
const page = ref(0)
const showDialog = ref(false)
const editingItem = ref<AnnouncementResponse | null>(null)
const form = ref<CreateAnnouncementRequest>({ title: '', body: '' })

async function load() {
  loading.value = true
  try {
    const res = await systemAdminApi.getAnnouncements({ page: page.value, size: 20 })
    items.value = res.data
    totalRecords.value = res.meta?.total ?? res.data.length
  } catch {
    showError(t('admin_support.announcements.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  form.value = { title: '', body: '', priority: 'NORMAL', targetScope: 'ALL', isPinned: false }
  showDialog.value = true
}

function openEdit(item: AnnouncementResponse) {
  editingItem.value = item
  form.value = {
    title: item.title,
    body: item.body,
    priority: item.priority,
    targetScope: item.targetScope,
    isPinned: item.isPinned,
    expiresAt: item.expiresAt ?? undefined,
  }
  showDialog.value = true
}

async function save() {
  try {
    if (editingItem.value) {
      await systemAdminApi.updateAnnouncement(editingItem.value.id, form.value)
      success(t('admin_support.announcements.updated'))
    } else {
      await systemAdminApi.createAnnouncement(form.value)
      success(t('admin_support.announcements.created'))
    }
    showDialog.value = false
    await load()
  } catch {
    showError(t('admin_support.announcements.save_failed'))
  }
}

async function publish(id: number) {
  try {
    await systemAdminApi.publishAnnouncement(id)
    success(t('admin_support.announcements.published'))
    await load()
  } catch {
    showError(t('admin_support.announcements.publish_failed'))
  }
}

async function remove(id: number) {
  try {
    await systemAdminApi.deleteAnnouncement(id)
    success(t('admin_support.announcements.deleted'))
    await load()
  } catch {
    showError(t('admin_support.announcements.delete_failed'))
  }
}

function onPage(event: { page: number }) {
  page.value = event.page
  load()
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_support.announcements.title')" />
      <Button :label="$t('admin_support.announcements.create_new')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <DataTable
      :value="items"
      :loading="loading"
      :lazy="true"
      :paginator="true"
      :rows="20"
      :total-records="totalRecords"
      :first="page * 20"
      data-key="id"
      striped-rows
      @page="onPage"
    >
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_support.announcements.empty') }}</div>
      </template>
      <Column field="title" :header="$t('admin_support.announcements.field_title')" />
      <Column :header="$t('admin_support.announcements.field_priority')" style="width: 100px">
        <template #body="{ data }">
          <Tag
            :value="data.priority"
            :severity="
              data.priority === 'HIGH' ? 'danger' : data.priority === 'LOW' ? 'secondary' : 'info'
            "
          />
        </template>
      </Column>
      <Column field="targetScope" :header="$t('admin_support.announcements.field_target')" style="width: 100px" />
      <Column :header="$t('admin_support.announcements.field_pinned')" style="width: 80px">
        <template #body="{ data }">
          <i
            :class="data.isPinned ? 'pi pi-check text-green-500' : 'pi pi-minus text-surface-300'"
          />
        </template>
      </Column>
      <Column :header="$t('admin_support.announcements.column_published_at')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">{{
            data.publishedAt ? formatDateTime(data.publishedAt) : $t('admin_support.announcements.unpublished')
          }}</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 220px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              v-if="!data.publishedAt"
              :label="$t('admin_support.announcements.publish')"
              size="small"
              severity="success"
              @click="publish(data.id)"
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
      :header="editingItem ? $t('admin_support.announcements.dialog_edit_title') : $t('admin_support.announcements.dialog_create_title')"
      :style="{ width: '600px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_support.announcements.field_title') }}</label>
          <InputText v-model="form.title" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_support.announcements.field_body') }}</label>
          <Textarea v-model="form.body" rows="5" class="w-full" />
        </div>
        <div class="grid grid-cols-2 gap-4">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_support.announcements.field_priority') }}</label>
            <Select
              v-model="form.priority"
              :options="[
                { label: $t('admin_support.announcements.priority_low'), value: 'LOW' },
                { label: $t('admin_support.announcements.priority_normal'), value: 'NORMAL' },
                { label: $t('admin_support.announcements.priority_high'), value: 'HIGH' },
              ]"
              option-label="label"
              option-value="value"
              class="w-full"
            />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_support.announcements.field_target') }}</label>
            <Select
              v-model="form.targetScope"
              :options="[
                { label: $t('admin_support.announcements.target_all'), value: 'ALL' },
                { label: $t('admin_support.announcements.target_admin'), value: 'ADMIN' },
              ]"
              option-label="label"
              option-value="value"
              class="w-full"
            />
          </div>
        </div>
        <div class="flex items-center gap-2">
          <Checkbox v-model="form.isPinned" :binary="true" input-id="isPinned" />
          <label for="isPinned" class="text-sm">{{ $t('admin_support.announcements.field_pinned') }}</label>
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
