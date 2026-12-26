<script setup lang="ts">
import type { SystemAdminDashboardSummary } from '~/composables/useAdminDashboardApi'

const props = defineProps<{
  stats: SystemAdminDashboardSummary | null
}>()

const isAlert = computed(() => (props.stats?.openFeedbacks ?? 0) > 0)
</script>

<template>
  <section class="mb-6" data-testid="system-admin-feedback-kpi">
    <h2
      class="mb-3 flex items-center gap-2 text-sm font-semibold uppercase tracking-wider text-surface-400"
    >
      <i class="pi pi-inbox" />{{ $t('feedback.kpi.title') }}
    </h2>
    <div class="grid grid-cols-2 gap-3 sm:grid-cols-4">
      <NuxtLink
        to="/system-admin/feedbacks"
        class="flex flex-col rounded-xl border border-surface-300 bg-surface-0 p-4 transition-all hover:shadow-md dark:border-surface-600 dark:bg-surface-800"
        :class="
          isAlert
            ? 'border-orange-200 bg-orange-50 dark:border-orange-800 dark:bg-orange-900/20'
            : ''
        "
      >
        <span class="mb-1 text-xs text-surface-500">{{ $t('feedback.kpi.open') }}</span>
        <span
          class="text-2xl font-bold"
          :class="isAlert ? 'text-orange-600' : 'text-surface-700 dark:text-surface-200'"
          data-testid="system-admin-feedback-kpi-count"
        >
          {{ stats?.openFeedbacks ?? '-' }}
        </span>
      </NuxtLink>
    </div>
  </section>
</template>
