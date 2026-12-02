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
  { showTime = false, timeOnly = false }: { showTime?: boolean; timeOnly?: boolean } = {},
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
      invalid.value = !isAcceptedDatePickerManualInput(event)
        || (text !== '' && !pattern.test(normalizeManualDateInput(text, timeOnly ? '' : dateFormat).trim()))
    },
    blur(event: DatePickerBlurEvent) {
      keepInvalidDatePickerText(event, invalid.value)
    },
    'update:modelValue': reset,
  }

  return { invalid, listeners, reset }
}
