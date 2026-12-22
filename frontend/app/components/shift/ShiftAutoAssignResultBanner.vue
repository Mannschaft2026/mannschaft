<template>
  <div
    v-if="pendingRun"
    class="sticky top-0 z-40 bg-red-600 text-white px-4 py-3 flex flex-wrap items-center justify-between gap-2 shadow-md"
  >
    <div class="flex items-center gap-2">
      <i class="pi pi-exclamation-triangle text-yellow-300" />
      <span class="text-sm font-medium">{{ $t(pendingRun.status === 'CONFIRMED' ? 'shift.visualReview.resume' : 'shift.autoAssign.resultBanner') }}</span>
      <span class="text-xs text-red-200">
        {{ $t('shift.autoAssign.slotsFilled', { filled: pendingRun.slotsFilled, total: pendingRun.slotsTotal }) }}
      </span>
      <span v-if="(pendingRun.warnings?.length ?? 0) > 0" class="text-xs text-yellow-300">
        {{ $t('shift.autoAssign.warnings', { count: pendingRun.warnings?.length ?? 0 }) }}
      </span>
    </div>
    <div class="flex items-center gap-2 flex-shrink-0">
      <Button
        :label="$t(pendingRun.status === 'CONFIRMED' ? 'shift.visualReview.confirmRemaining' : 'shift.visualReview.title')"
        :disabled="busy"
        data-testid="auto-assign-review-button"
        size="small"
        severity="contrast"
        outlined
        @click="$emit('review')"
      />
      <Button
        size="small"
        :label="$t('shift.autoAssign.revoke')"
        :disabled="busy"
        data-testid="auto-assign-discard-button"
        severity="danger"
        text
        class="!text-white hover:!text-red-200"
        @click="$emit('revoke')"
      />
    </div>
  </div>
</template>

<script setup lang="ts">
import type { AssignmentRun } from '~/types/shift'

defineProps<{ pendingRun: AssignmentRun | null; busy: boolean }>()

defineEmits<{
  review: []
  revoke: []
}>()
</script>
