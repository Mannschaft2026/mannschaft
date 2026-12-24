<script setup lang="ts">
import type { ShoppingListResponse } from '~/types/shopping-list'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)
const shoppingApi = useShoppingListApi()
const { showError } = useNotification()

const lists = ref<ShoppingListResponse[]>([])
const selectedList = ref<ShoppingListResponse | null>(null)
const loading = ref(true)
const showListDialog = ref(false)
const listName = ref('')
const isTemplate = ref(false)
const editingList = ref<ShoppingListResponse | null>(null)

const { items, loadingItems, newItemName, loadItems, addItem, toggleItem, removeItem, clearChecked } =
  useShoppingItems(teamSlug, selectedList)

async function loadLists() {
  loading.value = true
  try {
    const res = await shoppingApi.listShoppingLists(teamSlug)
    lists.value = res.data
    if (res.data.length > 0 && !selectedList.value) {
      await selectList(res.data[0]!)
    }
  } catch {
    showError(t('familyTeam.shopping.load_failed'))
  } finally {
    loading.value = false
  }
}

async function selectList(list: ShoppingListResponse) {
  selectedList.value = list
  await loadItems()
}

function openCreateList() {
  editingList.value = null
  listName.value = ''
  isTemplate.value = false
  showListDialog.value = true
}

function openEditList(list: ShoppingListResponse) {
  editingList.value = list
  listName.value = list.name
  isTemplate.value = list.template
  showListDialog.value = true
}

async function saveList() {
  try {
    if (editingList.value) {
      await shoppingApi.updateShoppingList(teamSlug, editingList.value.id, {
        name: listName.value,
        isTemplate: isTemplate.value,
      })
    } else {
      await shoppingApi.createShoppingList(teamSlug, {
        name: listName.value,
        isTemplate: isTemplate.value,
      })
    }
    showListDialog.value = false
    await loadLists()
  } catch {
    showError(t('familyTeam.common.save_failed'))
  }
}

async function removeList(list: ShoppingListResponse) {
  if (!confirm(t('familyTeam.common.delete_confirm', { name: list.name }))) return
  try {
    await shoppingApi.deleteShoppingList(teamSlug, list.id)
    if (selectedList.value?.id === list.id) {
      selectedList.value = null
      items.value = []
    }
    await loadLists()
  } catch {
    showError(t('familyTeam.common.delete_failed'))
  }
}

onGateOk(async () => {
  await loadPermissions()
  await loadLists()
})
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div>
        <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
          <PageHeader :title="$t('familyTeam.shopping.title')" />
          <Button :label="$t('familyTeam.shopping.create_list')" icon="pi pi-plus" class="shrink-0 whitespace-nowrap" @click="openCreateList" />
        </div>

        <PageLoading v-if="loading" size="40px" />

        <div v-else class="grid grid-cols-1 gap-6 lg:grid-cols-3">
          <!-- リスト一覧 -->
          <div class="lg:col-span-1">
            <div class="flex flex-col gap-2">
              <div
                v-for="list in lists"
                :key="list.id"
                class="flex cursor-pointer items-center justify-between rounded-xl border p-3 transition-colors"
                :class="
                  selectedList?.id === list.id
                    ? 'border-primary bg-primary/5'
                    : 'border-surface-200 bg-surface-0 hover:bg-surface-50 dark:border-surface-600 dark:bg-surface-800'
                "
                @click="selectList(list)"
              >
                <div>
                  <p class="font-medium">{{ list.name }}</p>
                  <div class="flex gap-1">
                    <Tag
                      v-if="list.template"
                      :value="$t('familyTeam.shopping.template')"
                      severity="secondary"
                      class="text-xs"
                    />
                    <Tag
                      v-if="list.status === 'ARCHIVED'"
                      :value="$t('familyTeam.shopping.archived')"
                      severity="warn"
                      class="text-xs"
                    />
                  </div>
                </div>
                <div v-if="isAdminOrDeputy" class="flex gap-1">
                  <Button
                    icon="pi pi-pencil"
                    text
                    rounded
                    size="small"
                    @click.stop="openEditList(list)"
                  />
                  <Button
                    icon="pi pi-trash"
                    text
                    rounded
                    size="small"
                    severity="danger"
                    @click.stop="removeList(list)"
                  />
                </div>
              </div>
              <div v-if="lists.length === 0" class="py-4 text-center text-surface-400">
                {{ $t('familyTeam.shopping.empty') }}
              </div>
            </div>
          </div>

          <!-- アイテム一覧 -->
          <div class="lg:col-span-2">
            <SectionCard v-if="selectedList">
              <div class="mb-4 flex items-center justify-between">
                <h2 class="text-lg font-semibold">{{ selectedList.name }}</h2>
                <Button
                  v-if="items.some((i) => i.checked)"
                  :label="$t('familyTeam.shopping.clear_checked')"
                  text
                  size="small"
                  severity="danger"
                  @click="clearChecked"
                />
              </div>

              <!-- 新規アイテム追加 -->
              <div class="mb-4 flex gap-2">
                <InputText
                  v-model="newItemName"
                  class="min-w-0 flex-1"
                  :placeholder="$t('familyTeam.shopping.item_placeholder')"
                  @keyup.enter="addItem"
                />
                <Button icon="pi pi-plus" @click="addItem" />
              </div>

              <PageLoading v-if="loadingItems" size="30px" />

              <div v-else class="flex flex-col gap-1">
                <div
                  v-for="item in items"
                  :key="item.id"
                  class="flex items-center gap-3 rounded-lg px-3 py-2 hover:bg-surface-50 dark:hover:bg-surface-700"
                >
                  <Checkbox
                    :model-value="item.checked"
                    :binary="true"
                    @update:model-value="toggleItem(item)"
                  />
                  <span class="flex-1" :class="item.checked ? 'text-surface-400 line-through' : ''">
                    {{ item.name }}
                    <span v-if="item.quantity" class="ml-1 text-sm text-surface-400"
                      >({{ item.quantity }})</span
                    >
                  </span>
                  <span v-if="item.note" class="text-xs text-surface-400">{{ item.note }}</span>
                  <Button
                    icon="pi pi-times"
                    text
                    rounded
                    size="small"
                    severity="secondary"
                    @click="removeItem(item)"
                  />
                </div>
                <div v-if="items.length === 0" class="py-4 text-center text-surface-400">
                  {{ $t('familyTeam.shopping.items_empty') }}
                </div>
              </div>
            </SectionCard>
            <SectionCard v-else class="p-8 text-center text-surface-400">
              {{ $t('familyTeam.shopping.select_prompt') }}
            </SectionCard>
          </div>
        </div>

        <!-- リスト作成/編集ダイアログ -->
        <Dialog
          v-model:visible="showListDialog"
          :header="editingList ? $t('familyTeam.shopping.edit_title') : $t('familyTeam.shopping.create_title')"
          modal
          class="w-full max-w-md"
        >
          <div class="flex flex-col gap-4">
            <div>
              <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.shopping.form.name') }}</label>
              <InputText v-model="listName" class="w-full" :placeholder="$t('familyTeam.shopping.form.name_placeholder')" />
            </div>
            <div class="flex items-center gap-2">
              <Checkbox v-model="isTemplate" :binary="true" input-id="isTemplate" />
              <label for="isTemplate" class="text-sm">{{ $t('familyTeam.shopping.form.save_as_template') }}</label>
            </div>
          </div>
          <template #footer>
            <Button :label="$t('button.cancel')" text @click="showListDialog = false" />
            <Button :label="editingList ? $t('button.update') : $t('button.create')" @click="saveList" />
          </template>
        </Dialog>
      </div>
    </template>
  </div>
</template>
