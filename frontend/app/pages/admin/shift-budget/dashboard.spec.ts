import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, reactive, ref } from 'vue'
import Dashboard from './dashboard.vue'

const scope = reactive({
  current: { type: 'organization', id: '10' },
  loadFromStorage: vi.fn(),
})
const canManageBudget = ref(true)
const canViewBudget = ref(true)
const getConsumptionSummary = vi.fn()
const listAllocations = vi.fn()
const ensureLoaded = vi.fn(async () => {})

mockNuxtImport('useScopeStore', () => () => scope)
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn(), info: vi.fn() }))
mockNuxtImport('useShiftBudgetApi', () => () => ({
  listAllocations, getConsumptionSummary, executeMonthlyClose: vi.fn(), listClosePeriods: vi.fn(async () => ({ items: [] })),
}))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget, canViewBudget, ensureLoaded }),
}))
// 入口ガードは別の番人（useShiftBudgetViewGuard.spec.ts 等）で検査する。ここでは通した状態にする。
vi.mock('~/composables/shift/useShiftBudgetViewGuard', async () => {
  const { ref } = await import('vue')
  return { useShiftBudgetViewGuard: () => ({ ready: ref(true) }) }
})

const InlineDialog = defineComponent({
  props: { visible: Boolean },
  emits: ['update:visible'],
  template: '<div v-if="visible"><slot /><slot name="footer" /></div>',
})

function summary(userId = 6) {
  return {
    allocation_id: 1, allocated_amount: 30000, consumed_amount: 9600, confirmed_amount: 0,
    planned_amount: 9600, remaining_amount: 20400, consumption_rate: 0.32, status: 'OK',
    alerts: [], flags: [],
    by_user: [{
      user_id: userId, currency: 'JPY', amount: 9600, hours: 16,
      rate_breakdown: [
        { currency: 'JPY', hourly_rate_snapshot: 0, hours: 8, amount: 0 },
        { currency: 'JPY', hourly_rate_snapshot: 1200, hours: 8, amount: 9600 },
      ],
    }],
  }
}

async function mountPage() {
  const wrapper = await mountSuspended(Dashboard, {
    global: { stubs: { Dialog: InlineDialog } },
  })
  await flushPromises()
  return wrapper
}

beforeEach(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
  scope.current = { type: 'organization', id: '10' }
  canManageBudget.value = true
  canViewBudget.value = true
  getConsumptionSummary.mockReset().mockResolvedValue(summary())
  listAllocations.mockReset().mockResolvedValue({
    items: [1, 2].map(id => ({
      id, organization_id: 10, team_id: null, project_id: null, fiscal_year_id: 1,
      budget_category_id: 1, period_start: '2026-06-01', period_end: '2026-06-30',
      allocated_amount: 30000, consumed_amount: 9600, confirmed_amount: 0,
      currency: 'JPY', note: null, version: 0,
    })),
    total: 2, page: 0, size: 100,
  })
  ensureLoaded.mockClear()
})

describe('記録時給別の消化内訳', () => {
  it('初期表示では取得せず選択した割当だけを取得する', async () => {
    const wrapper = await mountPage()
    expect(getConsumptionSummary).not.toHaveBeenCalled()
    const action = wrapper.find('[data-testid="consumption-summary-open-1"]')
    expect(action.exists()).toBe(true)
    await action.trigger('click')
    await flushPromises()
    expect(getConsumptionSummary).toHaveBeenCalledTimes(1)
    expect(getConsumptionSummary).toHaveBeenCalledWith(10, 1)
  })

  it('合計と記録時給別内訳を表示し0円記録の由来を断定しない', async () => {
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    const total = wrapper.get('[data-testid="consumption-summary-total-6"]').text()
    expect(total).toContain('9,600')
    expect(total).toContain('16')
    const history = wrapper.get('[data-testid="consumption-summary-zero-history"]').text()
    expect(history).toBe('0円で記録された履歴（時給要確認）')
    expect(history).not.toContain('未設定')
    expect(wrapper.get('[data-testid="consumption-summary-user-6"]').text()).toContain('1,200')
  })

  it('記録時給と消化額には割当ではなく消化記録の通貨を付ける', async () => {
    // 割当は JPY、消化記録は USD。BE は消化記録の通貨を内訳と人に載せて返す（CMP-260910-1559 検分 P2）
    getConsumptionSummary.mockResolvedValueOnce({
      ...summary(),
      by_user: [{
        user_id: 6, currency: 'USD', amount: 30, hours: 3,
        rate_breakdown: [{ currency: 'USD', hourly_rate_snapshot: 10, hours: 3, amount: 30 }],
      }],
    })
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    const user = wrapper.get('[data-testid="consumption-summary-user-6"]').text()
    expect(wrapper.get('[data-testid="consumption-summary-total-6"]').text()).toContain('USD')
    expect(user).toContain('10 USD')
    expect(user).toContain('30 USD')
    expect(user).not.toContain('JPY')
  })

  it('内訳の通貨が混在するときは通貨別の合計を表示する', async () => {
    getConsumptionSummary.mockResolvedValueOnce({
      ...summary(),
      by_user: [{
        user_id: 6, currency: null, amount: 1220, hours: 3,
        rate_breakdown: [
          { currency: 'JPY', hourly_rate_snapshot: 1200, hours: 1, amount: 1200 },
          { currency: 'USD', hourly_rate_snapshot: 10, hours: 2, amount: 20 },
        ],
      }],
    })
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    const total = wrapper.get('[data-testid="consumption-summary-total-6"]').text()
    expect(total).toContain('1,200 JPY / 20 USD')
    expect(total).not.toContain('1,220')
    const user = wrapper.get('[data-testid="consumption-summary-user-6"]').text()
    expect(user).toContain('1,200 JPY')
    expect(user).toContain('20 USD')
  })

  it('取得失敗を0円の内訳として表示しない', async () => {
    getConsumptionSummary.mockRejectedValueOnce(new Error('load failed'))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="consumption-summary-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="consumption-summary-user-6"]').exists()).toBe(false)
  })

  it('組織切替前に始めた古い取得結果を新しい内訳へ出さない', async () => {
    let finishOld!: (value: ReturnType<typeof summary>) => void
    getConsumptionSummary.mockReturnValueOnce(new Promise<ReturnType<typeof summary>>(resolve => { finishOld = resolve }))
    getConsumptionSummary.mockResolvedValueOnce(summary(99))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    scope.current = { type: 'organization', id: '20' }
    await flushPromises()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    finishOld(summary(6))
    await flushPromises()
    expect(wrapper.find('[data-testid="consumption-summary-user-99"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="consumption-summary-user-6"]').exists()).toBe(false)
  })

  it('消化内訳ボタンの文言を折り返さない（狭い列で1文字ずつ縦に並ばない）', async () => {
    // 実機アリシゼーション（CMP-260910-1559、390/360/768px）で、操作列の幅 76px に 44px 幅のボタンが収まり
    // 「消化内訳」が1文字ずつ4行に折り返して 44x114px になるのを防ぐ指定を固定する。
    // mobile の共通 CSS（main.css）はボタン文言の折返しを許すため、列幅の下限で1行に収める。
    const wrapper = await mountPage()
    const cell = wrapper.get('[data-testid="consumption-summary-open-1"]').element.closest('td')
    expect(cell).not.toBeNull()
    expect((cell as HTMLElement).style.minWidth).toBe('8rem')
  })

  it('予算閲覧担当には合計と権限の案内だけを出し、人別・勤務日別を出さない', async () => {
    canManageBudget.value = false
    getConsumptionSummary.mockResolvedValueOnce({
      ...summary(), consumed_amount: 9600, confirmed_amount: 3000, planned_amount: 6600,
      flags: ['BY_USER_HIDDEN'], by_user: [],
    })
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    const totals = wrapper.get('[data-testid="consumption-summary-totals"]').text()
    for (const value of ['30,000', '9,600', '3,000', '6,600', '20,400', '32%']) {
      expect(totals).toContain(value)
    }
    expect(wrapper.text()).toContain('個人別内訳は権限がないため表示できません')
    expect(wrapper.text()).not.toContain('記録された消化内訳はありません')
    expect(wrapper.find('[data-testid="consumption-summary-work-date-tab"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('利用者 ID')
    expect(getConsumptionSummary.mock.calls).toEqual([[10, 1]])
  })

  it('予算管理者には合計欄と権限の案内を足さない', async () => {
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="consumption-summary-totals"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('個人別内訳は権限がないため表示できません')
    expect(wrapper.find('[data-testid="consumption-summary-work-date-tab"]').exists()).toBe(true)
  })

  it('予算閲覧権限がない利用者へ内訳の操作を出さない', async () => {
    canViewBudget.value = false
    canManageBudget.value = false
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="consumption-summary-open-1"]').exists()).toBe(false)
    expect(getConsumptionSummary).not.toHaveBeenCalled()
  })

  it('空の内訳は取得失敗と区別して表示する', async () => {
    getConsumptionSummary.mockResolvedValueOnce({ ...summary(), by_user: [] })
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('記録された消化内訳はありません')
    expect(wrapper.find('[data-testid="consumption-summary-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="consumption-summary-user-6"]').exists()).toBe(false)
  })

  it('取得失敗後の再試行で同じ割当の内訳を表示する', async () => {
    getConsumptionSummary.mockRejectedValueOnce(new Error('load failed'))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-testid="consumption-summary-error-retry"]').trigger('click')
    await flushPromises()
    expect(getConsumptionSummary.mock.calls).toEqual([[10, 1], [10, 1]])
    expect(wrapper.find('[data-testid="consumption-summary-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="consumption-summary-user-6"]').exists()).toBe(true)
  })

  it('権限を失った後の応答を破棄し権限復帰だけでは再取得しない', async () => {
    let finish!: (value: ReturnType<typeof summary>) => void
    getConsumptionSummary.mockReturnValueOnce(new Promise<ReturnType<typeof summary>>(resolve => { finish = resolve }))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="consumption-summary-open-1"]').trigger('click')
    canManageBudget.value = false
    await flushPromises()
    finish(summary())
    await flushPromises()
    expect(wrapper.find('[data-testid="consumption-summary-user-6"]').exists()).toBe(false)
    canManageBudget.value = true
    await flushPromises()
    expect(getConsumptionSummary).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="consumption-summary-user-6"]').exists()).toBe(false)
  })
})
