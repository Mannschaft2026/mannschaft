<script setup lang="ts">
/**
 * 詳細を閲覧できない人向けの入口カード（名前・サポーター申請・申請状態。CMP-261010-1128 AC-1128-30・32）。
 * 表示だけを持つ。判定と要求は useSupporterEntry、出し分けは ScopeDeniedEntry。
 */
import type { SupporterFollowStatus } from '~/composables/useSupporterEntry'

defineProps<{
  name: string
  followStatus: SupporterFollowStatus
  submitting: boolean
  messageKey: string | null
}>()

defineEmits<{ apply: [], cancel: [], refresh: [] }>()

const { t } = useI18n()

const heading = ref<HTMLElement | null>(null)
const statusText = ref<HTMLElement | null>(null)

/** 操作で押したボタンが消えた後のフォーカス先（出し分けの ScopeDeniedEntry が呼ぶ）。 */
defineExpose({
  focusHeading: () => heading.value?.focus(),
  focusStatus: () => statusText.value?.focus(),
})
</script>

<template>
  <div
    class="mx-auto max-w-2xl p-6 text-center"
    data-testid="supporter-entry-card"
  >
    <i class="pi pi-heart text-4xl text-primary-500" aria-hidden="true" />
    <h2 ref="heading" tabindex="-1" class="mt-4 break-words text-xl font-bold text-surface-800 dark:text-surface-100">
      {{ name }}
    </h2>
    <p class="mt-2 text-lg font-medium text-surface-700 dark:text-surface-200">
      {{ t('common.supporterEntry.title') }}
    </p>
    <p class="mt-1 text-sm text-surface-500">
      {{ t('common.supporterEntry.description') }}
    </p>

    <p
      v-if="messageKey"
      class="mt-3 text-sm text-red-600 dark:text-red-400"
      role="alert"
      data-testid="supporter-entry-message"
    >
      {{ t(messageKey) }}
    </p>

    <div class="mt-4 flex flex-col items-center gap-2">
      <Button
        v-if="followStatus === 'NONE'"
        class="min-h-11"
        icon="pi pi-heart"
        :label="t('common.supporterEntry.apply')"
        :loading="submitting"
        :disabled="submitting"
        data-testid="supporter-entry-apply"
        @click="$emit('apply')"
      />

      <!-- live region は文言の差し込みより前から置く（一緒に差し込むと読み上げない支援技術がある） -->
      <div role="status">
        <p
          v-if="followStatus === 'PENDING'"
          ref="statusText"
          tabindex="-1"
          class="text-sm font-medium text-surface-600 dark:text-surface-300"
          data-testid="supporter-entry-status"
        >
          {{ t('common.supporterEntry.statusPending') }}
        </p>
      </div>

      <template v-if="followStatus !== 'NONE'">
        <div class="flex flex-wrap justify-center gap-2">
          <Button
            v-if="followStatus === 'PENDING'"
            class="min-h-11"
            severity="secondary"
            outlined
            :label="t('common.supporterEntry.cancel')"
            :disabled="submitting"
            data-testid="supporter-entry-cancel"
            @click="$emit('cancel')"
          />
          <Button
            class="min-h-11"
            icon="pi pi-refresh"
            text
            :label="t('common.supporterEntry.refresh')"
            :disabled="submitting"
            data-testid="supporter-entry-refresh"
            @click="$emit('refresh')"
          />
        </div>
      </template>
    </div>
  </div>
</template>
