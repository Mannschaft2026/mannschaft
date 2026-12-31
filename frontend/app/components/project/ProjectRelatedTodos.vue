<script setup lang="ts">
import type { TodoResponse } from '~/types/todo'

/** チーム・組織のプロジェクト詳細の「関連タスク」欄。見られない・取得失敗・0件を区別して出す。 */
defineProps<{
  todos: TodoResponse[]
  loading: boolean
  error: unknown
  denied: boolean
  /** TODO 詳細の URL の、TODO の番号より前 */
  todosPath: string
}>()

const emit = defineEmits<{ retry: [] }>()
</script>

<template>
  <div data-testid="project-related-todos">
    <h2 class="mb-2 text-lg font-semibold">{{ $t('project.related_tasks') }}</h2>
    <Skeleton v-if="loading" height="3rem" />
    <DashboardEmptyState
      v-else-if="denied"
      icon="pi pi-lock"
      :message="$t('schedule.gantt_denied')"
      data-testid="project-related-todos-denied"
    />
    <DashboardErrorState
      v-else-if="error"
      :error="error"
      show-retry
      testid="project-related-todos-error"
      @retry="emit('retry')"
    />
    <div v-else-if="todos.length === 0" class="py-4 text-center text-surface-400">
      {{ $t('project.no_related_tasks') }}
    </div>
    <div v-else class="flex flex-col gap-1">
      <ProjectRelatedTodoRow
        v-for="todo in todos"
        :key="todo.id"
        :todo="todo"
        :todo-href="`${todosPath}/${todo.id}`"
      />
    </div>
  </div>
</template>
