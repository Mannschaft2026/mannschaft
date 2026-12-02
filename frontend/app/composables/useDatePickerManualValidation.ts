import type { DatePickerBlurEvent } from 'primevue/datepicker'
import {
  isAcceptedDatePickerManualInput,
  keepInvalidDatePickerText,
  normalizeManualDateInput,
} from '~/utils/primevueDatePickerManualInput'

type EditableDateFormat = 'yy/mm/dd' | 'yy-mm-dd'

/** 最後の手入力を検査し、以前の Date モデルをフォームから送信させない。 */
export function useDatePickerManualValidation(
  dateFormat: EditableDateFormat,
  { showTime = false, timeOnly = false, multiple = false }: {
    showTime?: boolean
    timeOnly?: boolean
    multiple?: boolean
  } = {},
) {
  const invalid = ref(false)
  const date = dateFormat === 'yy/mm/dd' ? '\\d{4}/\\d{1,2}/\\d{1,2}' : '\\d{4}-\\d{1,2}-\\d{1,2}'
  const time = '\\d{2}:\\d{2}'
  const pattern = new RegExp(`^${timeOnly ? time : date + (showTime ? `\\s+${time}` : '')}$`)

  function reset() {
    invalid.value = false
  }

  const listeners = {
    input(event: Event) {
      const text = (event.target as HTMLInputElement).value
      const normalized = normalizeManualDateInput(text, timeOnly ? '' : dateFormat, multiple ? 'multiple' : 'single')
      const dates = multiple ? normalized.split(',') : [normalized]
      invalid.value = !isAcceptedDatePickerManualInput(event)
        || (text !== '' && !dates.every(value => pattern.test(value.trim())))
    },
    blur(event: DatePickerBlurEvent) {
      keepInvalidDatePickerText(event, invalid.value)
    },
    'update:modelValue': reset,
  }

  return { invalid, listeners, reset }
}
