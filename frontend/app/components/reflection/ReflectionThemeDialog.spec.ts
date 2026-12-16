import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import Button from 'primevue/button'
import DatePicker from 'primevue/datepicker'
import { describe, expect, it, vi } from 'vitest'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import ReflectionThemeDialog from './ReflectionThemeDialog.vue'

const createTheme = vi.hoisted(() => vi.fn())
mockNuxtImport('useReflectionApi', () => () => ({
  createTheme,
  listLinkableSlots: async () => ({ data: [] }),
  getTermSuggestion: async () => ({ data: {} }),
}))
applyDatePickerManualInputFix(DatePicker)

describe('CMP-260910-1557 振り返りの試験日', () => {
  it('途中入力で作成せず、明示的に空にすると任意の試験日を省略する', async () => {
    createTheme.mockResolvedValue({ data: { id: '41' } })
    const wrapper = await mountSuspended(ReflectionThemeDialog, {
      props: { visible: false, presetTitle: '合成テーマ' },
    })
    try {
      await wrapper.setProps({ visible: true })
      const input = wrapper.getComponent(DatePicker).get('input')
      const save = wrapper.findAllComponents(Button).find(button => button.props('icon') === 'pi pi-check')
      expect(save).toBeDefined()
      await input.setValue('2026-12-25')
      await input.setValue('2026-12-')
      await input.trigger('blur')
      await save!.trigger('click')
      expect(createTheme).not.toHaveBeenCalled()

      await input.setValue('')
      await save!.trigger('click')
      expect(createTheme).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ examDate: undefined }))
    } finally {
      wrapper.unmount()
    }
  })
})
