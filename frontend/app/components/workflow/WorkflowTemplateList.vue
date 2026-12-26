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
const { handleApiError } = useErrorHandler()
const { formatDate } = useDatetime()

const templates = ref<WorkflowTemplateResponse[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const page = ref(0)
const rows = ref(20)

// 作成・編集は同じダイアログ（editTemplate が null なら作成）
const showDialog = ref(false)
const editTemplate = ref<WorkflowTemplateResponse | null>(null)
const loadError = ref<unknown>(null)

async function loadTemplates() {
  loading.value = true
  loadError.value = null
  try {
    const res = await workflowApi.listTemplates(props.scopeType, props.scopeId, {
      page: page.value,
      size: rows.value,
    })
    templates.value = res.data
    totalRecords.value = res.meta.total
  } catch (error) {
    loadError.value = error
    handleApiError(error, 'ワークフローテンプレート一覧の取得')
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
  } catch (error) {
    handleApiError(error, 'ワークフローテンプレートの削除', t('workflow.common.delete_failed'))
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
  } catch (error) {
    handleApiError(error, 'ワークフローテンプレートの有効・無効', t('workflow.template.operation_failed'))
  }
}

function openEdit(template: WorkflowTemplateResponse) {
  editTemplate.value = template
  showDialog.value = true
}

function openCreate() {
  editTemplate.value = null
  showDialog.value = true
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
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <h2 class="text-lg font-bold">{{ $t('workflow.template.heading') }}</h2>
      <Button v-if="canEdit" :label="$t('workflow.template.create_title')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <DashboardErrorState v-if="loadError" :error="loadError" show-retry @retry="loadTemplates" />
    <DataTable
      v-else
      :value="templates"
      :loading="loading"
      lazy
      paginator
      :rows="rows"
      :total-records="totalRecords"
      :rows-per-page-options="[10, 20, 50]"
      data-key="id"
      row-hover
      :pt="{ thead: { class: 'whitespace-nowrap' } }"
      @page="onPage"
    >
      <Column :header="$t('workflow.template.name')" field="name" style="min-width: 200px">
        <template #body="{ data }">
          <div class="min-w-48 [overflow-wrap:anywhere]">{{ data.name }}</div>
        </template>
      </Column>
      <Column :header="$t('workflow.template.description')" field="description" style="min-width: 200px">
        <template #body="{ data }">
          <div class="min-w-48 [overflow-wrap:anywhere]">{{ data.description || '—' }}</div>
        </template>
      </Column>
      <Column :header="$t('workflow.template.active')" style="width: 80px">
        <template #body="{ data }">
          <Tag
            :value="data.isActive ? $t('workflow.template.active') : $t('workflow.template.inactive')"
            :severity="data.isActive ? 'success' : 'secondary'"
            class="whitespace-nowrap"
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
            <Button icon="pi pi-pencil" text rounded size="small" :aria-label="$t('workflow.template.edit_action')" @click="openEdit(data)" />
            <Button
              :icon="data.isActive ? 'pi pi-pause' : 'pi pi-play'"
              text
              rounded
              size="small"
              :severity="data.isActive ? 'warn' : 'success'"
              :aria-label="$t(data.isActive ? 'workflow.template.deactivate_action' : 'workflow.template.activate_action')"
              @click="onToggleActive(data)"
            />
            <Button
              icon="pi pi-trash"
              text
              rounded
              size="small"
              severity="danger"
              :aria-label="$t('workflow.template.delete_action')"
              @click="onDelete(data.id)"
            />
          </div>
        </template>
      </Column>
      <template #empty>
        <DashboardEmptyState icon="pi pi-sitemap" :message="$t('workflow.template.empty')" />
      </template>
    </DataTable>

    <WorkflowTemplateDialog
      v-if="canEdit"
      v-model:visible="showDialog"
      :scope-type="scopeType"
      :scope-id="scopeId"
      :template="editTemplate"
      @saved="loadTemplates"
      @conflict="loadTemplates"
    />
  </div>
</template>
