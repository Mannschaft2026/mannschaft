import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, reactive, ref } from 'vue'
import Allocations from './allocations.vue'

/** CMP-260909-2152 割当一覧: 締めと訂正の履歴の入口、訂正の印、閲覧者向けの案内。 */

const scope = reactive({ current: { type: 'organization', id: '10' }, loadFromStorage: vi.fn() })
const canManageBudget = ref(true)
const canViewBudget = ref(true)
const ensureLoaded = vi.fn(async () => {})
const navigateToMock = vi.fn()
const listAllocations = vi.fn()
const listUncountedShifts = vi.fn()
const listAllocationClosePeriods = vi.fn()

mockNuxtImport('useScopeStore', () => () => scope)
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigateToMock(...args))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn(), info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useShiftBudgetApi', () => () => ({ listAllocations, listUncountedShifts, listAllocationClosePeriods }))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget, canViewBudget, ensureLoaded }),
}))

const InlineDialog = defineComponent({
  props: { visible: Boolean },
  emits: ['update:visible'],
  template: '<div v-if="visible"><slot /><slot name="footer" /></div>',
})

const t = (key: string) => useNuxtApp().$i18n.t(key)

function allocation(id: number, over: Record<string, unknown> = {}) {
  return {
    id, organization_id: 10, team_id: 3, project_id: null, fiscal_year_id: 1, budget_category_id: 1,
    period_start: '2026-06-01', period_end: '2026-06-30', allocated_amount: 50000, consumed_amount: 27001,
    confirmed_amount: 27001, confirmed_consumption_count: 3, correction_delta_total: 9000,
    currency: 'JPY', note: null, version: 0, ...over,
  }
}

async function mountPage() {
  const wrapper = await mountSuspended(Allocations, {
    global: { stubs: { Dialog: InlineDialog, AllocationFormModal: true, ConfirmedConsumptionsDialog: true } },
  })
  await flushPromises()
  return wrapper
}

/** 375px で隠れるクラス（md 未満で非表示）の祖先が無いこと。 */
function hiddenOnMobile(element: Element): boolean {
  for (let el: Element | null = element; el; el = el.parentElement) {
    if (el.classList.contains('hidden') || el.classList.contains('max-md:hidden') || el.classList.contains('max-sm:hidden')) {
      return true
    }
  }
  return false
}

beforeEach(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
  canManageBudget.value = true
  canViewBudget.value = true
  navigateToMock.mockReset()
  listAllocations.mockReset().mockResolvedValue({
    items: [
      allocation(1),
      // 元明細 0 件で締めた割当（UI-21）
      allocation(2, { confirmed_amount: 0, consumed_amount: 0, confirmed_consumption_count: 0, correction_delta_total: 0 }),
    ],
    total: 2, page: 0, size: 20,
  })
  listAllocationClosePeriods.mockReset().mockResolvedValue({ items: [
    { period_key: '2026-06', period_start: '2026-06-01', period_end: '2026-06-30', closing_day: 0, ended: true, closed: true },
  ] })
  listUncountedShifts.mockReset().mockResolvedValue({
    items: [{ slot_id: 501, shift_id: 91, user_id: 6, work_date: '2026-06-06', hours: 8, hourly_rate: 1200,
      add_available: true, unavailable_reason: null }],
    revision: 0,
  })
})

describe('割当一覧の締めと訂正', () => {
  it('UI-21: 元明細 0 件の割当にも履歴の入口があり、押すと履歴の画面へ移る', async () => {
    const w = await mountPage()
    expect(w.find('[data-testid="close-corrections-open-2"]').exists()).toBe(true)
    await w.find('[data-testid="close-corrections-open-1"]').trigger('click')
    expect(navigateToMock).toHaveBeenCalledWith('/admin/shift-budget/close-corrections?allocationId=1')
  })

  it('UI-1: BUDGET_VIEW のみにも入口があり、BUDGET_VIEW が無ければ出さない', async () => {
    canManageBudget.value = false
    expect((await mountPage()).find('[data-testid="close-corrections-open-1"]').exists()).toBe(true)
    canViewBudget.value = false
    expect((await mountPage()).find('[data-testid="close-corrections-open-1"]').exists()).toBe(false)
  })

  it('UI-15: 未計上一覧と訂正履歴の入口は文言つきで、md 未満で隠さない', async () => {
    const w = await mountPage()
    for (const [id, key] of [
      ['uncounted-shifts-open-1', 'shiftBudget.uncounted.open'],
      ['close-corrections-open-1', 'shiftBudget.corrections.open'],
    ] as const) {
      const button = w.find(`[data-testid="${id}"]`)
      expect(button.exists()).toBe(true)
      expect(button.text()).toContain(t(key))
      expect(hiddenOnMobile(button.element)).toBe(false)
    }
  })

  it('UI-14: 訂正後の額を出し、累計が 0 でない割当にだけ印と累計を出す', async () => {
    const w = await mountPage()
    expect(w.find('[data-testid="allocation-confirmed-1"]').text().replace(/,/g, '')).toContain('27001')
    const mark = w.find('[data-testid="allocation-correction-mark-1"]')
    expect(mark.exists()).toBe(true)
    expect(mark.text().replace(/,/g, '')).toContain('9000')
    expect(w.find('[data-testid="allocation-correction-mark-2"]').exists()).toBe(false)
  })

  it('UI-16: BUDGET_VIEW のみには「締め後追加で計上できます」を出さず、閲覧のみと示す', async () => {
    canManageBudget.value = false
    const w = await mountPage()
    await w.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    expect(w.text()).not.toContain(t('shiftBudget.uncounted.description'))
    expect(w.find('[data-testid="uncounted-shifts-description"]').text())
      .toBe(t('shiftBudget.uncounted.descriptionViewOnly'))
  })

  it('UI-16: BUDGET_ADMIN には従来の説明を出す', async () => {
    const w = await mountPage()
    await w.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="uncounted-shifts-description"]').text()).toBe(t('shiftBudget.uncounted.description'))
  })

  it('UI-22: 締め後追加の理由の入力欄にも、予算の閲覧者に見える旨を示す', async () => {
    const w = await mountPage()
    await w.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    await w.find('[data-testid="uncounted-shift-add-501-6"]').trigger('click')
    await flushPromises()
    const note = w.find('[data-testid="uncounted-add-visibility-note"]')
    expect(note.exists()).toBe(true)
    expect(note.text()).toBe(t('shiftBudget.corrections.visibilityNote'))
  })
})
