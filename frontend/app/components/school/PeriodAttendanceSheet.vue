<script setup lang="ts">
import type { AttendanceStatus, PeriodAttendanceEntry, PeriodAttendanceResponse } from '~/types/school'

interface PeriodEntry extends PeriodAttendanceEntry {
  displayName: string
  dailyStatus: AttendanceStatus | null
  previousPeriodStatus?: AttendanceStatus
  latestRecord?: PeriodAttendanceResponse | null
  unrecorded?: boolean
}

const props = defineProps<{
  entries: PeriodEntry[]
  periodNumber: number
  date: string
  readonly?: boolean
}>()

const emit = defineEmits<{
  change: [entries: PeriodEntry[]]
  touch: [studentUserId: number]
}>()

const { t } = useI18n()

const STATUS_OPTIONS = [
  { value: 'ATTENDING', label: () => t('school.attendance.status.ATTENDING') },
  { value: 'PARTIAL', label: () => t('school.attendance.status.PARTIAL') },
  { value: 'ABSENT', label: () => t('school.attendance.status.ABSENT') },
  { value: 'UNDECIDED', label: () => t('school.attendance.status.UNDECIDED') },
]

function updateEntry(index: number, patch: Partial<PeriodEntry>): void {
  if (props.readonly) return
  const updated = props.entries.map((e, i) => (i === index ? { ...e, ...patch } : e))
  emit('change', updated)
  emit('touch', props.entries[index]!.studentUserId)
}

function statusLabel(status: AttendanceStatus | null | undefined): string {
  if (!status) return '—'
  return t(`school.attendance.status.${status}`)
}
</script>

<template>
  <div class="period-attendance-sheet">
    <div v-if="entries.length === 0" class="text-center text-surface-400 py-8">
      {{ $t('school.attendance.dailyRollCall.noStudents') }}
    </div>

    <div v-else class="flex flex-col gap-3">
      <div
        v-for="(entry, index) in entries"
        :key="entry.studentUserId"
        :data-testid="'period-row-' + entry.studentUserId"
        :data-status="entry.status"
        class="rounded-lg border border-surface-200 dark:border-surface-700 bg-surface-0 dark:bg-surface-900 p-4"
      >
        <div class="flex items-start justify-between mb-2">
          <div>
            <span class="font-semibold text-surface-800 dark:text-surface-100">
              {{ entry.displayName }}
            </span>
            <span v-if="entry.unrecorded" class="ml-2 rounded bg-surface-100 px-2 py-0.5 text-xs text-surface-500 dark:bg-surface-800 dark:text-surface-300" :data-testid="'period-row-' + entry.studentUserId + '-unrecorded'">
              {{ $t('school.attendance.startCandidates.unrecorded') }}
            </span>
            <div class="flex gap-3 mt-1 text-xs text-surface-500">
              <span>{{ $t('school.attendance.label.dailyStatus') }}: {{ statusLabel(entry.dailyStatus) }}</span>
              <span v-if="entry.previousPeriodStatus">
                {{ $t('school.attendance.period.previousStatus') }}: {{ statusLabel(entry.previousPeriodStatus) }}
              </span>
            </div>
          </div>
          <div class="flex gap-1 flex-wrap justify-end">
            <button
              v-for="opt in STATUS_OPTIONS"
              :key="opt.value"
              type="button"
              :disabled="readonly"
              :data-testid="'period-row-' + entry.studentUserId + '-' + opt.value.toLowerCase()"
              class="px-2 py-1 rounded text-xs font-medium transition-colors"
              :class="
                entry.status === opt.value
                  ? 'bg-primary-500 text-white'
                  : 'bg-surface-100 dark:bg-surface-800 text-surface-600 dark:text-surface-300 hover:bg-surface-200 dark:hover:bg-surface-700'
              "
              @click="updateEntry(index, { status: opt.value as PeriodAttendanceEntry['status'] })"
            >
              {{ opt.label() }}
            </button>
          </div>
        </div>

        <div class="mt-2">
          <InputText
            :disabled="readonly"
            :model-value="entry.comment ?? ''"
            :placeholder="$t('school.attendance.label.comment')"
            class="w-full text-sm"
            @update:model-value="(v) => updateEntry(index, { comment: v || undefined })"
          />
        </div>
        <div v-if="entry.latestRecord" class="mt-3 rounded bg-amber-50 p-2 text-xs text-amber-900" :data-testid="'period-row-' + entry.studentUserId + '-latest'">
          {{ $t('school.attendance.startCandidates.latestRecord') }}:
          {{ statusLabel(entry.latestRecord.status) }}
          <template v-if="entry.latestRecord.lateMinutes != null"> / {{ $t('school.attendance.period.lateMinutes', { minutes: entry.latestRecord.lateMinutes }) }}</template>
          <template v-if="entry.latestRecord.comment"> / {{ entry.latestRecord.comment }}</template>
        </div>
      </div>
    </div>
  </div>
</template>
