import type { DatePickerBlurEvent, DatePickerPassThroughOptions } from 'primevue/datepicker'
import {
  isAcceptedDatePickerManualInput,
  keepInvalidDatePickerText,
  normalizeManualDateInput,
} from '~/utils/primevueDatePickerManualInput'

const EDITABLE_DATE_PATTERNS = {
  'yy/mm/dd': '\\d{4}/\\d{1,2}/\\d{1,2}',
  'yy-mm-dd': '\\d{4}-\\d{1,2}-\\d{1,2}',
  'mm/dd/yy': '\\d{1,2}/\\d{1,2}/\\d{4}',
}

type EditableDateFormat = keyof typeof EDITABLE_DATE_PATTERNS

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
  const date = EDITABLE_DATE_PATTERNS[dateFormat]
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

/** PrimeVue のラッパーではなく実際のテキスト欄にエラーの説明を関連付ける。 */
export function datePickerInputDescription(errorId: string): DatePickerPassThroughOptions {
  return { pcInputText: { root: { 'aria-describedby': errorId } } }
}
