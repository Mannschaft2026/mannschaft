<script setup lang="ts">
import type { AuthoringCandidates } from '~/composables/useShiftAuthoringCandidates'
import { preferenceToI18nKey } from '~/utils/shiftPreference'
import type { ShiftPreference } from '~/types/shift'

defineProps<{
  candidates: NonNullable<AuthoringCandidates['candidates']>
  loading: boolean
  error?: unknown
}>()
const emit = defineEmits<{ retry: [] }>()
const { t } = useI18n()
const { formatTimeRange } = useDatetime()
function preferenceLabel(value: string | null | undefined): string {
  return value ? t(preferenceToI18nKey(value as ShiftPreference)) : t('shift.authoring.unset')
}
</script>

<template>
  <div data-testid="shift-authoring-candidates" :data-state="loading ? 'loading' : error !== undefined ? 'error' : candidates.length === 0 ? 'empty' : 'loaded'">
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="error !== undefined" :error="error" :show-retry="true" testid="candidate-error" @retry="emit('retry')" />
    <DashboardEmptyState v-else-if="candidates.length === 0" :message="t('shift.authoring.empty')" />
    <div v-else class="grid min-w-0 gap-3 md:grid-cols-2 xl:grid-cols-3">
      <article v-for="candidate in candidates" :key="candidate.userId" :data-testid="`shift-authoring-candidate-${candidate.userId}`" class="min-w-0 border-b border-surface-200 pb-3 [overflow-wrap:anywhere] dark:border-surface-700">
        <h3 class="font-semibold">{{ candidate.displayName ?? t('shift.requests.unknownMember') }}</h3>
        <dl class="space-y-2 text-sm">
          <div>
            <dt class="text-surface-500">{{ t('shift.authoring.slots') }}</dt>
            <dd v-if="!candidate.slotPreferences?.length">{{ t('shift.authoring.unset') }}</dd>
            <dd v-for="slot in candidate.slotPreferences" :key="slot.slotId">
              {{ formatTimeRange(slot.startTime, slot.endTime) }}
              <span v-if="slot.endsNextDay" data-testid="candidate-next-day">{{ t('shift.authoring.nextDay') }}</span>
              · {{ preferenceLabel(slot.preference) }}
              <p v-if="slot.note" class="whitespace-pre-wrap">{{ slot.note }}</p>
            </dd>
          </div>
          <div>
            <dt class="text-surface-500">{{ t('shift.authoring.day') }}</dt>
            <dd>{{ preferenceLabel(candidate.dayPreference?.preference) }}</dd>
            <dd v-if="candidate.dayPreference?.note" class="whitespace-pre-wrap">{{ candidate.dayPreference.note }}</dd>
          </div>
          <div>
            <dt class="text-surface-500">{{ t('shift.authoring.default') }}</dt>
            <dd v-if="candidate.defaultAvailability">
              {{ candidate.defaultAvailability.startTime?.slice(0, 5) === '00:00' && candidate.defaultAvailability.endTime?.slice(0, 5) === '23:59' ? t('shift.authoring.allDay') : formatTimeRange(candidate.defaultAvailability.startTime, candidate.defaultAvailability.endTime) }}
              · {{ preferenceLabel(candidate.defaultAvailability.preference) }}
              <p v-if="candidate.defaultAvailability.note" class="whitespace-pre-wrap">{{ candidate.defaultAvailability.note }}</p>
            </dd>
            <dd v-else>{{ t('shift.authoring.unset') }}</dd>
          </div>
        </dl>
      </article>
    </div>
  </div>
</template>
