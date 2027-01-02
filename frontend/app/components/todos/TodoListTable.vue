<script setup lang="ts">
import type { TodoStatusLabelInfo } from '~/types/todoStatusLabel'
import { formatNumericLocalDate } from '~/utils/localDate'
import { createLatestGuard } from '~/utils/latestRequest'
import { canEditTodoContent } from '~/utils/todoScopeAccess'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  isAdminOrDeputy: boolean
  canDelete: boolean
}>()

const emit = defineEmits<{
  edit: [todoId: number]
  refresh: []
}>()

const todoApi = useTodoApi()
const authStore = useAuthStore()
const notification = useNotification()
const { showUndoToast } = useUndoToast()
const { t, locale } = useI18n()
const { markIfDenied } = useScopeNotFound()
const confirm = useConfirm()

/** 一括変更 API の1回の上限（BE の TodoStatusService.MAX_BULK_SIZE と揃える） */
const MAX_BULK_SIZE = 50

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
/** 絞り込み・並び替え・ページ送りをまたいで残すため、表示中の一覧に無い行も持つ */
const selectedTodos = ref<Todo[]>([])
const selectedIds = computed(() => new Set(selectedTodos.value.map(todo => todo.id)))
const hiddenSelectedCount = computed(() => {
  const shownIds = new Set(todos.value.map(todo => todo.id))
  return selectedTodos.value.filter(todo => !shownIds.has(todo.id)).length
})
const allShownSelected = computed(
  () => todos.value.length > 0 && todos.value.every(todo => selectedIds.value.has(todo.id)),
)
/** 「編集」を出す行か（詳細の「編集」と同じ判定） */
const canEdit = (todo: Todo) => canEditTodoContent(todo, authStore.currentUser?.id, props.isAdminOrDeputy)
const showActions = computed(() => props.canDelete || todos.value.some(canEdit))
/** 一覧の取得失敗（null は失敗なし）。denied は共通の「見つかりません」へ任せる 403/404 */
const loadFailure = shallowRef<{ error: unknown; denied: boolean } | null>(null)

// ソート種別（RECENT=新着順 / PRIORITY=優先度順）
const sortType = ref<'RECENT' | 'PRIORITY'>('RECENT')

// フィルター
const statusFilter = ref('')
const priorityFilter = ref('')

const STATUSES = ['OPEN', 'IN_PROGRESS', 'COMPLETED']
const statusOptions = computed(() => [
  { label: t('todo_page.filter_all'), value: '' },
  ...STATUSES.map(value => ({ label: t(`todo_page.status.${value}`), value })),
])

const PRIORITIES = ['LOW', 'MEDIUM', 'HIGH', 'URGENT']
const priorityOptions = computed(() => [
  { label: t('todo_page.filter_all_priority'), value: '' },
  ...PRIORITIES.map(value => ({ label: t(`todo.priorityValue.${value}`), value })),
])

/** 絞り込み・ページ送り等で取得が重なっても、最後に始めた取得の結果だけを反映する */
const loadGuard = createLatestGuard()
// 初回の早期取得も、破棄後の応答では画面を変更しない。
onScopeDispose(() => { loadGuard.next() })

async function loadTodos() {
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
    if (!isLatest()) return
    todos.value = res.data
    totalRecords.value = res.meta.total
    const shown = new Map(todos.value.map(todo => [todo.id, todo]))
    selectedTodos.value = selectedTodos.value.map(todo => shown.get(todo.id) ?? todo)
  }
  catch (error) {
    if (!isLatest()) return
    // 古い行・件数・選択を残さない
    todos.value = []
    totalRecords.value = 0
    selectedTodos.value = []
    // 403/404 はシェルが「見つかりません」に差し替える。空表示もトーストも出さない
    loadFailure.value = { error, denied: markIfDenied(error) }
  }
  finally {
    if (isLatest()) loading.value = false
  }
}

// チームは親シェルの承認後に生成される。表の初期描画・mountedを待たずに取得を始める。
// SSRでは取得せず、組織は従来のmountedを維持する（マウント後の二重取得も行わない）。
if (import.meta.client && props.scopeType === 'team') void loadTodos()
else onMounted(loadTodos)

async function onStatusChange(
  todoId: number,
  payload: string | { status?: string; statusLabelId?: number },
) {
  try {
    const body = typeof payload === 'string' ? { status: payload } : payload
    await todoApi.changeTodoStatus(props.scopeType, props.scopeId, todoId, body)
    notification.success(t('todo_page.notice.status_changed'))
    await loadTodos()
  }
  catch { notification.error(t('todo_page.notice.status_change_failed')) }
}

/** ヘッダーの全選択は表示中の行だけを足し引きする（PrimeVue の既定は現在ページで選択を置き換える） */
function onSelectAllChange({ checked }: { checked: boolean }) {
  const shownIds = new Set(todos.value.map(todo => todo.id))
  const others = selectedTodos.value.filter(todo => !shownIds.has(todo.id))
  selectedTodos.value = checked ? [...others, ...todos.value] : others
}

/** 確認画面は app.vue に常駐するので、この一覧が破棄されたら自分が開いたものだけを閉じる */
let confirmOpen = false
let unmounted = false
/** 一括変更の送信中（連打で同じ変更を重ねて送らない） */
const bulkSubmitting = ref(false)
onBeforeUnmount(() => {
  unmounted = true
  if (confirmOpen) confirm.close()
})

function onBulkComplete() {
  // 応答待ちの間は表示外の件数が古い一覧のままなので、確認を飛ばさないよう受け付けない
  if (bulkSubmitting.value || loading.value || selectedTodos.value.length > MAX_BULK_SIZE) return
  // 確認を開いた時点の対象に固定する
  const ids = selectedTodos.value.map(todo => todo.id)
  const hidden = hiddenSelectedCount.value
  if (hidden === 0) {
    onBulkStatusChange(ids, 'COMPLETED')
    return
  }
  // 閉じる動きの間もボタンは押せるので、承諾は確認画面ごとに1回だけ受け付ける
  let settled = false
  const closed = () => {
    settled = true
    confirmOpen = false
  }
  confirmOpen = true
  confirm.require({
    header: t('todo.list.bulkConfirmHeader'),
    message: t('todo.list.bulkConfirmMessage', { count: ids.length, hidden }),
    acceptProps: { label: t('todo.list.bulkComplete') },
    rejectProps: { label: t('button.cancel'), severity: 'secondary', outlined: true },
    accept: () => {
      if (settled || unmounted) return
      closed()
      onBulkStatusChange(ids, 'COMPLETED')
    },
    reject: closed,
    onHide: closed,
  })
}

async function onBulkStatusChange(ids: number[], status: string) {
  if (bulkSubmitting.value || ids.length === 0) return
  bulkSubmitting.value = true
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
    // 変更済みの行だけを外す（再取得の成否に依存させない）。スキップ行は表示外でも残す
    const skippedIds = new Set(result.skippedLockedIds)
    const changedIds = new Set(ids.filter(id => !skippedIds.has(id)))
    selectedTodos.value = selectedTodos.value.filter(todo => !changedIds.has(todo.id))
    // 一覧の取り直し中は loading が止めるので、送信中の扱いはここで終える
    loadTodos()
  }
  catch { notification.error(t('todo_page.notice.bulk_failed')) }
  finally { bulkSubmitting.value = false }
}

// ADHD 配慮 AC-16: 確認ダイアログを廃止し、即時削除 + Undo Toast に置換する。
// TODO は論理削除（soft delete）なので、Undo で restore EP を叩けば一覧に復活する。
async function onDelete(todoId: number) {
  try {
    await todoApi.deleteTodo(props.scopeType, props.scopeId, todoId)
    selectedTodos.value = selectedTodos.value.filter(todo => todo.id !== todoId)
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

watch([statusFilter, priorityFilter, sortType], () => {
  page.value = 0
  loadTodos()
})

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
      <div v-if="selectedTodos.length > 0" class="flex w-full flex-wrap items-center gap-2 sm:w-auto" data-testid="todo-bulk-bar">
        <span class="text-sm text-surface-500" data-testid="todo-bulk-count">
          {{ hiddenSelectedCount > 0
            ? $t('todo.list.selectedCountWithHidden', { count: selectedTodos.length, hidden: hiddenSelectedCount })
            : $t('todo.list.selectedCount', { count: selectedTodos.length }) }}
        </span>
        <Button
          :label="$t('todo.list.bulkComplete')"
          size="small"
          severity="success"
          :loading="bulkSubmitting"
          :disabled="bulkSubmitting || loading || selectedTodos.length > MAX_BULK_SIZE"
          data-testid="todo-bulk-complete"
          @click="onBulkComplete"
        />
        <Button
          :label="$t('todo.list.clearSelection')"
          size="small"
          severity="secondary"
          text
          data-testid="todo-bulk-clear"
          @click="selectedTodos = []"
        />
        <span v-if="selectedTodos.length > MAX_BULK_SIZE" class="w-full text-sm text-red-500" data-testid="todo-bulk-limit">
          {{ $t('todo.list.bulkLimit', { max: MAX_BULK_SIZE }) }}
        </span>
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
      :select-all="allShownSelected"
      @select-all-change="onSelectAllChange"
      @page="onPage"
    >
      <Column selection-mode="multiple" header-style="width: 3rem" />
      <Column header-class="whitespace-nowrap" :header="$t('todo.field.title')" field="content.title" style="min-width: 200px">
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
      <Column header-class="whitespace-nowrap" :header="$t('todo.field.status')" field="status" style="width: 140px">
        <template #body="{ data }">
          <TodoStatusLabelBadge :label="data.statusLabel" :fallback-bucket="data.status" />
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('todo.field.priority')" field="priority" style="width: 100px">
        <template #body="{ data }">
          <TodoPriorityBadge :priority="data.priority" />
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('todo.field.dueDate')" field="schedule.dueDate" style="width: 120px">
        <template #body="{ data }">
          <span :class="{ 'font-semibold text-red-500': isOverdue(data) }">
            {{ formatNumericLocalDate(data.schedule?.dueDate, locale) || '—' }}
          </span>
        </template>
      </Column>
      <Column v-if="showActions" header-class="whitespace-nowrap" :header="$t('todo_page.actions')" style="width: 100px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button v-if="canEdit(data)" icon="pi pi-pencil" text rounded size="small" :data-testid="`team-todo-edit-${data.id}`" @click="emit('edit', data.id)" />
            <Button v-if="canDelete" icon="pi pi-trash" text rounded size="small" severity="danger" :data-testid="`team-todo-delete-${data.id}`" @click="onDelete(data.id)" />
          </div>
        </template>
      </Column>
      <template #empty>
        <DashboardEmptyState v-if="!loading" icon="pi pi-check-circle" :message="$t('todo_page.empty')" />
      </template>
    </DataTable>
  </div>
</template>
