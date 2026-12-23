<script setup lang="ts">
import { adminScopePageKey } from '~/composables/useAdminScopePageKey'

// スコープ種別＋ID の組ごとにページを作り直す（旧団体の表示・入力のまま新団体へ保存させない。AC-7 Codex3 P1-b）
definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })

const api = useApi()
const scopeStore = useScopeStore()
const scopeType = computed(() => scopeStore.current.type as 'team' | 'organization')
const scopeId = computed(() => scopeStore.current.id ?? '')
// 個人スコープは対象外。scopeId が確定せず load() が走らないため、案内を出してスピナー固着を防ぐ（CMP-260903-1358）。
const isPersonalScope = computed(() => scopeStore.current.type === 'personal')
// checkAdminOrAbove（DEPUTY_ADMIN 以上）要求。直リンク防御（CMP-260917-1351 課題B）。
useAdminScopeGuard('DEPUTY_ADMIN')
const { success, error: showError } = useNotification()
const { getCategories, createCategory } = useScheduleApi()

interface CategoryItem {
  id: number
  name: string
  color: string
  isDefault: boolean
}

const categories = ref<CategoryItem[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingItem = ref<CategoryItem | null>(null)
const form = ref({ name: '', color: '#3B82F6' })
const saving = ref(false)

function buildBase() {
  return scopeType.value === 'team'
    ? `/api/v1/teams/${scopeId.value}/event-categories`
    : `/api/v1/organizations/${scopeId.value}/event-categories`
}

const COLOR_PRESETS = [
  '#3B82F6', '#10B981', '#F59E0B', '#EF4444',
  '#8B5CF6', '#EC4899', '#06B6D4', '#84CC16',
]

async function load() {
  loading.value = true
  try {
    const res = await getCategories(scopeType.value, scopeId.value)
    categories.value = (res.data as unknown as CategoryItem[])
  } catch {
    showError('カテゴリの取得に失敗しました')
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
  if (!form.value.name) return
  saving.value = true
  try {
    if (editingItem.value) {
      await api(`${buildBase()}/${editingItem.value.id}`, { method: 'PUT', body: form.value })
      success('カテゴリを更新しました')
    } else {
      await createCategory(scopeType.value, scopeId.value, form.value)
      success('カテゴリを作成しました')
    }
    showDialog.value = false
    await load()
  } catch {
    showError('保存に失敗しました')
  } finally {
    saving.value = false
  }
}

async function remove(item: CategoryItem) {
  if (!confirm(`「${item.name}」を削除しますか？`)) return
  try {
    await api(`${buildBase()}/${item.id}`, { method: 'DELETE' })
    success('カテゴリを削除しました')
    await load()
  } catch {
    showError('削除に失敗しました')
  }
}

watch(scopeId, (v) => { if (v) load() })
onMounted(() => { if (scopeId.value) load() })
</script>

<template>
  <div class="mx-auto max-w-4xl">
    <div class="mb-6 flex items-center justify-between">
      <PageHeader title="スケジュール設定" />
      <Button v-if="!isPersonalScope" label="カテゴリを追加" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PersonalScopeUnsupportedNotice v-if="isPersonalScope" />

    <SectionCard v-else title="カテゴリ管理">
      <PageLoading v-if="loading" />

      <DataTable v-else :value="categories" striped-rows data-key="id">
        <template #empty>
          <div class="py-8 text-center text-surface-500">カテゴリがありません</div>
        </template>
        <Column header="色" style="width: 60px">
          <template #body="{ data }">
            <span
              class="inline-block h-4 w-4 rounded-full"
              :style="{ backgroundColor: data.color }"
            />
          </template>
        </Column>
        <Column field="name" header="カテゴリ名" />
        <Column header="デフォルト" style="width: 100px">
          <template #body="{ data }">
            <i
              :class="data.isDefault ? 'pi pi-check text-green-500' : 'pi pi-minus text-surface-300'"
            />
          </template>
        </Column>
        <Column header="操作" style="width: 120px">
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
    </SectionCard>

    <Dialog
      v-model:visible="showDialog"
      :header="editingItem ? 'カテゴリ編集' : 'カテゴリ追加'"
      :style="{ width: '400px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">カテゴリ名 <span class="text-red-500">*</span></label>
          <InputText v-model="form.name" class="w-full" placeholder="例: 練習" />
        </div>
        <div>
          <label class="mb-2 block text-sm font-medium">カラー</label>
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
        <Button label="キャンセル" severity="secondary" text @click="showDialog = false" />
        <Button label="保存" :loading="saving" :disabled="!form.name" @click="save" />
      </template>
    </Dialog>
  </div>
</template>
