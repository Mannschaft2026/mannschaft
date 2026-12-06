import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import DatePicker from 'primevue/datepicker'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import Page from './effort-records.vue'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'

applyDatePickerManualInputFix(DatePicker)

const { create } = vi.hoisted(() => ({ create: vi.fn() }))
const definition = {
  definitionUuid: '00000000-0000-4000-8000-000000000010',
  templateName: '計測',
  revision: 1,
  fields: [
    { fieldKey: 'on_date', label: '日付', type: 'DATE', required: true },
    { fieldKey: 'at_time', label: '日時', type: 'DATETIME' },
  ],
} as const
mockNuxtImport('useEffortRecordApi', () => () => ({
  create,
  listPresets: vi.fn().mockResolvedValue({ data: [definition] }),
  list: vi.fn().mockResolvedValue({ data: [] }),
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))

beforeEach(() => {
  create.mockReset().mockImplementation(async ({ values }) => ({
    data: { id: 'record-1', recordedOn: '2026-09-15', definition, values },
  }))
})

describe('CMP-260910-1557 頑張り記録の動的項目', () => {
  it('日時の入力途中は保存せず、明示消去後は以前の日時を送らない', async () => {
    const wrapper = await mountSuspended(Page, {
      global: { stubs: { PageHeader: true, Select: true } },
    })
    try {
      await flushPromises()
      await wrapper.get('#activity-field-on_date').setValue('2026/09/15')
      const datetime = wrapper.get('#activity-field-at_time')
      await datetime.setValue('2026/09/15 17:30')
      await datetime.setValue('2026/09/15 17:')
      await datetime.trigger('blur')
      await wrapper.get('[data-testid="effort-save"]').trigger('click')
      expect(create).not.toHaveBeenCalled()
      expect(datetime.element.closest('[data-testid="activity-custom-field"]')?.querySelector('[role="alert"]')?.textContent)
        .toBe('Enter a valid date and time.')
      await datetime.setValue('')
      await wrapper.get('[data-testid="effort-save"]').trigger('click')
      expect(create).toHaveBeenCalledExactlyOnceWith(
        expect.objectContaining({
          values: [{ fieldKey: 'on_date', value: '2026-09-15' }, { fieldKey: 'at_time', value: null }],
        }),
        expect.any(String),
      )
    } finally {
      wrapper.unmount()
    }
  })
})
