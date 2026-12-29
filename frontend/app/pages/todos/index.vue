<script setup lang="ts">
definePageMeta({ middleware: 'auth' })

const router = useRouter()
const { t } = useI18n()
const {
  todos,
  loading,
  loadError,
  scopeTab,
  showCompleted,
  progress,
  listGroups,
  kanbanCols,
  load,
  changeStatus,
  deleteTodo,
  scopeDisplayName,
  scopeColor,
  formatDate,
  isOverdue,
} = useTodoList()

const viewMode = ref<'list' | 'kanban' | 'gantt'>('list')
const showCreateDialog = ref(false)

// ガントビュー（ページ内表示・別ページ遷移なし）
const {
  currentYear: ganttYear,
  currentMonth: ganttMonth,
  scopeKey: ganttScopeKey,
  scopeOptions: ganttScopeOptions,
  ganttTodos,
  ganttFromDate,
  ganttToDate,
  ganttLoading,
  ganttLoadError,
  scopesLoadFailed: ganttScopesLoadFailed,
  ganttKey,
  openGantt,
  todoDetailPath: ganttTodoDetailPath,
  onPrevMonth: ganttPrevMonth,
  onNextMonth: ganttNextMonth,
  ensureScopes: ensureGanttScopes,
} = useTodoGanttView()

// ガントモードへ切り替わったら初回ロード（キャッシュヒット時は即表示）
watch(viewMode, (m) => {
  if (m === 'gantt') void openGantt()
})

onMounted(load)
</script>

<template>
  <div>
    <!-- ヘッダー -->
    <div class="mb-5 flex flex-wrap items-center justify-between gap-3">
      <div class="flex items-center gap-3">
        <Button icon="pi pi-arrow-left" text rounded @click="router.back()" />
        <h1 class="text-2xl font-bold">{{ $t('todo_page.my_title') }}</h1>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <Button
          v-if="viewMode !== 'gantt'"
          :icon="showCompleted ? 'pi pi-eye-slash' : 'pi pi-eye'"
          :label="showCompleted ? $t('todo_page.hide_completed') : $t('todo_page.show_completed')"
          text
          size="small"
          severity="secondary"
          @click="showCompleted = !showCompleted"
        />
        <Select
          v-if="viewMode === 'gantt' && ganttScopeOptions.length > 1"
          v-model="ganttScopeKey"
          :options="ganttScopeOptions"
          option-label="label"
          option-value="value"
          size="small"
        />
        <div
          class="flex gap-1 rounded-lg border border-surface-300 bg-surface-100 p-1 dark:border-surface-600 dark:bg-surface-700"
        >
          <button
            v-for="opt in [
              { value: 'list', icon: 'pi pi-list', tooltip: t('todo.list.viewModeList') },
              { value: 'kanban', icon: 'pi pi-th-large', tooltip: t('todo.list.viewModeKanban') },
              {
                value: 'gantt',
                icon: 'pi pi-chart-bar',
                tooltip: t('todo.enhancement.gantt.title'),
              },
            ]"
            :key="opt.value"
            v-tooltip.bottom="opt.tooltip"
            type="button"
            class="rounded-md px-3 py-1.5 text-sm transition-colors"
            :class="
              viewMode === opt.value
                ? 'bg-surface-0 text-primary shadow-sm dark:bg-surface-800'
                : 'text-surface-500 hover:text-surface-700 dark:text-surface-400'
            "
            @click="viewMode = opt.value as typeof viewMode"
          >
            <i :class="opt.icon" />
          </button>
        </div>
        <Button
          :label="$t('button.create')"
          icon="pi pi-plus"
          data-testid="personal-todo-create"
          @click="showCreateDialog = true"
        />
      </div>
    </div>

    <!-- 進捗バー（一覧・カンバン用） -->
    <DashboardWidgetCard v-if="viewMode !== 'gantt' && !loadError" :scrollable="false" class="mb-5">
      <div class="flex flex-col gap-2">
        <div class="flex items-center justify-between text-sm">
          <span class="font-medium text-surface-600 dark:text-surface-300">
            <i18n-t keypath="todo_page.progress" scope="global">
              <template #completed><span class="font-bold text-primary">{{ progress.completed }}</span></template>
              <template #total>{{ progress.total }}</template>
            </i18n-t>
          </span>
          <span class="font-bold text-primary">{{ progress.pct }}%</span>
        </div>
        <ProgressBar :value="progress.pct" :show-value="false" style="height: 8px" />
      </div>
    </DashboardWidgetCard>

    <!-- スコープタブ（一覧・カンバン用） -->
    <div
      v-if="viewMode !== 'gantt' && !loadError"
      class="mb-5 flex max-w-full flex-wrap gap-1 rounded-lg border border-surface-300 bg-surface-100 p-1 w-fit dark:border-surface-600 dark:bg-surface-700"
    >
      <button
        v-for="tab in [
          { key: 'all', label: $t('todo_page.scope.all') },
          { key: 'personal', label: $t('todo_page.scope.personal') },
          { key: 'team', label: $t('todo_page.scope.team') },
          { key: 'organization', label: $t('todo_page.scope.organization') },
        ]"
        :key="tab.key"
        class="rounded-md px-4 py-1.5 text-sm font-medium transition-colors"
        :class="
          scopeTab === tab.key
            ? 'bg-surface-0 text-primary shadow-sm dark:bg-surface-800'
            : 'text-surface-500 hover:text-surface-700 dark:text-surface-400'
        "
        @click="scopeTab = tab.key as typeof scopeTab"
      >
        {{ tab.label }}
        <span class="ml-1 text-xs opacity-70">
          {{
            tab.key === 'all'
              ? todos.filter((t) => t.status !== 'COMPLETED').length
              : todos.filter(
                  (t) => t.scopeType === tab.key.toUpperCase() && t.status !== 'COMPLETED',
                ).length
          }}
        </span>
      </button>
    </div>

    <!-- ガントビュー（ページ内表示） -->
    <DashboardWidgetCard v-if="viewMode === 'gantt'" :scrollable="false">
      <div
        v-if="ganttScopesLoadFailed"
        role="alert"
        class="mb-3 flex flex-wrap items-center justify-between gap-2 text-sm text-red-600 dark:text-red-400"
        data-testid="my-todo-gantt-scopes-error"
      >
        <span>{{ t('todo_page.gantt.scopes_failed') }}</span>
        <Button
          :label="t('loadErrorState.retry')"
          icon="pi pi-refresh"
          severity="secondary"
          size="small"
          outlined
          data-testid="my-todo-gantt-scopes-retry"
          @click="ensureGanttScopes"
        />
      </div>
      <div v-if="ganttLoading" class="space-y-3">
        <Skeleton v-for="i in 5" :key="i" height="2rem" />
      </div>
      <DashboardErrorState
        v-else-if="ganttLoadError"
        :error="ganttLoadError"
        show-retry
        testid="my-todo-gantt-error"
        @retry="openGantt"
      />
      <Transition v-else name="fade">
        <TodoGanttView
          :key="ganttKey"
          :todos="ganttTodos"
          :from-date="ganttFromDate"
          :to-date="ganttToDate"
          :current-year="ganttYear"
          :current-month="ganttMonth"
          @todo-click="(id) => router.push(ganttTodoDetailPath(id))"
          @prev-month="ganttPrevMonth"
          @next-month="ganttNextMonth"
        />
      </Transition>
    </DashboardWidgetCard>

    <PageLoading v-else-if="loading" />

    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      show-retry
      testid="my-todo-load-error"
      @retry="load()"
    />

    <TodoListView
      v-else-if="viewMode === 'list'"
      :list-groups="listGroups"
      :scope-display-name="scopeDisplayName"
      :scope-color="scopeColor"
      :format-date="formatDate"
      :is-overdue="isOverdue"
      @change-status="changeStatus"
      @delete-todo="deleteTodo"
    />

    <TodoKanbanView
      v-else
      :kanban-cols="kanbanCols"
      :scope-display-name="scopeDisplayName"
      :scope-color="scopeColor"
      :format-date="formatDate"
      :is-overdue="isOverdue"
      @change-status="changeStatus"
      @create="showCreateDialog = true"
    />

    <TodoCreateDialog v-model:visible="showCreateDialog" @created="load()" />
  </div>
</template>

<style scoped>
.fade-enter-active,
.fade-leave-active {
  transition: opacity 0.25s ease;
}
.fade-enter-from,
.fade-leave-to {
  opacity: 0;
}
</style>
