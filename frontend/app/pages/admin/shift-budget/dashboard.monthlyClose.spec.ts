import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { defineComponent, reactive, ref } from 'vue'
import Select from 'primevue/select'
import Dashboard from './dashboard.vue'

/**
 * CMP-261021-0657 AC-3（FE ダッシュボードの月次締め）を CMP-260909-2152 α の締め期間 UI で引き継ぐ。
 *
 * 0657 は自由入力の対象月（YYYY-MM）で次を保証していた。α は「締め期間を選ぶ」UI に置き換えたので、同じ保証を期間で確かめる。
 * - 未終了の期間（BE の ended=false）を選んでいる間は実行ボタンを無効にし、理由（monthlyClose.notEnded）を出す。確認文は出さない。
 * - BE の 409 SHIFT_BUDGET_032（期間が未終了）はダイアログ内に理由として出し、ダイアログを閉じず、同じ期間を再送させない。
 * - 期間キーの形式が不正（YYYY-MM・月 01〜12 でない）なら実行ボタンを無効にし、形式エラー（monthlyClose.invalidFormat）を出す。確認文は出さない。
 * - 前後空白は trim して判定・送信する。
 * - 032 以外のエラーは汎用のエラー通知にし、未終了の理由は出さない。
 */

const scope = reactive({
  current: { type: 'organization', id: '10' },
  loadFromStorage: vi.fn(),
})
const canManageBudget = ref(true)
const ensureLoaded = vi.fn(async () => {})
const listAllocations = vi.fn()
const listClosePeriods = vi.fn()
const executeMonthlyClose = vi.fn()
const notifySuccess = vi.fn()
const notifyError = vi.fn()
const notifyInfo = vi.fn()
const notifyWarn = vi.fn()

mockNuxtImport('useScopeStore', () => () => scope)
const userTimezone = ref('Asia/Tokyo')
mockNuxtImport('useDatetime', () => () => ({ userTimezone }))
mockNuxtImport('useNotification', () => () => ({ error: notifyError, success: notifySuccess, info: notifyInfo, warn: notifyWarn }))
mockNuxtImport('useShiftBudgetApi', () => () => ({
  listAllocations, getConsumptionSummary: vi.fn(), listClosePeriods, executeMonthlyClose,
}))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget, canViewBudget: ref(true), ensureLoaded }),
}))
// 入口ガードは別の番人（admin-pages-guard.spec.ts / useShiftBudgetViewGuard.spec.ts）で検査する。ここでは通した状態にする。
vi.mock('~/composables/shift/useShiftBudgetViewGuard', async () => {
  const { ref } = await import('vue')
  return { useShiftBudgetViewGuard: () => ({ ready: ref(true) }) }
})

const InlineDialog = defineComponent({
  props: { visible: Boolean },
  emits: ['update:visible'],
  template: '<div v-if="visible"><slot /><slot name="footer" /></div>',
})

// 今日は 2026-11-17（JST）。17日締め: 2026-11 は 10/18〜11/17（終了日が今日＝締められる）、2026-12 は未終了。
function periods() {
  return {
    items: [
      { period_key: '2026-10', period_start: '2026-09-18', period_end: '2026-10-17', closing_day: 17, ended: true },
      { period_key: '2026-11', period_start: '2026-10-18', period_end: '2026-11-17', closing_day: 17, ended: true },
      { period_key: '2026-12', period_start: '2026-11-18', period_end: '2026-12-17', closing_day: 17, ended: false },
    ],
  }
}

function periodSelect(wrapper: VueWrapper) {
  const found = wrapper.findAllComponents(Select).find(c => c.attributes('data-testid') === 'monthly-close-period-select')
  if (!found) throw new Error('monthly-close-period-select が見つからない')
  return found
}

function executeButton(wrapper: VueWrapper) {
  const found = wrapper.findAll('button').find(b => b.text() === '実行')
  if (!found) throw new Error('実行ボタンが見つからない')
  return found
}

async function openDialog() {
  const wrapper = await mountSuspended(Dashboard, { global: { stubs: { Dialog: InlineDialog } } })
  await flushPromises()
  const button = wrapper.findAll('button').find(b => b.text().includes('月次締め'))
  expect(button, '月次締めボタン').toBeDefined()
  await button!.trigger('click')
  await flushPromises()
  return wrapper
}

async function choose(wrapper: VueWrapper, key: string) {
  periodSelect(wrapper).vm.$emit('update:modelValue', key)
  await flushPromises()
}

const NOT_ENDED = 'まだ終了していない'
const INVALID_FORMAT = 'YYYY-MM 形式'
const CONFIRM = 'の予算を確定します'

function conflict032() {
  return { status: 409, data: { error: { code: 'SHIFT_BUDGET_032', message: 'x' } } }
}

beforeEach(async () => {
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-11-17T03:00:00Z')) // JST 2026-11-17 12:00
  await useNuxtApp().$i18n.setLocale('ja')
  scope.current = { type: 'organization', id: '10' }
  userTimezone.value = 'Asia/Tokyo'
  canManageBudget.value = true
  listAllocations.mockReset().mockResolvedValue({ items: [], total: 0, page: 0, size: 100 })
  listClosePeriods.mockReset().mockResolvedValue(periods())
  executeMonthlyClose.mockReset().mockResolvedValue({
    year_month: '2026-10', closed_allocations: 1, already_closed_allocations: 0, failed_allocations: 0, closed_consumptions: 3,
    processed_organization_ids: [10], failed_organization_ids: [], already_closed_organization_ids: [],
  })
  notifySuccess.mockReset()
  notifyError.mockReset()
  notifyInfo.mockReset()
  notifyWarn.mockReset()
})

afterEach(() => {
  vi.useRealTimers()
})

describe('CMP-261021-0657 AC-3 月次締めダイアログ: 未終了の期間', () => {
  it('未終了の期間は実行ボタンが無効で理由を出し、確認文は出さず、API を呼ばない', async () => {
    const wrapper = await openDialog()
    await choose(wrapper, '2026-12')
    expect(executeButton(wrapper).attributes('disabled')).toBeDefined()
    const reason = wrapper.get('[data-testid="monthly-close-not-ended"]').text()
    expect(reason).toContain(NOT_ENDED)
    expect(reason).toContain('2026-11-18')
    expect(reason).toContain('2026-12-17')
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(CONFIRM)
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).not.toHaveBeenCalled()
  })

  it('終了済みの期間は実行ボタンが有効で理由は出さず、確認文を出して API を呼ぶ', async () => {
    const wrapper = await openDialog()
    await choose(wrapper, '2026-10')
    expect(executeButton(wrapper).attributes('disabled')).toBeUndefined()
    expect(wrapper.text()).not.toContain(NOT_ENDED)
    expect(wrapper.get('[data-testid="monthly-close-confirm"]').text()).toContain(CONFIRM)
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).toHaveBeenCalledTimes(1)
    expect(executeMonthlyClose).toHaveBeenCalledWith({
      organization_id: 10, year_month: '2026-10', expected_period_start: '2026-09-18', expected_period_end: '2026-10-17',
    })
    expect(notifySuccess).toHaveBeenCalledTimes(1)
  })
})

describe('CMP-261021-0657 AC-3 月次締めダイアログ: 期間キーの形式', () => {
  it.each([
    ['月が13', '2026-13'],
    ['月が00', '2026-00'],
    ['月が1桁', '2026-1'],
    ['全角', '２０２６-１０'],
    ['スラッシュ区切り', '2026/10'],
    ['区切りなし', '202610'],
    ['文字列', 'invalid'],
  ])('形式不正(%s)は実行ボタンが無効で形式エラーを出し、確認文・未終了の理由は出さず、API も通知も呼ばない', async (_l, key) => {
    const wrapper = await openDialog()
    await choose(wrapper, key)
    expect(executeButton(wrapper).attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="monthly-close-invalid-format"]').text()).toContain(INVALID_FORMAT)
    expect(wrapper.text()).not.toContain(CONFIRM)
    expect(wrapper.text()).not.toContain(NOT_ENDED)
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).not.toHaveBeenCalled()
    expect(notifyError).not.toHaveBeenCalled()
  })

  it('前後空白は trim して判定・送信する', async () => {
    const wrapper = await openDialog()
    await choose(wrapper, ' 2026-10 ')
    expect(executeButton(wrapper).attributes('disabled')).toBeUndefined()
    expect(wrapper.text()).not.toContain(INVALID_FORMAT)
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).toHaveBeenCalledWith({
      organization_id: 10, year_month: '2026-10', expected_period_start: '2026-09-18', expected_period_end: '2026-10-17',
    })
  })
})

describe('CMP-261021-0657 AC-3 月次締めダイアログ: BE の 409 SHIFT_BUDGET_032', () => {
  it('409 SHIFT_BUDGET_032 はダイアログ内に未終了の理由を出し、閉じず、確認文を消して実行ボタンを無効にする', async () => {
    executeMonthlyClose.mockRejectedValue(conflict032())
    const wrapper = await openDialog()
    await choose(wrapper, '2026-11')
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    const reason = wrapper.get('[data-testid="monthly-close-not-ended"]').text()
    expect(reason).toContain(NOT_ENDED)
    expect(reason).toContain('2026-11-17')
    expect(notifyError).toHaveBeenCalledTimes(1)
    expect(String(notifyError.mock.calls[0]![0])).toContain(NOT_ENDED)
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(false)
    expect(executeButton(wrapper).attributes('disabled')).toBeDefined()
  })

  it('409 で拒否された期間は再送しない（API の再呼び出しなし）', async () => {
    executeMonthlyClose.mockRejectedValue(conflict032())
    const wrapper = await openDialog()
    await choose(wrapper, '2026-11')
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).toHaveBeenCalledTimes(1)
  })

  it('409 で拒否された後に別の終了済み期間を選び直すと、理由を消して実行できる', async () => {
    executeMonthlyClose.mockRejectedValueOnce(conflict032())
    const wrapper = await openDialog()
    await choose(wrapper, '2026-11')
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    await choose(wrapper, '2026-10')
    expect(wrapper.find('[data-testid="monthly-close-not-ended"]').exists()).toBe(false)
    expect(executeButton(wrapper).attributes('disabled')).toBeUndefined()
  })

  it.each([
    ['403 SHIFT_BUDGET_027', { status: 403, data: { error: { code: 'SHIFT_BUDGET_027', message: 'x' } } }],
    ['409 SHIFT_BUDGET_028', { status: 409, data: { error: { code: 'SHIFT_BUDGET_028', message: 'x' } } }],
  ])('032 以外のエラー(%s)は汎用のエラー通知で、未終了の理由は出さない', async (_l, err) => {
    executeMonthlyClose.mockRejectedValue(err)
    const wrapper = await openDialog()
    await choose(wrapper, '2026-10')
    await executeButton(wrapper).trigger('click')
    await flushPromises()
    expect(notifyError).toHaveBeenCalledWith('月次締めに失敗しました')
    expect(wrapper.text()).not.toContain(NOT_ENDED)
  })
})
