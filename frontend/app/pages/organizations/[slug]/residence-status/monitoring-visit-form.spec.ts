import { useNuxtApp } from '#imports'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import Button from 'primevue/button'
import DatePicker from 'primevue/datepicker'
import { describe, expect, it, vi } from 'vitest'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import MonitoringVisitForm from './monitoring-visit-form.vue'

const createVisit = vi.hoisted(() => vi.fn())
mockNuxtImport('useMonitoringVisitApi', () => () => ({ createVisit }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'test-org' } }))
mockNuxtImport('navigateTo', () => vi.fn())
applyDatePickerManualInputFix(DatePicker)

describe('CMP-260910-1557 訪問日時と次回推奨日', () => {
  it('途中の訪問日時と無効な任意日を拒否し、修正後に入力どおり登録する', async () => {
    // 入力例とボタン名を日本語で探すため、表示言語を固定する
    await useNuxtApp().$i18n.setLocale('ja')
    createVisit.mockResolvedValue({})
    const wrapper = await mountSuspended(MonitoringVisitForm)
    try {
      await wrapper.get('input[placeholder="例: 1001"]').setValue('1001')
      await wrapper.get('input[placeholder="例: 201"]').setValue('201')
      await wrapper.get('input[placeholder="例: 5"]').setValue('5')
      const submit = wrapper.findAllComponents(Button).find(button => button.props('label') === '登録する')
      const [visitedAt, recommended] = wrapper.findAllComponents(DatePicker)
      const visited = visitedAt!.get('input')
      const next = recommended!.get('input')
      await visited.setValue('09/30/2026 17:30')
      await visited.setValue('09/30/2026 17:')
      await visited.trigger('blur')
      await submit!.trigger('click')
      expect(createVisit).not.toHaveBeenCalled()
      expect(wrapper.find('#monitoring-visited-at-error').exists()).toBe(true)

      await visited.setValue('09/30/2026 17:45')
      await next.setValue('12/25/2026')
      await next.setValue('12/32/2026')
      await submit!.trigger('click')
      expect(createVisit).not.toHaveBeenCalled()
      expect(wrapper.find('#monitoring-next-visit-error').exists()).toBe(true)

      await next.setValue('')
      await submit!.trigger('click')
      expect(createVisit).toHaveBeenCalledExactlyOnceWith('test-org', expect.objectContaining({
        visitedAt: new Date(2026, 8, 30, 17, 45).toISOString(),
        nextVisitRecommendedAt: null,
      }))
    } finally {
      wrapper.unmount()
    }
  })
})
