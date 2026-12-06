import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import Button from 'primevue/button'
import DatePicker from 'primevue/datepicker'
import { describe, expect, it, vi } from 'vitest'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import DigestGenerateDialog from './DigestGenerateDialog.vue'

const generateDigest = vi.hoisted(() => vi.fn())
mockNuxtImport('useTimelineDigestApi', () => () => ({ generateDigest }))
applyDatePickerManualInputFix(DatePicker)

describe('CMP-260910-1557 ダイジェストの対象期間', () => {
  it('終了日の最後の入力が無効な間は、直前の期間で生成しない', async () => {
    generateDigest.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(DigestGenerateDialog, {
      props: { visible: true, scopeType: 'TEAM', scopeId: '7' },
    })
    try {
      const [start, end] = wrapper.findAllComponents(DatePicker)
      expect(start && end).toBeTruthy()
      const submit = wrapper.findAllComponents(Button).find(button => button.props('icon') === 'pi pi-bolt')
      expect(submit).toBeDefined()
      await start!.get('input').setValue('2026/09/15')
      const input = end!.get('input')
      await input.setValue('2026/09/30')
      await input.setValue('2026/09/31')
      await input.trigger('blur')
      await submit!.trigger('click')
      expect(generateDigest).not.toHaveBeenCalled()
      expect(input.element.closest('[role="dialog"]')?.querySelector('#digest-period-end-error')).not.toBeNull()

      await input.setValue('2026/09/28')
      await submit!.trigger('click')
      expect(generateDigest).toHaveBeenCalledOnce()
      const generated = JSON.stringify(generateDigest.mock.calls[0]?.[0])
      expect(generated).toContain('2026-09-15')
      expect(generated).toContain('2026-09-28')
    } finally {
      wrapper.unmount()
    }
  })
})
