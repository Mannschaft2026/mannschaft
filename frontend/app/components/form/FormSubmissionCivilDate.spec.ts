import { describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import DatePicker from 'primevue/datepicker'
import FormSubmissionForm from './FormSubmissionForm.vue'
import { useAuthStore } from '~/stores/useAuthStore'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'

const { createSubmission } = vi.hoisted(() => ({ createSubmission: vi.fn() }))
mockNuxtImport('useFormApi', () => () => ({
  getTemplate: async () => ({ data: { fields: [{ id: 1, fieldKey: 'date', fieldType: 'DATE', isRequired: false }] } }),
  createSubmission,
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
applyDatePickerManualInputFix(DatePicker)

describe('CMP-260910-1557 FormSubmissionのLocalDate契約', () => {
  it.each(['Asia/Tokyo', 'America/Los_Angeles'])('プロフィールTZ=%sでも入力した暦日をそのまま送る', async (timezone) => {
    createSubmission.mockReset()
    createSubmission.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(FormSubmissionForm, {
      props: { scopeType: 'team', scopeId: '1', templateId: 1, visible: false },
      global: { stubs: { Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' } } },
    })
    const auth = useAuthStore()
    const previousUser = auth.user
    try {
      auth.user = { id: 1, email: 'civil-date@example.test', fullName: '暦日検証', profileImageUrl: null, timezone }
      await wrapper.setProps({ visible: true })
      await flushPromises()
      const input = wrapper.getComponent(DatePicker).get('input')
      await input.setValue('2026-09-30')
      await input.trigger('blur')
      await (wrapper.vm as unknown as { submit: () => Promise<void> }).submit()
      // BE SubmissionValueRequest.dateValue は LocalDate。時差で前日へ変換してはならない。
      expect(createSubmission).toHaveBeenCalledWith('team', '1', expect.objectContaining({ values: [expect.objectContaining({ fieldKey: 'date', dateValue: '2026-09-30' })] }))
    } finally {
      wrapper.unmount()
      auth.user = previousUser
    }
  })
})
