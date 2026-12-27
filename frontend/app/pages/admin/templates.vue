<script setup lang="ts">
import type { ModuleResponse, SystemTemplateResponse } from '~/types/system-admin'
import { getLoadErrorHttpStatus } from '~/utils/loadError'

definePageMeta({ middleware: ['auth', 'system-admin'] })

/** BE の CreateTemplateRequest の slug の形式・列幅と一致させる */
const SLUG_PATTERN = /^[a-z0-9-]+$/

const { t } = useI18n()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()

const items = ref<SystemTemplateResponse[]>([])
const modules = ref<ModuleResponse[]>([])
const loading = ref(true)
const loadError = ref<unknown>(null)
const saving = ref(false)
const showDialog = ref(false)
const editingId = ref<number | null>(null)
const deleteTarget = ref<SystemTemplateResponse | null>(null)
const form = ref(emptyForm())

function emptyForm() {
  return { name: '', slug: '', description: '', category: '', moduleIds: [] as number[] }
}

const canSave = computed(
  () =>
    form.value.name.trim() !== '' &&
    (editingId.value !== null || SLUG_PATTERN.test(form.value.slug)),
)

const slugInvalid = computed(
  () => editingId.value === null && form.value.slug !== '' && !SLUG_PATTERN.test(form.value.slug),
)

async function load() {
  loading.value = true
  loadError.value = null
  try {
    const [templateRes, moduleRes] = await Promise.all([
      systemAdminApi.getSystemTemplates(),
      systemAdminApi.getModules(),
    ])
    items.value = templateRes.data
    modules.value = moduleRes.data
  } catch (error) {
    loadError.value = error
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingId.value = null
  form.value = emptyForm()
  showDialog.value = true
}

function openEdit(template: SystemTemplateResponse) {
  editingId.value = template.id
  form.value = {
    name: template.name,
    slug: template.slug,
    description: template.description ?? '',
    category: template.category ?? '',
    moduleIds: template.modules.map((module) => module.id),
  }
  showDialog.value = true
}

async function save() {
  if (!canSave.value || saving.value) return
  saving.value = true
  const { slug, ...editable } = form.value
  try {
    if (editingId.value === null) {
      await systemAdminApi.createTemplate({ ...editable, slug })
      success(t('admin_catalog.templates.created'))
    } else {
      await systemAdminApi.updateTemplate(editingId.value, editable)
      success(t('admin_catalog.templates.updated'))
    }
    showDialog.value = false
    await load()
  } catch (error) {
    showError(
      // slug を送るのは作成だけ。編集の 409 は同時更新の競合で、slug の重複ではない
      editingId.value === null && getLoadErrorHttpStatus(error) === 409
        ? t('admin_catalog.templates.slug_duplicate')
        : t('admin_catalog.templates.save_failed'),
    )
  } finally {
    saving.value = false
  }
}

async function toggleActive(template: SystemTemplateResponse, isActive: boolean) {
  try {
    await systemAdminApi.updateTemplate(template.id, { isActive })
    success(
      t(isActive ? 'admin_catalog.templates.activated' : 'admin_catalog.templates.deactivated'),
    )
    await load()
  } catch {
    showError(t('admin_catalog.templates.status_change_failed'))
    // ToggleSwitch は内部状態を持つため、表を作り直して実際の状態に戻す
    await load()
  }
}

async function remove() {
  const target = deleteTarget.value
  if (!target) return
  deleteTarget.value = null
  try {
    await systemAdminApi.deleteTemplate(target.id)
    success(t('admin_catalog.templates.deleted'))
    await load()
  } catch {
    showError(t('admin_catalog.templates.delete_failed'))
    // 対象が他で消えた場合などに一覧を実際の状態へ合わせる
    await load()
  }
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('admin_catalog.templates.title')" />
      <Button
        :label="$t('admin_catalog.templates.create_new')"
        icon="pi pi-plus"
        :disabled="loading || loadError !== null"
        data-testid="template-create"
        @click="openCreate"
      />
    </div>

    <PageLoading v-if="loading" />

    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      testid="admin-templates-error-state"
      @retry="load"
    />

    <DataTable v-else :value="items" striped-rows data-key="id" table-style="min-width: 52rem">
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_catalog.templates.empty') }}</div>
      </template>
      <Column field="name" :header="$t('admin_catalog.templates.name')" style="min-width: 14rem" />
      <Column
        field="slug"
        :header="$t('admin_catalog.templates.slug')"
        body-class="break-all"
        style="min-width: 10rem"
      />
      <Column :header="$t('admin_catalog.templates.category')" style="min-width: 8rem">
        <template #body="{ data }">{{ data.category || '-' }}</template>
      </Column>
      <Column :header="$t('admin_catalog.templates.column_module_count')" style="width: 120px">
        <template #body="{ data }">{{ data.modules.length }}</template>
      </Column>
      <Column :header="$t('admin_catalog.templates.column_status')" style="width: 140px">
        <template #body="{ data }">
          <div class="flex items-center gap-2">
            <ToggleSwitch
              :model-value="data.isActive"
              :aria-label="`${$t('admin_catalog.templates.column_status')}: ${data.name}`"
              @update:model-value="(value: boolean) => toggleActive(data, value)"
            />
            <span class="text-xs text-surface-500">
              {{ data.isActive ? $t('admin_catalog.templates.status_active') : $t('admin_catalog.templates.status_inactive') }}
            </span>
          </div>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 120px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              icon="pi pi-pencil"
              size="small"
              severity="info"
              text
              :aria-label="$t('button.edit')"
              :data-testid="`template-edit-${data.id}`"
              @click="openEdit(data)"
            />
            <Button
              icon="pi pi-trash"
              size="small"
              severity="danger"
              text
              :aria-label="$t('button.delete')"
              :data-testid="`template-delete-${data.id}`"
              @click="deleteTarget = data"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <Dialog
      v-model:visible="showDialog"
      :header="
        editingId === null
          ? $t('admin_catalog.templates.dialog_create_title')
          : $t('admin_catalog.templates.dialog_edit_title')
      "
      :style="{ width: 'min(600px, 95vw)' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label for="template-name" class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.templates.name') }}
            <span class="text-red-500">({{ $t('label.required') }})</span>
          </label>
          <InputText
            id="template-name"
            v-model="form.name"
            maxlength="100"
            class="w-full"
            data-testid="template-name"
          />
        </div>
        <div>
          <label for="template-slug" class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.templates.slug') }}
            <span class="text-red-500">({{ $t('label.required') }})</span>
          </label>
          <InputText
            id="template-slug"
            v-model="form.slug"
            maxlength="50"
            :disabled="editingId !== null"
            :invalid="slugInvalid"
            class="w-full font-mono"
            data-testid="template-slug"
          />
          <p
            class="mt-1 text-xs"
            :class="slugInvalid ? 'text-red-500' : 'text-surface-500'"
            data-testid="template-slug-hint"
          >
            {{ $t('admin_catalog.templates.slug_hint') }}
          </p>
        </div>
        <div>
          <label for="template-description" class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.templates.description') }}
          </label>
          <Textarea
            id="template-description"
            v-model="form.description"
            rows="3"
            maxlength="500"
            class="w-full"
          />
        </div>
        <div>
          <label for="template-category" class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.templates.category') }}
          </label>
          <InputText id="template-category" v-model="form.category" maxlength="50" class="w-full" />
        </div>
        <div>
          <label for="template-modules" class="mb-1 block text-sm font-medium">
            {{ $t('admin_catalog.templates.modules') }}
          </label>
          <MultiSelect
            v-model="form.moduleIds"
            input-id="template-modules"
            :options="modules"
            option-label="name"
            option-value="id"
            :placeholder="$t('admin_catalog.templates.modules_placeholder')"
            display="chip"
            filter
            class="w-full [&_.p-multiselect-label]:flex-wrap"
          />
        </div>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" @click="showDialog = false" />
          <Button
            :label="editingId === null ? $t('button.create') : $t('button.update')"
            :disabled="!canSave"
            :loading="saving"
            data-testid="template-submit"
            @click="save"
          />
        </div>
      </template>
    </Dialog>

    <Dialog
      :visible="deleteTarget !== null"
      :header="$t('admin_catalog.templates.delete_title')"
      :style="{ width: 'min(420px, 95vw)' }"
      modal
      @update:visible="deleteTarget = null"
    >
      <p>{{ $t('admin_catalog.templates.delete_confirm', { name: deleteTarget?.name ?? '' }) }}</p>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" @click="deleteTarget = null" />
          <Button
            :label="$t('button.delete')"
            severity="danger"
            data-testid="template-delete-confirm"
            @click="remove"
          />
        </div>
      </template>
    </Dialog>
  </div>
</template>
