<script setup lang="ts">
import type { AttendanceMode } from '~/types/event'

const props = defineProps<{
  modelValue: AttendanceMode
  disabled?: boolean
}>()

const emit = defineEmits<{
  'update:modelValue': [value: AttendanceMode]
}>()

const { t } = useI18n()

const options = computed<{ label: string; value: AttendanceMode; icon: string; description: string }[]>(() => [
  {
    label: t('event.attendanceMode.none'),
    value: 'NONE',
    icon: 'pi pi-users',
    description: t('event.attendanceMode.noneDesc'),
  },
  {
    label: t('event.attendanceMode.rsvp'),
    value: 'RSVP',
    icon: 'pi pi-check-circle',
    description: t('event.attendanceMode.rsvpDesc'),
  },
  {
    label: t('event.attendanceMode.registration'),
    value: 'REGISTRATION',
    icon: 'pi pi-user-plus',
    description: t('event.attendanceMode.registrationDesc'),
  },
])

function select(value: AttendanceMode) {
  if (!props.disabled) {
    emit('update:modelValue', value)
  }
}
</script>

<template>
  <div class="flex flex-col gap-2">
    <label class="mb-1 block text-sm font-medium">{{ $t('event.attendanceMode.label') }}</label>
    <div class="flex flex-col gap-2 sm:flex-row">
      <button
        v-for="opt in options"
        :key="opt.value"
        type="button"
        class="flex flex-1 cursor-pointer items-center gap-3 rounded-lg border p-3 text-left transition-colors"
        :class="[
          modelValue === opt.value
            ? 'border-primary bg-primary/5 text-primary dark:bg-primary/10'
            : 'border-surface-300 hover:border-primary/50 dark:border-surface-600',
          disabled ? 'cursor-not-allowed opacity-60' : '',
        ]"
        :aria-checked="modelValue === opt.value"
        role="radio"
        :disabled="disabled"
        @click="select(opt.value)"
      >
        <i
          :class="[
            opt.icon,
            'text-xl',
            modelValue === opt.value ? 'text-primary' : 'text-surface-500',
          ]"
        />
        <div>
          <p class="text-sm font-medium">{{ opt.label }}</p>
          <p class="text-xs text-surface-500">{{ opt.description }}</p>
        </div>
      </button>
    </div>
  </div>
</template>
