<script setup lang="ts">
definePageMeta({
  middleware: 'auth',
})

const route = useRoute()
const teamSlug = String(route.params.slug)
const { isAdmin, isAdminOrDeputy, isMember, loadPermissions } = useRoleAccess('team', teamSlug)

const showCreateDialog = ref(false)
const createDialogMounted = ref(false)
const editTodoId = ref<number | undefined>(undefined)
const showEditDialog = ref(false)
const listRef = ref<{ refresh: () => void } | null>(null)

function onCreate() {
  createDialogMounted.value = true
  showCreateDialog.value = true
}

function onEdit(todoId: number) {
  editTodoId.value = todoId
  showEditDialog.value = true
}

function onSaved() {
  listRef.value?.refresh()
}

onMounted(() => loadPermissions())
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader title="TODO" />
      <Button v-if="isMember" :label="$t('todo_page.create')" icon="pi pi-plus" data-testid="team-todo-create" @click="onCreate" />
    </div>

    <TodoListTable
      ref="listRef"
      scope-type="team"
      :scope-id="teamSlug"
      :is-admin-or-deputy="isAdminOrDeputy"
      :can-delete="isAdmin"
      @edit="onEdit"
    />

    <!-- 作成ダイアログ -->
    <LazyTodoForm
      v-if="createDialogMounted"
      v-model:visible="showCreateDialog"
      scope-type="team"
      :scope-id="teamSlug"
      @saved="onSaved"
    />

    <!-- 編集ダイアログ -->
    <LazyTodoForm
      v-if="editTodoId !== undefined"
      v-model:visible="showEditDialog"
      scope-type="team"
      :scope-id="teamSlug"
      :todo-id="editTodoId"
      @saved="onSaved"
    />
  </div>
</template>
