import { describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ConsumptionSummaryDialog from '~/components/shift-budget/ConsumptionSummaryDialog.vue'

const getSummary = vi.hoisted(() => vi.fn())
mockNuxtImport('useShiftBudgetApi', () => () => ({ getConsumptionSummary: getSummary }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: { value: 'ja' } }))

describe('消化内訳から訂正履歴への導線', () => {
  it('取得失敗時も選択された割当を指定し、閉じると消える', async () => {
    getSummary.mockRejectedValue(new Error('failed'))
    const wrapper = await mountSuspended(ConsumptionSummaryDialog, {
      props: { organizationId: 10, allocation: { id: 7 } as never, showRecordedRates: false },
      global: { stubs: {
        Dialog: { template: '<div><slot /><slot name="footer" /></div>' },
        GuardedLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
        DashboardErrorState: true,
      } },
    })
    await flushPromises()
    expect(wrapper.get('[data-testid="consumption-corrections-link"]').attributes('href')).toBe('/admin/shift-budget/close-corrections?allocationId=7')
    await wrapper.setProps({ allocation: null })
    expect(wrapper.find('[data-testid="consumption-corrections-link"]').exists()).toBe(false)
  })
})
