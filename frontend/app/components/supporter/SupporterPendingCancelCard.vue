<script setup lang="ts">
/**
 * 入口の資格は無いが、本人の申請が承認待ちのときの取消カード（CMP-261010-1128 AC-1128-33b）。
 * 存在を新たに開示しないため、名前は受け取らず出さない。
 */
defineProps<{
  submitting: boolean
  messageKey: string | null
}>()

defineEmits<{ cancel: [] }>()

const { t } = useI18n()

const messageText = ref<HTMLElement | null>(null)

/** 申請の操作からこのカードに切り替わったときのフォーカス先。 */
defineExpose({ focusStatus: () => messageText.value?.focus() })
</script>

<template>
  <div
    class="mx-auto max-w-2xl p-6 text-center"
    data-testid="supporter-pending-cancel-card"
  >
    <i class="pi pi-clock text-4xl text-surface-400" aria-hidden="true" />
    <p ref="messageText" tabindex="-1" class="mt-4 text-sm text-surface-700 dark:text-surface-200">
      {{ t('common.supporterEntry.pendingCancelMessage') }}
    </p>

    <p
      v-if="messageKey"
      class="mt-3 text-sm text-red-600 dark:text-red-400"
      role="alert"
      data-testid="supporter-entry-message"
    >
      {{ t(messageKey) }}
    </p>

    <Button
      class="mt-4 min-h-11"
      severity="secondary"
      outlined
      :label="t('common.supporterEntry.cancel')"
      :disabled="submitting"
      :loading="submitting"
      data-testid="supporter-pending-cancel"
      @click="$emit('cancel')"
    />
  </div>
</template>
