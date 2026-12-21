<script setup lang="ts">
import { computed } from 'vue'
import { ABSENCE_REASONS } from '~/constants/absenceReason'
import type { DailyAttendanceResponse, DailyRollCallEntry } from '~/types/school'

interface StudentEntry extends DailyRollCallEntry {
  displayName: string
  latestRecord?: DailyAttendanceResponse | null
  unrecorded?: boolean
}

const props = defineProps<{
  entries: StudentEntry[]
  date: string
  readonly?: boolean
}>()

const emit = defineEmits<{
  change: [entries: StudentEntry[]]
  touch: [studentUserId: number]
}>()

const { t } = useI18n()

const STATUS_OPTIONS = [
  { value: 'ATTENDING', label: () => t('school.attendance.status.ATTENDING') },
  { value: 'PARTIAL', label: () => t('school.attendance.status.PARTIAL') },
  { value: 'ABSENT', label: () => t('school.attendance.status.ABSENT') },
  { value: 'UNDECIDED', label: () => t('school.attendance.status.UNDECIDED') },
]

const REASON_OPTIONS = computed(() =>
  ABSENCE_REASONS.map((value) => ({
    value,
    label: t(`school.attendance.absenceReason.${value}`),
  })),
)

function updateEntry(index: number, patch: Partial<StudentEntry>): void {
  if (props.readonly) return
  const updated = props.entries.map((e, i) => (i === index ? { ...e, ...patch } : e))
  emit('change', updated)
  emit('touch', props.entries[index]!.studentUserId)
}

function needsReason(status: StudentEntry['status']): boolean {
  return status === 'ABSENT' || status === 'PARTIAL'
}

function changeStatus(index: number, status: StudentEntry['status']): void {
  if (needsReason(status)) {
    updateEntry(index, { status })
  } else {
    updateEntry(index, { status, absenceReason: undefined })
  }
}

function needsTimes(entry: StudentEntry): boolean {
  return entry.status === 'PARTIAL'
}
</script>

<template>
  <div class="daily-roll-call-sheet">
    <div v-if="entries.length === 0" class="text-center text-surface-400 py-8">
      {{ $t('school.attendance.dailyRollCall.noStudents') }}
    </div>

    <div v-else class="flex flex-col gap-3">
      <div
        v-for="(entry, index) in entries"
        :key="entry.studentUserId"
        class="rounded-lg border border-surface-200 dark:border-surface-700 bg-surface-0 dark:bg-surface-900 p-4"
        :data-testid="'roll-call-row-' + entry.studentUserId"
        :data-status="entry.status"
      >
        <div class="flex items-center justify-between mb-3">
          <span class="font-semibold text-surface-800 dark:text-surface-100">
            {{ entry.displayName }}
          </span>
          <span v-if="entry.unrecorded" class="ml-2 rounded bg-surface-100 px-2 py-0.5 text-xs text-surface-500 dark:bg-surface-800 dark:text-surface-300" :data-testid="'roll-call-row-' + entry.studentUserId + '-unrecorded'">
            {{ $t('school.attendance.startCandidates.unrecorded') }}
          </span>
          <div class="ml-auto flex gap-1">
            <button
              v-for="opt in STATUS_OPTIONS"
              :key="opt.value"
              type="button"
              :disabled="readonly"
              class="px-2 py-1 rounded text-xs font-medium transition-colors"
              :class="
                entry.status === opt.value
                  ? 'bg-primary-500 text-white'
                  : 'bg-surface-100 dark:bg-surface-800 text-surface-600 dark:text-surface-300 hover:bg-surface-200 dark:hover:bg-surface-700'
              "
              :data-testid="'roll-call-row-' + entry.studentUserId + '-' + opt.value.toLowerCase()"
              @click="changeStatus(index, opt.value as DailyRollCallEntry['status'])"
            >
              {{ opt.label() }}
            </button>
          </div>
        </div>

        <div v-if="needsReason(entry.status)" class="grid grid-cols-2 gap-2 mt-2">
          <div>
            <label class="text-xs text-surface-500 mb-1 block">
              {{ $t('school.attendance.label.reason') }}
            </label>
            <Select
              :disabled="readonly"
              :model-value="entry.absenceReason"
              :options="REASON_OPTIONS"
              option-label="label"
              option-value="value"
              :placeholder="$t('school.attendance.label.reason')"
              class="w-full text-sm"
              @update:model-value="(v) => updateEntry(index, { absenceReason: v })"
            />
          </div>

          <div v-if="needsTimes(entry)" class="flex gap-2">
            <div class="flex-1">
              <label class="text-xs text-surface-500 mb-1 block">
                {{ $t('school.attendance.dailyRollCall.arrivalTime') }}
              </label>
              <InputText
                :disabled="readonly"
                :model-value="entry.arrivalTime ?? ''"
                type="time"
                class="w-full text-sm"
                @update:model-value="(v) => updateEntry(index, { arrivalTime: v || undefined })"
              />
            </div>
            <div class="flex-1">
              <label class="text-xs text-surface-500 mb-1 block">
                {{ $t('school.attendance.dailyRollCall.leaveTime') }}
              </label>
              <InputText
                :disabled="readonly"
                :model-value="entry.leaveTime ?? ''"
                type="time"
                class="w-full text-sm"
                @update:model-value="(v) => updateEntry(index, { leaveTime: v || undefined })"
              />
            </div>
          </div>
        </div>

        <div class="mt-2">
          <InputText
            :disabled="readonly"
            :model-value="entry.comment ?? ''"
            :placeholder="$t('school.attendance.dailyRollCall.comment')"
            class="w-full text-sm"
            @update:model-value="(v) => updateEntry(index, { comment: v || undefined })"
          />
        </div>
        <div v-if="entry.latestRecord" class="mt-3 rounded bg-amber-50 p-2 text-xs text-amber-900" :data-testid="'roll-call-row-' + entry.studentUserId + '-latest'">
          {{ $t('school.attendance.startCandidates.latestRecord') }}:
          {{ $t(`school.attendance.status.${entry.latestRecord.status}`) }}
          <template v-if="entry.latestRecord.absenceReason"> / {{ $t(`school.attendance.absenceReason.${entry.latestRecord.absenceReason}`) }}</template>
          <template v-if="entry.latestRecord.arrivalTime"> / {{ entry.latestRecord.arrivalTime }}</template>
          <template v-if="entry.latestRecord.leaveTime"> - {{ entry.latestRecord.leaveTime }}</template>
          <template v-if="entry.latestRecord.comment"> / {{ entry.latestRecord.comment }}</template>
        </div>
      </div>
    </div>
  </div>
</template>
