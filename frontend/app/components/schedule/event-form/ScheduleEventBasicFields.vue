<script setup lang="ts">
import type { ScheduleEventFormState, TimeHistoryEntry, TimeOption } from './types'

defineProps<{
  fieldErrors: Record<string, string>
  isPersonalScope: boolean
  timeHistory: TimeHistoryEntry[]
  timeOptions: TimeOption[]
}>()

const form = defineModel<ScheduleEventFormState>('form', { required: true })
const startDateValidation = useDatePickerManualValidation('yy/mm/dd')
const endDateValidation = useDatePickerManualValidation('yy/mm/dd')

watch(form, () => {
  startDateValidation.reset()
  endDateValidation.reset()
})

defineExpose({
  hasInvalidDateInput: () => startDateValidation.invalid.value || endDateValidation.invalid.value,
})
</script>

<template>
  <div>
    <label class="mb-1 block text-sm font-medium"
      >{{ $t('schedule.form.title') }} <span class="text-red-500">*</span></label
    >
    <InputText
      v-model="form.title"
      data-testid="schedule-title"
      class="w-full"
      :class="{ 'p-invalid': fieldErrors.title }"
    />
    <small v-if="fieldErrors.title" class="text-red-500">{{ fieldErrors.title }}</small>
  </div>
  <div class="flex items-center gap-4">
    <div v-if="!isPersonalScope" class="flex items-center gap-2">
      <Checkbox v-model="form.attendanceRequired" input-id="attendance-required" :binary="true" />
      <label for="attendance-required" class="text-sm cursor-pointer">{{ $t('schedule.form.attendanceRequired') }}</label>
    </div>
    <div class="flex items-center gap-2">
      <ToggleSwitch v-model="form.allDay" />
      <label class="text-sm">{{ $t('schedule.form.allDay') }}</label>
    </div>
  </div>
  <!-- よく使う時間（履歴クイック選択） -->
  <div v-if="timeHistory.length > 0 && !form.allDay" class="flex flex-wrap gap-1.5 mb-1">
    <span class="text-xs text-surface-400 self-center">{{ $t('schedule.form.history') }}</span>
    <button
      v-for="h in timeHistory"
      :key="`${h.startTime}-${h.endTime}`"
      type="button"
      class="text-xs px-2 py-0.5 rounded-full bg-surface-100 hover:bg-surface-200 dark:bg-surface-700 dark:hover:bg-surface-600 border border-surface-200 dark:border-surface-600"
      @click="form.startTime = h.startTime; form.endTime = h.endTime"
    >
      {{ h.startTime }}〜{{ h.endTime }}
    </button>
  </div>
  <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
    <div>
      <label for="schedule-start-date" class="mb-1 block text-sm font-medium">{{ $t('schedule.form.startDate') }}</label>
      <DatePicker
        v-model="form.startDate"
        input-id="schedule-start-date"
        date-format="yy/mm/dd"
        class="w-full [&_.p-datepicker-dropdown]:min-h-11 [&_.p-datepicker-dropdown]:min-w-11 [&_input]:min-h-11"
        show-icon
        :invalid="startDateValidation.invalid.value || !!fieldErrors.startAt"
        v-on="startDateValidation.listeners"
      />
      <small v-if="startDateValidation.invalid.value" class="mt-1 block text-sm text-red-600" role="alert">
        {{ $t('common.dateInputInvalid') }}
      </small>
      <small
        v-else-if="fieldErrors.startAt"
        class="mt-1 block text-sm text-red-600"
        role="alert"
        data-testid="schedule-start-date-error"
      >
        {{ fieldErrors.startAt }}
      </small>
    </div>
    <div v-if="!form.allDay">
      <label class="mb-1 block text-sm font-medium">{{ $t('schedule.form.startTime') }}</label>
      <Select
        v-model="form.startTime"
        :options="timeOptions"
        option-label="label"
        option-value="value"
        filter
        class="w-full"
      />
    </div>
  </div>
  <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
    <div>
      <label for="schedule-end-date" class="mb-1 block text-sm font-medium">{{ $t('schedule.form.endDate') }}</label>
      <DatePicker
        v-model="form.endDate"
        input-id="schedule-end-date"
        date-format="yy/mm/dd"
        class="w-full [&_.p-datepicker-dropdown]:min-h-11 [&_.p-datepicker-dropdown]:min-w-11 [&_input]:min-h-11"
        show-icon
        :invalid="endDateValidation.invalid.value || !!fieldErrors.endAt"
        v-on="endDateValidation.listeners"
      />
      <small v-if="endDateValidation.invalid.value" class="mt-1 block text-sm text-red-600" role="alert">
        {{ $t('common.dateInputInvalid') }}
      </small>
      <small
        v-else-if="fieldErrors.endAt"
        class="mt-1 block text-sm text-red-600"
        role="alert"
        data-testid="schedule-end-date-error"
      >
        {{ fieldErrors.endAt }}
      </small>
    </div>
    <div v-if="!form.allDay">
      <label class="mb-1 block text-sm font-medium">{{ $t('schedule.form.endTime') }}</label>
      <Select
        v-model="form.endTime"
        :options="timeOptions"
        option-label="label"
        option-value="value"
        filter
        class="w-full"
      />
    </div>
  </div>
  <div>
    <label class="mb-1 block text-sm font-medium">{{ $t('schedule.form.location') }}</label>
    <InputText v-model="form.location" class="w-full" :placeholder="$t('schedule.form.locationPlaceholder')" />
  </div>
</template>
