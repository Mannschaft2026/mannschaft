// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import ConfirmedConsumptionsDialog from './ConfirmedConsumptionsDialog.vue'
import type { AllocationResponse } from '~/types/shiftBudget'

/** CMP-260909-2152 ALIC-2: 締めた時点の額・締め後の累計・訂正後の額を分けて示す。 */
const api = vi.hoisted(() => ({ listConfirmedConsumptions: vi.fn(), releaseConfirmedConsumptions: vi.fn() }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useShiftBudgetApi', () => () => api)
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (iso: string) => iso }))

async function mountDialog(allocation: Partial<AllocationResponse>) {
  const wrapper = mount(ConfirmedConsumptionsDialog, {
    props: { visible: true, organizationId: 10, allocation: allocation as AllocationResponse },
    global: {
      stubs: {
        Dialog: { template: '<div><slot /><slot name="footer" /></div>' },
        Button: true, Textarea: true, PageLoading: true, DataTable: true, Column: true,
        Message: { template: '<div><slot /></div>' },
      },
    },
  })
  await flushPromises()
  // 前提: 取得に成功して本文が描かれている
  expect(wrapper.find('[data-testid="confirmed-consumptions-body"]').exists()).toBe(true)
  return wrapper
}

const amount = (w: Awaited<ReturnType<typeof mountDialog>>, id: string) =>
  w.find(`[data-testid="confirmed-consumptions-${id}"]`).text().replace(/,/g, '')

beforeEach(() => {
  api.listConfirmedConsumptions.mockReset().mockResolvedValue({
    allocation_id: 4, confirmed_count: 3, confirmed_amount: 18000, posted_amount: 18000, releasable: false, items: [],
  })
})

describe('確定済み消化ダイアログの締め後訂正', () => {
  it('UI-14: 三つの額を API の値のまま別々に出す（画面で足し引きしない）', async () => {
    const w = await mountDialog({ id: 4, currency: 'JPY', correction_delta_total: 9000, confirmed_amount: 27001 })
    expect(w.find('[data-testid="confirmed-consumptions-closed-amount"]').exists()).toBe(true)
    expect(amount(w, 'closed-amount')).toContain('18000')
    expect(amount(w, 'correction-total')).toContain('9000')
    expect(amount(w, 'corrected-amount')).toContain('27001')
    for (const key of ['closedAmount', 'correctionTotal', 'correctedAmount']) {
      expect(w.text()).toContain(`shiftBudget.confirmedConsumption.${key}`)
    }
  })

  it('UI-14: 減額の訂正は負の累計を出す', async () => {
    const w = await mountDialog({ id: 4, currency: 'JPY', correction_delta_total: -6000, confirmed_amount: 12000 })
    expect(w.find('[data-testid="confirmed-consumptions-correction-total"]').exists()).toBe(true)
    expect(amount(w, 'correction-total')).toContain('-6000')
    expect(amount(w, 'corrected-amount')).toContain('12000')
  })
})
