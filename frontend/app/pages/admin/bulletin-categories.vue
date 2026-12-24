<script setup lang="ts">
import { adminScopePageKey } from '~/composables/useAdminScopePageKey'

// スコープ種別＋ID の組ごとにページを作り直す（旧団体の表示・入力のまま新団体へ保存させない。AC-7 Codex3 P1-b）
definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })

const scopeStore = useScopeStore()
const scopeType = computed(() => scopeStore.current.type as 'team' | 'organization')
const scopeId = computed(() => scopeStore.current.id ?? '')
// カテゴリ CRUD は requireManageContent（DEPUTY_ADMIN 以上）要求。直リンク防御（CMP-260917-1351 課題B）。
useAdminScopeGuard('DEPUTY_ADMIN')
const { t } = useI18n()
const { success, error: showError } = useNotification()
const { getCategories, createCategory, updateCategory, deleteCategory } = useBulletinApi()

interface CategoryItem {
  id: number
  name: string
  description: string | null
  color: string | null
  orderIndex: number
  isDefault: boolean
}

const categories = ref<CategoryItem[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingItem = ref<CategoryItem | null>(null)
const form = ref({ name: '', description: '', color: '#6366F1' })
const saving = ref(false)

const COLOR_PRESETS = [
  '#6366F1', '#3B82F6', '#10B981', '#F59E0B',
  '#EF4444', '#8B5CF6', '#EC4899', '#64748B',
]

async function load() {
  loading.value = true
  try {
    const res = await getCategories(scopeType.value, scopeId.value)
    categories.value = (res as unknown as { data: CategoryItem[] }).data
  } catch {
    showError(t('admin_scope.bulletin_categories.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  form.value = { name: '', description: '', color: '#6366F1' }
  showDialog.value = true
}

function openEdit(item: CategoryItem) {
  editingItem.value = item
  form.value = { name: item.name, description: item.description ?? '', color: item.color ?? '#6366F1' }
  showDialog.value = true
}

async function save() {
  if (!form.value.name) return
  saving.value = true
  try {
    if (editingItem.value) {
      await updateCategory(editingItem.value.id, form.value)
      success(t('admin_scope.bulletin_categories.updated'))
    } else {
      await createCategory({ ...form.value, scopeType: scopeType.value, scopeId: scopeId.value })
      success(t('admin_scope.bulletin_categories.created'))
    }
    showDialog.value = false
    await load()
  } catch {
    showError(t('admin_scope.bulletin_categories.save_failed'))
  } finally {
    saving.value = false
  }
}

async function remove(item: CategoryItem) {
  if (!confirm(t('admin_scope.bulletin_categories.delete_confirm', { name: item.name }))) return
  try {
    await deleteCategory(item.id)
    success(t('admin_scope.bulletin_categories.deleted'))
    await load()
  } catch {
    showError(t('admin_scope.bulletin_categories.delete_failed'))
  }
}

watch(scopeId, (v) => { if (v) load() })
onMounted(() => { if (scopeId.value) load() })
</script>

<template>
  <div class="mx-auto max-w-4xl">
    <div class="mb-6 flex items-center justify-between">
      <PageHeader :title="$t('orgSidebar.bulletinCategories')" />
      <Button :label="$t('admin_scope.bulletin_categories.add')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PageLoading v-if="loading" />

    <DataTable v-else :value="categories" striped-rows data-key="id">
      <template #empty>
        <DashboardEmptyState icon="pi pi-list" :message="$t('admin_scope.bulletin_categories.empty')" />
      </template>
      <Column :header="$t('admin_scope.bulletin_categories.column_color')" style="width: 60px">
        <template #body="{ data }">
          <span
            class="inline-block h-4 w-4 rounded-full"
            :style="{ backgroundColor: data.color ?? '#6366F1' }"
          />
        </template>
      </Column>
      <Column field="name" :header="$t('admin_scope.bulletin_categories.name')" />
      <Column field="description" :header="$t('admin_scope.bulletin_categories.description')">
        <template #body="{ data }">
          <span class="text-sm text-surface-500">{{ data.description ?? '-' }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_scope.bulletin_categories.column_default')" style="width: 100px">
        <template #body="{ data }">
          <i :class="data.isDefault ? 'pi pi-check text-green-500' : 'pi pi-minus text-surface-300'" />
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 120px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button icon="pi pi-pencil" size="small" text severity="info" @click="openEdit(data)" />
            <Button
              icon="pi pi-trash"
              size="small"
              text
              severity="danger"
              :disabled="data.isDefault"
              @click="remove(data)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <Dialog
      v-model:visible="showDialog"
      :header="editingItem ? $t('admin_scope.bulletin_categories.dialog_edit_title') : $t('admin_scope.bulletin_categories.dialog_add_title')"
      :style="{ width: '420px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_scope.bulletin_categories.name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="form.name" class="w-full" :placeholder="$t('admin_scope.bulletin_categories.name_placeholder')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_scope.bulletin_categories.description') }}</label>
          <Textarea v-model="form.description" class="w-full" rows="2" />
        </div>
        <div>
          <label class="mb-2 block text-sm font-medium">{{ $t('admin_scope.bulletin_categories.color') }}</label>
          <div class="flex flex-wrap gap-2">
            <button
              v-for="color in COLOR_PRESETS"
              :key="color"
              type="button"
              class="h-8 w-8 rounded-full border-2 transition-transform hover:scale-110"
              :class="form.color === color ? 'border-surface-900' : 'border-transparent'"
              :style="{ backgroundColor: color }"
              @click="form.color = color"
            />
          </div>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" text @click="showDialog = false" />
        <Button :label="$t('button.save')" :loading="saving" :disabled="!form.name" @click="save" />
      </template>
    </Dialog>
  </div>
</template>
