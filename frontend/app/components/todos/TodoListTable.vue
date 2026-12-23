<script setup lang="ts">
import type { TodoStatusLabelInfo } from '~/types/todoStatusLabel'
import { createLatestGuard } from '~/utils/latestRequest'
import dayjs from 'dayjs'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  canEdit: boolean
  canDelete: boolean
}>()

const emit = defineEmits<{
  edit: [todoId: number]
  refresh: []
}>()

const todoApi = useTodoApi()
const notification = useNotification()
const { showUndoToast } = useUndoToast()
const { t } = useI18n()
const { markIfDenied } = useScopeNotFound()
const { userTimezone } = useDatetime()

/** Wave 1 DTO刷新: ネスト構造 */
interface Todo {
  id: number
  content?: {
    title?: string
    description?: string | null
    startDate?: string | null
    progressRate?: number | null
  }
  schedule?: {
    dueDate?: string | null
    dueTime?: string | null
    daysRemaining?: number | null
  }
  audit?: {
    createdAt?: string
    createdBy?: { id: number; displayName: string }
  }
  /** @deprecated 旧フラットフィールド互換 — ステータスバケット */
  status?: string
  /** @deprecated 旧フラットフィールド互換 */
  priority?: string
  /** @deprecated 旧フラットフィールド互換 */
  statusLabel?: TodoStatusLabelInfo | null
  /** @deprecated 旧フラットフィールド互換 */
  daysRemaining?: number | null
  assignees: Array<{ userId: number; displayName: string; avatarUrl: string | null }>
}

const todos = ref<Todo[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const page = ref(0)
const rows = ref(20)
const selectedTodos = ref<Todo[]>([])
/** 一覧の取得失敗（null は失敗なし）。denied は共通の「見つかりません」へ任せる 403/404 */
const loadFailure = shallowRef<{ error: unknown; denied: boolean } | null>(null)

// ソート種別（RECENT=新着順 / PRIORITY=優先度順）
const sortType = ref<'RECENT' | 'PRIORITY'>('RECENT')

// フィルター
const statusFilter = ref('')
const priorityFilter = ref('')

const statusOptions = [
  { label: '全て', value: '' },
  { label: '未着手', value: 'OPEN' },
  { label: '進行中', value: 'IN_PROGRESS' },
  { label: '完了', value: 'COMPLETED' },
]

const priorityOptions = [
  { label: '全て', value: '' },
  { label: '低', value: 'LOW' },
  { label: '中', value: 'MEDIUM' },
  { label: '高', value: 'HIGH' },
  { label: '緊急', value: 'URGENT' },
]

/** 絞り込み・ページ送り等で取得が重なっても、最後に始めた取得の結果だけを反映する */
const loadGuard = createLatestGuard()

/** 戻り値は「今回の取得の一覧を画面へ反映したか」。失敗、または古くなって捨てた場合は false */
async function loadTodos(): Promise<boolean> {
  const isLatest = loadGuard.next()
  loading.value = true
  loadFailure.value = null
  try {
    const res = await todoApi.listTodos(props.scopeType, props.scopeId, {
      status: statusFilter.value || undefined,
      priority: priorityFilter.value || undefined,
      page: page.value,
      size: rows.value,
      sort: sortType.value,
    })
    if (!isLatest()) return false
    todos.value = res.data
    totalRecords.value = res.meta.total
    return true
  }
  catch (error) {
    if (!isLatest()) return false
    // 古い行・件数・選択を残さない
    todos.value = []
    totalRecords.value = 0
    selectedTodos.value = []
    // 403/404 はシェルが「見つかりません」に差し替える。空表示もトーストも出さない
    loadFailure.value = { error, denied: markIfDenied(error) }
    return false
  }
  finally {
    if (isLatest()) loading.value = false
  }
}

async function onStatusChange(
  todoId: number,
  payload: string | { status?: string; statusLabelId?: number },
) {
  try {
    const body = typeof payload === 'string' ? { status: payload } : payload
    await todoApi.changeTodoStatus(props.scopeType, props.scopeId, todoId, body)
    notification.success('ステータスを変更しました')
    await loadTodos()
  }
  catch { notification.error('ステータス変更に失敗しました') }
}

async function onBulkStatusChange(status: string) {
  const ids = selectedTodos.value.map(t => t.id)
  if (ids.length === 0) return
  try {
    const result = await todoApi.bulkChangeTodoStatus(props.scopeType, props.scopeId, ids, status)
    const changedCount = result.data.length
    const skippedCount = result.skippedLockedIds.length
    if (changedCount === 0 && skippedCount > 0) {
      notification.warn(t('todo.list.bulkStatusAllLocked', { count: skippedCount }))
    }
    else if (skippedCount > 0) {
      notification.warn(t('todo.list.bulkStatusPartial', { changedCount, skippedCount }))
    }
    else {
      notification.success(t('todo.list.bulkStatusSuccess', { count: changedCount }))
    }
    // 選択の絞り込みは再取得の成否に依存させない（変更済みの行を次の一括操作の対象に残さない）
    const skippedIds = new Set(result.skippedLockedIds)
    selectedTodos.value = selectedTodos.value.filter(todo => skippedIds.has(todo.id))
    // 反映できたら、選択中の ID（再取得中に選び直した分も含む）を新しい行へ差し替える
    if (await loadTodos()) {
      const selectedIds = new Set(selectedTodos.value.map(todo => todo.id))
      selectedTodos.value = todos.value.filter(todo => selectedIds.has(todo.id))
    }
  }
  catch { notification.error('一括変更に失敗しました') }
}

// ADHD 配慮 AC-16: 確認ダイアログを廃止し、即時削除 + Undo Toast に置換する。
// TODO は論理削除（soft delete）なので、Undo で restore EP を叩けば一覧に復活する。
async function onDelete(todoId: number) {
  try {
    await todoApi.deleteTodo(props.scopeType, props.scopeId, todoId)
    await loadTodos()
    emit('refresh')
    showUndoToast({
      summary: t('todo.list.deletedToast'),
      undoLabel: t('button.undo'),
      severity: 'info',
      onUndo: async () => {
        try {
          await todoApi.restoreTodo(props.scopeType, props.scopeId, todoId)
          notification.success(t('todo.list.restoredToast'))
          await loadTodos()
          emit('refresh')
        }
        catch { notification.error(t('todo.list.restoreFailed')) }
      },
    })
  }
  catch { notification.error(t('todo.list.deleteFailed')) }
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  loadTodos()
}

function isOverdue(todo: Todo): boolean {
  return (
    todo.schedule?.daysRemaining !== null &&
    (todo.schedule?.daysRemaining ?? 0) < 0 &&
    todo.status !== 'COMPLETED'
  )
}

function formatDate(dateStr: string | null | undefined): string {
  if (!dateStr) return '—'
  return dayjs.tz(dateStr, userTimezone.value).format('YYYY/MM/DD')
}

watch([statusFilter, priorityFilter, sortType], () => {
  page.value = 0
  loadTodos()
})

onMounted(loadTodos)

defineExpose({ refresh: loadTodos, changeStatus: onStatusChange })
</script>

<template>
  <div>
    <!-- フィルター -->
    <div class="mb-4 flex flex-wrap items-end gap-3">
      <div class="w-36">
        <label class="mb-1 block text-xs font-medium">{{ $t('todo.field.status') }}</label>
        <Select v-model="statusFilter" :options="statusOptions" option-label="label" option-value="value" class="w-full" />
      </div>
      <div class="w-36">
        <label class="mb-1 block text-xs font-medium">{{ $t('todo.field.priority') }}</label>
        <Select v-model="priorityFilter" :options="priorityOptions" option-label="label" option-value="value" class="w-full" />
      </div>
      <!-- 並び順トグル -->
      <div>
        <label class="mb-1 block text-xs font-medium">{{ $t('todo.list.sortLabel') }}</label>
        <SelectButton
          v-model="sortType"
          :options="[
            { label: $t('todo.list.sortRecent'), value: 'RECENT' },
            { label: $t('todo.list.sortPriority'), value: 'PRIORITY' },
          ]"
          option-label="label"
          option-value="value"
          data-testid="todo-sort-toggle"
        />
      </div>
      <!-- 一括操作（バケット単位の一括変更のみ。ラベル変更は詳細ページで行う） -->
      <div v-if="selectedTodos.length > 0" class="flex items-center gap-2">
        <span class="text-sm text-surface-500">{{ selectedTodos.length }}件選択中</span>
        <Button label="完了にする" size="small" severity="success" @click="onBulkStatusChange('COMPLETED')" />
      </div>
    </div>

    <!-- 取得失敗（空表示と区別する） -->
    <DashboardErrorState
      v-if="loadFailure && !loadFailure.denied"
      :error="loadFailure.error"
      @retry="loadTodos"
    />

    <!-- テーブル -->
    <DataTable
      v-else-if="!loadFailure"
      v-model:selection="selectedTodos"
      :value="todos"
      :loading="loading"
      lazy
      paginator
      :first="page * rows"
      :rows="rows"
      :total-records="totalRecords"
      :rows-per-page-options="[10, 20, 50]"
      data-key="id"
      row-hover
      @page="onPage"
    >
      <Column selection-mode="multiple" header-style="width: 3rem" />
      <Column header="タイトル" field="content.title" style="min-width: 200px">
        <template #body="{ data }">
          <div :data-testid="`team-todo-row-${data.id}`">
            <NuxtLink
              :to="`/${props.scopeType === 'team' ? 'teams' : 'organizations'}/${props.scopeId}/todos/${data.id}`"
              class="font-medium hover:text-primary"
              :data-testid="`team-todo-title-${data.id}`"
            >
              {{ data.content?.title }}
            </NuxtLink>
            <div v-if="data.assignees.length > 0" class="mt-1 flex -space-x-1">
              <Avatar
                v-for="a in data.assignees.slice(0, 3)"
                :key="a.userId"
                :image="a.avatarUrl"
                :label="a.avatarUrl ? undefined : a.displayName.charAt(0)"
                shape="circle"
                size="small"
                class="border-2 border-surface-0 dark:border-surface-800"
              />
              <span v-if="data.assignees.length > 3" class="flex h-6 w-6 items-center justify-center rounded-full bg-surface-200 text-xs dark:bg-surface-600">
                +{{ data.assignees.length - 3 }}
              </span>
            </div>
          </div>
        </template>
      </Column>
      <Column header="ステータス" field="status" style="width: 140px">
        <template #body="{ data }">
          <TodoStatusLabelBadge :label="data.statusLabel" :fallback-bucket="data.status" />
        </template>
      </Column>
      <Column header="優先度" field="priority" style="width: 100px">
        <template #body="{ data }">
          <TodoPriorityBadge :priority="data.priority" />
        </template>
      </Column>
      <Column header="期限" field="schedule.dueDate" style="width: 120px">
        <template #body="{ data }">
          <span :class="{ 'font-semibold text-red-500': isOverdue(data) }">
            {{ formatDate(data.schedule?.dueDate) }}
          </span>
        </template>
      </Column>
      <Column v-if="canEdit || canDelete" header="操作" style="width: 100px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button v-if="canEdit" icon="pi pi-pencil" text rounded size="small" :data-testid="`team-todo-edit-${data.id}`" @click="emit('edit', data.id)" />
            <Button v-if="canDelete" icon="pi pi-trash" text rounded size="small" severity="danger" :data-testid="`team-todo-delete-${data.id}`" @click="onDelete(data.id)" />
          </div>
        </template>
      </Column>
      <template #empty>
        <DashboardEmptyState v-if="!loading" icon="pi pi-check-circle" message="TODOはありません" />
      </template>
    </DataTable>
  </div>
</template>
