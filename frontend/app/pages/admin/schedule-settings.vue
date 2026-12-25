<script setup lang="ts">
import { adminScopePageKey } from '~/composables/useAdminScopePageKey'

// スコープ種別＋ID の組ごとにページを作り直す（旧団体の表示・入力のまま新団体へ保存させない。AC-7 Codex3 P1-b）
definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })

const scopeStore = useScopeStore()
// 画面を開いたときのスコープに固定する。スコープが変わればページごと作り直される（key）ので追随は要らず、
// 追随すると、退場アニメーション中の古い画面から新しいスコープへ保存・削除できてしまう。
const scopeType = scopeStore.current.type as 'team' | 'organization'
const scopeId = scopeStore.current.id ?? ''
// 個人スコープは対象外。scopeId が確定せず load() が走らないため、案内を出してスピナー固着を防ぐ（CMP-260903-1358）。
const isPersonalScope = scopeStore.current.type === 'personal'
// checkAdminOrAbove（DEPUTY_ADMIN 以上）要求。直リンク防御（CMP-260917-1351 課題B）。
useAdminScopeGuard('DEPUTY_ADMIN')
const { t } = useI18n()
const { success, error: showError } = useNotification()
const { getCategories, createCategory, updateCategory, deleteCategory } = useScheduleApi()

interface CategoryItem {
  id: number
  name: string
  color: string
  isDefault: boolean
  /** 所属スコープ（'TEAM' / 'ORGANIZATION'）。チームの一覧には親組織のカテゴリも混ざる */
  scope?: string
}

/** 画面のスコープと違うカテゴリは、この画面の利用者には編集・削除の権限がない（BE は 403）。 */
function isOtherScope(item: CategoryItem) {
  return !!item.scope && item.scope !== scopeType.toUpperCase()
}

/** 編集・削除できない理由。できるカテゴリは undefined。チームの画面に混ざるのは親組織のカテゴリだけ。 */
function lockedReason(item: CategoryItem) {
  return isOtherScope(item) ? t('admin_scope.schedule_settings.organization_category_locked') : undefined
}

/** 編集・削除できないボタンの読み上げ名（操作名と理由）。 */
function lockedLabel(action: string, item: CategoryItem) {
  const reason = lockedReason(item)
  return reason && `${action}: ${reason}`
}

const categories = ref<CategoryItem[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingItem = ref<CategoryItem | null>(null)
const form = ref({ name: '', color: '#3B82F6' })
const saving = ref(false)
const deleting = ref(false)
const busy = computed(() => saving.value || deleting.value)

const COLOR_PRESETS = [
  '#3B82F6', '#10B981', '#F59E0B', '#EF4444',
  '#8B5CF6', '#EC4899', '#06B6D4', '#84CC16',
]

async function load() {
  loading.value = true
  try {
    const res = await getCategories(scopeType, scopeId)
    categories.value = (res.data as unknown as CategoryItem[])
  } catch {
    showError(t('admin_scope.schedule_settings.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  form.value = { name: '', color: '#3B82F6' }
  showDialog.value = true
}

function openEdit(item: CategoryItem) {
  editingItem.value = item
  form.value = { name: item.name, color: item.color }
  showDialog.value = true
}

async function save() {
  if (!showDialog.value || busy.value || !form.value.name) return
  saving.value = true
  try {
    if (editingItem.value) {
      await updateCategory(editingItem.value.id, form.value)
      success(t('admin_scope.schedule_settings.updated'))
    } else {
      await createCategory(scopeType, scopeId, form.value)
      success(t('admin_scope.schedule_settings.created'))
    }
    showDialog.value = false
  } catch {
    showError(t('admin_scope.schedule_settings.save_failed'))
    return
  } finally {
    saving.value = false
  }
  await load()
}

async function remove(item: CategoryItem) {
  if (busy.value) return
  if (!confirm(t('admin_scope.schedule_settings.delete_confirm', { name: item.name }))) return
  deleting.value = true
  try {
    await deleteCategory(item.id)
    success(t('admin_scope.schedule_settings.deleted'))
    // 読み直しに失敗しても、消えたものをもう一度削除させない
    categories.value = categories.value.filter((i) => i.id !== item.id)
  } catch {
    showError(t('admin_scope.schedule_settings.delete_failed'))
    return
  } finally {
    deleting.value = false
  }
  await load()
}

onMounted(() => { if (scopeId) load() })
</script>

<template>
  <div class="mx-auto max-w-4xl">
    <div class="mb-6 flex items-center justify-between">
      <PageHeader :title="$t('orgSidebar.scheduleSettings')" />
      <Button v-if="!isPersonalScope" :label="$t('admin_scope.schedule_settings.add')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PersonalScopeUnsupportedNotice v-if="isPersonalScope" />

    <SectionCard v-else :title="$t('admin_scope.schedule_settings.section_categories')">
      <PageLoading v-if="loading" />

      <DataTable v-else :value="categories" striped-rows data-key="id">
        <template #empty>
          <div class="py-8 text-center text-surface-500">{{ $t('admin_scope.schedule_settings.empty') }}</div>
        </template>
        <Column :header="$t('admin_scope.schedule_settings.column_color')" style="width: 60px">
          <template #body="{ data }">
            <span
              class="inline-block h-4 w-4 rounded-full"
              :style="{ backgroundColor: data.color }"
            />
          </template>
        </Column>
        <Column field="name" :header="$t('admin_scope.schedule_settings.name')" />
        <Column :header="$t('admin_scope.schedule_settings.column_default')" style="width: 100px">
          <template #body="{ data }">
            <i
              :class="data.isDefault ? 'pi pi-check text-green-500' : 'pi pi-minus text-surface-300'"
            />
          </template>
        </Column>
        <Column :header="$t('label.actions')" style="width: 120px">
          <template #body="{ data }">
            <!-- disabled のボタンはマウスの通知を受けないため、理由は外側の要素に付ける -->
            <div class="flex gap-1" :title="lockedReason(data)">
              <Button
                icon="pi pi-pencil"
                size="small"
                text
                severity="info"
                :disabled="busy || isOtherScope(data)"
                :aria-label="lockedLabel($t('button.edit'), data)"
                @click="openEdit(data)"
              />
              <Button
                icon="pi pi-trash"
                size="small"
                text
                severity="danger"
                :disabled="busy || data.isDefault || isOtherScope(data)"
                :aria-label="lockedLabel($t('button.delete'), data)"
                @click="remove(data)"
              />
            </div>
          </template>
        </Column>
      </DataTable>
    </SectionCard>

    <Dialog
      v-model:visible="showDialog"
      :header="editingItem ? $t('admin_scope.schedule_settings.dialog_edit_title') : $t('admin_scope.schedule_settings.dialog_add_title')"
      :style="{ width: '400px' }"
      :closable="!saving"
      :close-on-escape="!saving"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_scope.schedule_settings.name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="form.name" class="w-full" :placeholder="$t('admin_scope.schedule_settings.name_placeholder')" />
        </div>
        <div>
          <label class="mb-2 block text-sm font-medium">{{ $t('admin_scope.schedule_settings.color') }}</label>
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
        <Button :label="$t('button.cancel')" severity="secondary" text :disabled="saving" @click="showDialog = false" />
        <Button :label="$t('button.save')" :loading="saving" :disabled="deleting || !form.name" @click="save" />
      </template>
    </Dialog>
  </div>
</template>
