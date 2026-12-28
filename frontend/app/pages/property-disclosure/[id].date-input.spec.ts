import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import DatePicker from 'primevue/datepicker'
import { describe, expect, it, vi } from 'vitest'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import DraftPage from './[id].vue'

const updateDraft = vi.hoisted(() => vi.fn())
mockNuxtImport('useDisclosureApi', () => () => ({
  getDraft: async () => ({
    id: 42,
    title: '合成ドラフト',
    status: 'DRAFT',
    version: 1,
    templateId: 17,
    templateVersionSnapshot: '1',
    formData: { construction_year: '2026-09-15' },
  }),
  getTemplate: async () => ({
    name: '合成様式',
    formSchema: {
      sections: [{
        id: 'construction',
        title: '建設情報',
        fields: [{ id: 'construction_year', label: '建築日', type: 'DATE' }],
      }],
    },
  }),
  updateDraft,
}))
// 画面は管理者・副管理者と確定してから下書きを読む（CMP-261226-1810）
mockNuxtImport('useApi', () => () => async (url: string) =>
  url.split('?')[0] === '/api/v1/me/organizations'
    ? { data: [{ id: 7, slug: 'org-seven' }] }
    : { data: { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true } })
mockNuxtImport('useRoute', () => () => ({ params: { id: '42' }, query: { organizationId: '7' } }))

applyDatePickerManualInputFix(DatePicker)

describe('CMP-260910-1557 重説書の動的日付欄', () => {
  it('無効な編集では下書きを更新せず、訂正後に表示中の日付を保存する', async () => {
    updateDraft.mockImplementation(async (id, payload) => ({ id, ...payload, status: 'DRAFT' }))
    const wrapper = await mountSuspended(DraftPage, {
      global: {
        stubs: { DisclosureExportButton: true, DisclosureAutoFillBanner: true },
      },
    })
    try {
      await flushPromises()
      const input = wrapper.getComponent(DatePicker).get('input')
      const save = wrapper.get('[data-testid="disclosure-save-btn"]')
      await input.setValue('2026-09-30')
      await input.setValue('2026-09-31')
      await input.trigger('blur')
      await save.trigger('click')
      await flushPromises()
      expect(updateDraft).not.toHaveBeenCalled()
      expect(wrapper.get('#disclosure-field-construction_year-error').attributes('role')).toBe('alert')
      expect(input.attributes('aria-describedby')).toBe('disclosure-field-construction_year-error')
      expect(input.attributes('id')).toBe('disclosure-field-construction_year-input')

      await input.setValue('2026-12-25')
      await save.trigger('click')
      await flushPromises()
      expect(updateDraft).toHaveBeenCalledExactlyOnceWith(42, expect.objectContaining({
        formData: { construction_year: '2026-12-25' },
      }))
    } finally {
      wrapper.unmount()
    }
  })
})
