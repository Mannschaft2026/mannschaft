<script setup lang="ts">
import type { WorkflowTemplateResponse } from '~/types/workflow'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  canEdit: boolean
}>()

const { t } = useI18n()
const workflowApi = useWorkflowApi()
const notification = useNotification()
const { formatDate } = useDatetime()

const templates = ref<WorkflowTemplateResponse[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const page = ref(0)
const rows = ref(20)

// 作成ダイアログ
const showCreateDialog = ref(false)
const editTemplate = ref<WorkflowTemplateResponse | null>(null)
const showEditDialog = ref(false)
const submitting = ref(false)

const form = ref({
  name: '',
  description: '',
  isSealRequired: false,
})

async function loadTemplates() {
  loading.value = true
  try {
    const res = await workflowApi.listTemplates(props.scopeType, props.scopeId, {
      page: page.value,
      size: rows.value,
    })
    templates.value = res.data
    totalRecords.value = res.meta.total
  } catch {
    templates.value = []
  } finally {
    loading.value = false
  }
}

async function onDelete(templateId: number) {
  if (!confirm(t('workflow.template.delete_confirm'))) return
  try {
    await workflowApi.deleteTemplate(props.scopeType, props.scopeId, templateId)
    notification.success(t('workflow.template.deleted'))
    await loadTemplates()
  } catch {
    notification.error(t('workflow.common.delete_failed'))
  }
}

async function onToggleActive(template: WorkflowTemplateResponse) {
  try {
    if (template.isActive) {
      await workflowApi.deactivateTemplate(props.scopeType, props.scopeId, template.id)
      notification.success(t('workflow.template.deactivated'))
    } else {
      await workflowApi.activateTemplate(props.scopeType, props.scopeId, template.id)
      notification.success(t('workflow.template.activated'))
    }
    await loadTemplates()
  } catch {
    notification.error(t('workflow.template.operation_failed'))
  }
}

function openEdit(template: WorkflowTemplateResponse) {
  editTemplate.value = template
  form.value = {
    name: template.name,
    description: template.description ?? '',
    isSealRequired: template.isSealRequired,
  }
  showEditDialog.value = true
}

function openCreate() {
  form.value = { name: '', description: '', isSealRequired: false }
  showCreateDialog.value = true
}

async function submitCreate() {
  if (!form.value.name.trim()) return
  submitting.value = true
  try {
    await workflowApi.createTemplate(props.scopeType, props.scopeId, {
      name: form.value.name.trim(),
      description: form.value.description.trim() || undefined,
      isSealRequired: form.value.isSealRequired,
    })
    notification.success(t('workflow.template.created'))
    showCreateDialog.value = false
    await loadTemplates()
  } catch {
    notification.error(t('workflow.template.create_failed'))
  } finally {
    submitting.value = false
  }
}

async function submitEdit() {
  if (!editTemplate.value || !form.value.name.trim()) return
  submitting.value = true
  try {
    await workflowApi.updateTemplate(props.scopeType, props.scopeId, editTemplate.value.id, {
      name: form.value.name.trim(),
      description: form.value.description.trim() || undefined,
      isSealRequired: form.value.isSealRequired,
      version: editTemplate.value.version,
    })
    notification.success(t('workflow.template.updated'))
    showEditDialog.value = false
    await loadTemplates()
  } catch {
    notification.error(t('workflow.template.update_failed'))
  } finally {
    submitting.value = false
  }
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  loadTemplates()
}

function formatTemplateDate(dateStr: string): string {
  return formatDate(dateStr)
}

onMounted(loadTemplates)

defineExpose({ refresh: loadTemplates })
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between">
      <h2 class="text-lg font-bold">{{ $t('workflow.template.heading') }}</h2>
      <Button v-if="canEdit" :label="$t('workflow.template.create_title')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <DataTable
      :value="templates"
      :loading="loading"
      lazy
      paginator
      :rows="rows"
      :total-records="totalRecords"
      :rows-per-page-options="[10, 20, 50]"
      data-key="id"
      row-hover
      @page="onPage"
    >
      <Column :header="$t('workflow.template.name')" field="name" style="min-width: 200px" />
      <Column :header="$t('workflow.template.description')" field="description" style="min-width: 200px">
        <template #body="{ data }">
          {{ data.description || '—' }}
        </template>
      </Column>
      <Column :header="$t('workflow.template.active')" style="width: 80px">
        <template #body="{ data }">
          <Tag
            :value="data.isActive ? $t('workflow.template.active') : $t('workflow.template.inactive')"
            :severity="data.isActive ? 'success' : 'secondary'"
          />
        </template>
      </Column>
      <Column :header="$t('workflow.template.seal')" style="width: 80px">
        <template #body="{ data }">
          <i
            :class="
              data.isSealRequired ? 'pi pi-check text-green-500' : 'pi pi-minus text-surface-400'
            "
          />
        </template>
      </Column>
      <Column :header="$t('workflow.list.created_at')" style="width: 120px">
        <template #body="{ data }">
          {{ formatTemplateDate(data.createdAt) }}
        </template>
      </Column>
      <Column v-if="canEdit" :header="$t('label.actions')" style="width: 160px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button icon="pi pi-pencil" text rounded size="small" @click="openEdit(data)" />
            <Button
              :icon="data.isActive ? 'pi pi-pause' : 'pi pi-play'"
              text
              rounded
              size="small"
              :severity="data.isActive ? 'warn' : 'success'"
              @click="onToggleActive(data)"
            />
            <Button
              icon="pi pi-trash"
              text
              rounded
              size="small"
              severity="danger"
              @click="onDelete(data.id)"
            />
          </div>
        </template>
      </Column>
      <template #empty>
        <DashboardEmptyState icon="pi pi-sitemap" :message="$t('workflow.template.empty')" />
      </template>
    </DataTable>

    <!-- 作成ダイアログ -->
    <Dialog
      v-model:visible="showCreateDialog"
      :header="$t('workflow.template.create_title')"
      :style="{ width: '500px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium"
            >{{ $t('workflow.template.name') }} <span class="text-red-500">*</span></label
          >
          <InputText v-model="form.name" class="w-full" :placeholder="$t('workflow.template.name')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('workflow.template.description') }}</label>
          <Textarea v-model="form.description" rows="3" class="w-full" :placeholder="$t('workflow.template.description_placeholder')" />
        </div>
        <div class="flex items-center gap-2">
          <Checkbox v-model="form.isSealRequired" :binary="true" input-id="sealReq" />
          <label for="sealReq" class="text-sm">{{ $t('workflow.template.seal_required') }}</label>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showCreateDialog = false" />
        <Button :label="$t('button.create')" icon="pi pi-check" :loading="submitting" @click="submitCreate" />
      </template>
    </Dialog>

    <!-- 編集ダイアログ -->
    <Dialog
      v-model:visible="showEditDialog"
      :header="$t('workflow.template.edit_title')"
      :style="{ width: '500px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium"
            >{{ $t('workflow.template.name') }} <span class="text-red-500">*</span></label
          >
          <InputText v-model="form.name" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('workflow.template.description') }}</label>
          <Textarea v-model="form.description" rows="3" class="w-full" />
        </div>
        <div class="flex items-center gap-2">
          <Checkbox v-model="form.isSealRequired" :binary="true" input-id="sealReqEdit" />
          <label for="sealReqEdit" class="text-sm">{{ $t('workflow.template.seal_required') }}</label>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showEditDialog = false" />
        <Button :label="$t('button.update')" icon="pi pi-check" :loading="submitting" @click="submitEdit" />
      </template>
    </Dialog>
  </div>
</template>
