import type { ShoppingListResponse, ShoppingItemResponse } from '~/types/shopping-list'

export function useShoppingItems(teamId: string, selectedList: Ref<ShoppingListResponse | null>) {
  const { t } = useI18n()
  const shoppingApi = useShoppingListApi()
  const { showError } = useNotification()

  const items = ref<ShoppingItemResponse[]>([])
  const loadingItems = ref(false)
  const newItemName = ref('')

  async function loadItems() {
    if (!selectedList.value) return
    loadingItems.value = true
    try {
      const res = await shoppingApi.listItems(teamId, selectedList.value.id)
      items.value = res.data
    } catch {
      showError(t('familyTeam.shopping.items_load_failed'))
    } finally {
      loadingItems.value = false
    }
  }

  async function addItem() {
    if (!selectedList.value || !newItemName.value.trim()) return
    try {
      await shoppingApi.createItem(teamId, selectedList.value.id, { name: newItemName.value.trim() })
      newItemName.value = ''
      await loadItems()
    } catch {
      showError(t('familyTeam.shopping.item_add_failed'))
    }
  }

  async function toggleItem(item: ShoppingItemResponse) {
    if (!selectedList.value) return
    try {
      await shoppingApi.checkItem(teamId, selectedList.value.id, item.id)
      await loadItems()
    } catch {
      showError(t('familyTeam.common.update_failed'))
    }
  }

  async function removeItem(item: ShoppingItemResponse) {
    if (!selectedList.value) return
    try {
      await shoppingApi.deleteItem(teamId, selectedList.value.id, item.id)
      await loadItems()
    } catch {
      showError(t('familyTeam.common.delete_failed'))
    }
  }

  async function clearChecked() {
    if (!selectedList.value || !confirm(t('familyTeam.shopping.clear_checked_confirm'))) return
    try {
      await shoppingApi.deleteCheckedItems(teamId, selectedList.value.id)
      await loadItems()
    } catch {
      showError(t('familyTeam.common.delete_failed'))
    }
  }

  return { items, loadingItems, newItemName, loadItems, addItem, toggleItem, removeItem, clearChecked }
}
