import { mountSuspended } from '@nuxt/test-utils/runtime'
import { describe, expect, it } from 'vitest'
import { nextTick } from 'vue'
import DatePicker from 'primevue/datepicker'
import ScheduleKeepConvertDialog from './ScheduleKeepConvertDialog.vue'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'

applyDatePickerManualInputFix(DatePicker)

async function mountDialog() {
  const wrapper = await mountSuspended(ScheduleKeepConvertDialog, { props: { visible: true } })
  const toggle = document.querySelector<HTMLButtonElement>('[data-testid="schedule-keep-convert-time-toggle"]')
  expect(toggle).not.toBeNull()
  toggle!.click()
  await nextTick()
  const pickers = wrapper.findAllComponents(DatePicker)
  const calendar = pickers.find(picker => picker.props('inline'))!
  const time = pickers.find(picker => picker.props('timeOnly'))!
  const day = calendar.get('td[data-p-today="true"] span')
  return { wrapper, day, time }
}

describe('CMP-260910-1557 キープの日時選択', () => {
  it.each([
    ['17:', false],
    ['17:', true],
    ['17:301', true],
    ['24:00', true],
  ])('無効な時刻 %s では、日付をクリックしても確定しない（離脱: %s）', async (typed, blur) => {
    const { wrapper, day, time } = await mountDialog()
    try {
      const input = time.get('input')
      await input.trigger('focus')
      await input.setValue('17:30')
      expect((time.props('modelValue') as Date).getHours()).toBe(17)
      await input.setValue(typed)
      if (blur) await input.trigger('blur')
      await nextTick()
      expect(input.element.value).toBe(typed)
      await day.trigger('click')
      expect(wrapper.emitted('select')).toBeUndefined()
      expect(wrapper.emitted('update:visible')).toBeUndefined()
      const alert = input.element.closest('[role="dialog"]')?.querySelector('[role="alert"]')
      expect(alert?.textContent?.trim()).toBe('Enter a valid time.')
    } finally {
      wrapper.unmount()
    }
  })

  it.each([
    ['００:００', false],
    ['', true],
  ])('無効な時刻を %s に修正すると、日付を確定できる（終日: %s）', async (typed, allDay) => {
    const { wrapper, day, time } = await mountDialog()
    try {
      const input = time.get('input')
      await input.setValue('17:30')
      await input.setValue('17:')
      await input.setValue(typed)
      await input.trigger('blur')
      await day.trigger('click')
      expect(wrapper.emitted('select')).toEqual([[{
        startAt: expect.stringMatching(/^\d{4}-\d{2}-\d{2}T00:00:00$/),
        allDay,
      }]])
      expect(wrapper.emitted('update:visible')).toEqual([[false]])
    } finally {
      wrapper.unmount()
    }
  })
})
