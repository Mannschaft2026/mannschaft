<script setup lang="ts">
const { t } = useI18n()

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  todoId: number
}>()

/** BE の PersonalMemoRequest の上限 */
const MEMO_MAX_LENGTH = 5000

const { session, onInput, retrySave, reload } = usePersonalMemoAutosave(() => ({ ...props }))
</script>

<template>
  <div class="space-y-2">
    <div class="flex items-center justify-between">
      <h3 class="font-semibold text-surface-800 dark:text-surface-100">
        {{ t('todo.enhancement.personal_memo.title') }}
      </h3>
      <!-- 保存ステータス -->
      <transition name="fade">
        <span v-if="session.saving" class="text-xs text-surface-400">
          {{ t('todo.enhancement.personal_memo.saving') }}
        </span>
        <span v-else-if="session.justSaved" class="text-xs text-green-500">
          <i class="pi pi-check mr-0.5" />{{ t('todo.enhancement.personal_memo.saved') }}
        </span>
      </transition>
    </div>

    <div v-if="session.loading">
      <Skeleton height="8rem" />
    </div>

    <!-- 取得できていないときに入力させると、保存済みのメモを上書きするため、入力欄を出さない -->
    <DashboardErrorState
      v-else-if="session.loadError"
      :error="session.loadError"
      show-retry
      testid="personal-memo-load-error"
      @retry="reload"
    />

    <template v-else>
      <textarea
        v-model="session.text"
        rows="6"
        :maxlength="MEMO_MAX_LENGTH"
        :placeholder="t('todo.enhancement.personal_memo.placeholder')"
        class="w-full resize-y rounded-lg border border-surface-300 bg-surface-0 p-3 text-sm focus:outline-none focus:ring-2 focus:ring-primary dark:border-surface-600 dark:bg-surface-800"
        data-testid="personal-memo-input"
        @input="onInput"
      />
      <div
        v-if="session.saveFailed"
        role="alert"
        class="flex flex-wrap items-center justify-between gap-2 text-sm text-red-600 dark:text-red-400"
        data-testid="personal-memo-save-error"
      >
        <span>{{ t('todo_page.memo.save_failed') }}</span>
        <Button
          :label="t('loadErrorState.retry')"
          icon="pi pi-refresh"
          severity="secondary"
          size="small"
          outlined
          data-testid="personal-memo-save-retry"
          @click="retrySave"
        />
      </div>
    </template>
  </div>
</template>

<style scoped>
.fade-enter-active,
.fade-leave-active {
  transition: opacity 0.3s ease;
}
.fade-enter-from,
.fade-leave-to {
  opacity: 0;
}
</style>
