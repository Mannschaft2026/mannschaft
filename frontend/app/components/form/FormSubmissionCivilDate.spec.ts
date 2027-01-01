import { describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import DatePicker from 'primevue/datepicker'
import FormSubmissionForm from './FormSubmissionForm.vue'
import { useAuthStore } from '~/stores/useAuthStore'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'

const { createSubmission, updateSubmission, getSubmission } = vi.hoisted(() => ({
  createSubmission: vi.fn(),
  updateSubmission: vi.fn(),
  getSubmission: vi.fn(),
}))
mockNuxtImport('useFormApi', () => () => ({
  getTemplate: async () => ({ data: { editPolicy: { allowEditAfterSubmit: false }, fields: [{ id: 1, fieldKey: 'date', fieldType: 'DATE', isRequired: false }] } }),
  createSubmission,
  // 新規作成の前に自分の最新の提出を見る（CMP-261226-0551 N3）
  listMySubmissions: vi.fn().mockResolvedValue({ data: [] }),
  updateSubmission,
  getSubmission,
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
applyDatePickerManualInputFix(DatePicker)
const stubs = { Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' } }

describe('CMP-260910-1557 FormSubmissionのLocalDate契約', () => {
  it.each(['Asia/Tokyo', 'America/Los_Angeles'])('プロフィールTZ=%sでも入力した暦日をそのまま送る', async (timezone) => {
    createSubmission.mockReset()
    createSubmission.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(FormSubmissionForm, {
      props: { scopeType: 'team', scopeId: 1, templateId: 1, visible: false },
      global: { stubs },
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
      await (wrapper.vm as unknown as { saveDraft: () => Promise<void> }).saveDraft()
      // BE SubmissionValueRequest.dateValue は LocalDate。時差で前日へ変換してはならない。
      expect(createSubmission).toHaveBeenCalledWith('team', 1, expect.objectContaining({ values: [expect.objectContaining({ fieldKey: 'date', dateValue: '2026-09-30' })] }))
    } finally {
      wrapper.unmount()
      auth.user = previousUser
    }
  })

  it.each(['unchanged', 'clear'] as const)('再読込した LocalDate を編集フォームで保持し、%s の結果を更新する', async (action) => {
    getSubmission.mockReset().mockResolvedValue({ data: { id: 13, status: 'DRAFT', values: [{ fieldKey: 'date', fieldType: 'DATE', dateValue: '2026-09-30' }] } })
    updateSubmission.mockReset().mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(FormSubmissionForm, {
      props: { scopeType: 'organization', scopeId: 42, templateId: 1, submissionId: 13, visible: false },
      global: { stubs },
    })
    try {
      await wrapper.setProps({ visible: true })
      await flushPromises()
      expect(getSubmission).toHaveBeenCalledExactlyOnceWith('organization', 42, 13)
      const input = wrapper.getComponent(DatePicker).get('input')
      const reloadedDate = input.element.value
      if (action === 'clear') {
        await input.setValue('')
        await input.trigger('blur')
      }
      await (wrapper.vm as unknown as { saveDraft: () => Promise<void> }).saveDraft()
      expect(updateSubmission).toHaveBeenCalledExactlyOnceWith('organization', 42, 13, expect.objectContaining({
        values: [expect.objectContaining({ fieldKey: 'date' })],
      }))
      expect(updateSubmission.mock.calls[0]?.[3].values[0].dateValue).toBe(action === 'clear' ? undefined : '2026-09-30')
      expect(reloadedDate).toBe('2026-09-30')
    } finally {
      wrapper.unmount()
    }
  })
})
