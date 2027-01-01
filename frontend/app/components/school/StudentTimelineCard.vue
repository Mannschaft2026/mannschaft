<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import { computed } from 'vue'
import type { components } from '~/types/generated'

const props = defineProps<{
  timeline: components['schemas']['StudentTimelineResponse']
}>()

const { t, locale } = useI18n()
const periods = computed(() => props.timeline.periods ?? [])
type PeriodStatus = components['schemas']['PeriodAttendanceResponse']['status']

function statusClass(status: PeriodStatus): string {
  switch (status) {
    case 'ATTENDING':
      return 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300 border-green-200 dark:border-green-800'
    case 'PARTIAL':
      return 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300 border-yellow-200 dark:border-yellow-800'
    case 'ABSENT':
      return 'bg-red-100 text-red-700 dark:bg-red-900 dark:text-red-300 border-red-200 dark:border-red-800'
    case 'UNDECIDED':
    default:
      return 'bg-surface-100 text-surface-500 dark:bg-surface-800 dark:text-surface-400 border-surface-200 dark:border-surface-700'
  }
}
</script>

<template>
  <div class="student-timeline-card rounded-lg border border-surface-200 dark:border-surface-700 bg-surface-0 dark:bg-surface-900">
    <!-- 本人タイムライン API は時限記録のみを返すため、日次状態は表示しない。 -->
    <div class="px-4 py-3 border-b border-surface-200 dark:border-surface-700">
      <div class="text-xs text-surface-500 mb-0.5">
        {{ $t('school.timeline.date') }}
      </div>
      <div class="font-semibold text-surface-800 dark:text-surface-100">
        {{ formatNumericLocalDate(timeline.attendanceDate, locale) }}
      </div>
    </div>

    <!-- 時限別ステータス -->
    <div class="p-4">
      <div class="text-xs text-surface-500 mb-3">
        {{ $t('school.timeline.periodStatus') }}
      </div>

      <div v-if="periods.length === 0" class="text-center text-surface-400 text-sm py-4">
        {{ $t('school.timeline.noPeriods') }}
      </div>

      <div v-else class="flex flex-wrap gap-2">
        <div
          v-for="period in periods"
          :key="period.periodNumber"
          class="flex flex-col items-center rounded-lg border p-2 min-w-[60px]"
          :class="statusClass(period.status)"
        >
          <div class="text-xs font-bold mb-1">
            {{ period.periodNumber }}
          </div>
          <div v-if="period.status" class="text-xs font-medium text-center leading-tight">
            {{ t(`school.attendance.status.${period.status}`) }}
          </div>
          <div
            v-if="period.comment"
            class="text-xs mt-1 opacity-75 max-w-[80px] truncate"
            :title="period.comment"
          >
            {{ period.comment }}
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
