import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent } from 'vue'
import ConsumptionSummaryDialog from './ConsumptionSummaryDialog.vue'
import type { AllocationResponse } from '~/types/shiftBudget'

/** CMP-260909-2152 消化サマリの個人別・時給別に「締め後追加」の件数・金額を出す。 */
const getConsumptionSummary = vi.fn()
mockNuxtImport('useShiftBudgetApi', () => () => ({ getConsumptionSummary }))

const InlineDialog = defineComponent({
  props: { visible: Boolean },
  template: '<div v-if="visible"><slot /><slot name="footer" /></div>',
})

beforeEach(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
  getConsumptionSummary.mockReset().mockResolvedValue({
    allocation_id: 1, flags: [], status: 'OK',
    by_user: [
      {
        user_id: 6, currency: 'JPY', amount: 18000, hours: 6, added_count: 1, added_amount: 12000,
        work_date_breakdown: [],
        rate_breakdown: [
          { currency: 'JPY', hourly_rate_snapshot: 3000, hours: 6, amount: 18000, added_count: 1, added_amount: 12000 },
        ],
      },
      {
        user_id: 7, currency: 'JPY', amount: 6000, hours: 2, added_count: 0, added_amount: 0, work_date_breakdown: [],
        rate_breakdown: [
          { currency: 'JPY', hourly_rate_snapshot: 3000, hours: 2, amount: 6000, added_count: 0, added_amount: 0 },
        ],
      },
    ],
  })
})

describe('消化サマリの締め後追加の印', () => {
  it('UI-20: 追加のある利用者・時給に件数と金額を出し、無ければ出さない', async () => {
    const w = await mountSuspended(ConsumptionSummaryDialog, {
      props: { organizationId: 10, allocation: { id: 1 } as AllocationResponse, showRecordedRates: true },
      global: { stubs: { Dialog: InlineDialog } },
    })
    await flushPromises()
    // 前提: 利用者ごとの内訳が描かれている
    expect(w.find('[data-testid="consumption-summary-rates-6"]').exists()).toBe(true)
    for (const id of ['consumption-summary-added-6', 'consumption-summary-rate-added-6-3000']) {
      const mark = w.find(`[data-testid="${id}"]`)
      expect(mark.exists()).toBe(true)
      expect(mark.text().replace(/,/g, '')).toContain('12000')
      expect(mark.text()).toContain('1')
    }
    expect(w.find('[data-testid="consumption-summary-added-7"]').exists()).toBe(false)
    expect(w.find('[data-testid="consumption-summary-rate-added-7-3000"]').exists()).toBe(false)
  })
})

describe('通貨が混在する利用者の締め後追加の印', () => {
  it('currency が null でも件数と追加額（締め後追加は円建て）を出す', async () => {
    getConsumptionSummary.mockResolvedValue({
      allocation_id: 1, flags: [], status: 'OK',
      by_user: [{
        user_id: 6, currency: null, amount: 18000, hours: 6, added_count: 2, added_amount: 12000,
        work_date_breakdown: [], rate_breakdown: [],
      }],
    })
    const w = await mountSuspended(ConsumptionSummaryDialog, {
      props: { organizationId: 10, allocation: { id: 1 } as AllocationResponse, showRecordedRates: true },
      global: { stubs: { Dialog: InlineDialog } },
    })
    await flushPromises()
    const mark = w.find('[data-testid="consumption-summary-added-6"]')
    expect(mark.exists()).toBe(true)
    expect(mark.text().replace(/,/g, '')).toContain('12000 JPY')
    expect(mark.text()).toContain('2')
  })
})
