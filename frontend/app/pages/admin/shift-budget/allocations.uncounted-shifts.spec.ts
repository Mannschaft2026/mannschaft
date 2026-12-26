import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, reactive, ref } from 'vue'
import DataTable from 'primevue/datatable'
import InputText from 'primevue/inputtext'
import Select from 'primevue/select'
import Allocations from './allocations.vue'

/**
 * CMP-260909-2152 試練40（FE）: 締め後に未計上の勤務のワンクリック追加（AC21）。
 *
 * 割当一覧の各行から「締め後に未計上の勤務」を開き、各行の「締め後追加」ボタンで、
 * slot・人・勤務日・時間・その勤務日に有効な時給を初期値に埋めた確認ダイアログを出す。
 * 理由を入力して1操作で ADD API を呼び（時給はリクエストに明示）、成功後は一覧から消える。
 * 時給未設定の勤務はボタンを無効化し理由を表示する。予算管理者でなければ導線を出さない。
 * 実装前は導線（data-testid）が無いため red。
 */

const scope = reactive({
  current: { type: 'organization', id: '10' },
  loadFromStorage: vi.fn(),
})
const canManageBudget = ref(true)
// main の入口ガード（useShiftBudgetViewGuard・CMP-261121-2127）は BUDGET_VIEW で判定するため閲覧権限も与える
const canViewBudget = ref(true)
const ensureLoaded = vi.fn(async () => {})
const listAllocations = vi.fn()
const listUncountedShifts = vi.fn()
const listAllocationClosePeriods = vi.fn()
const createMonthlyCloseCorrection = vi.fn()
const getAllocation = vi.fn()
const listConfirmedConsumptions = vi.fn()
const notifySuccess = vi.fn()
const notifyWarn = vi.fn()
const notifyError = vi.fn()

mockNuxtImport('useScopeStore', () => () => scope)
mockNuxtImport('useNotification', () => () => ({ error: notifyError, success: notifySuccess, info: vi.fn(), warn: notifyWarn }))
mockNuxtImport('useShiftBudgetApi', () => () => ({
  listAllocations,
  createAllocation: vi.fn(),
  updateAllocation: vi.fn(),
  deleteAllocation: vi.fn(),
  listUncountedShifts,
  listAllocationClosePeriods,
  createMonthlyCloseCorrection,
  getAllocation,
  listConfirmedConsumptions,
}))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget, canViewBudget, ensureLoaded }),
}))

const InlineDialog = defineComponent({
  props: { visible: Boolean },
  emits: ['update:visible'],
  template: '<div v-if="visible"><slot /><slot name="footer" /></div>',
})

function candidates() {
  return {
    items: [
      { slot_id: 501, shift_id: 91, user_id: 6, work_date: '2026-06-06', hours: 8, hourly_rate: 1200,
        add_available: true, unavailable_reason: null },
      { slot_id: 502, shift_id: 91, user_id: 7, work_date: '2026-06-08', hours: 4, hourly_rate: null,
        add_available: false, unavailable_reason: 'HOURLY_RATE_MISSING' },
    ],
  }
}

/** 締め期間一覧（GET /allocations/{id}/close-periods）の応答。 */
function periods(...keys: [string, string, string][]) {
  return {
    items: keys.map(([key, start, end]) => ({ period_key: key, period_start: start, period_end: end, closing_day: 0, ended: true })),
  }
}

async function mountPage() {
  const wrapper = await mountSuspended(Allocations, {
    global: { stubs: { Dialog: InlineDialog, AllocationFormModal: true } },
  })
  await flushPromises()
  return wrapper
}

beforeEach(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
  canManageBudget.value = true
  canViewBudget.value = true
  listAllocations.mockReset().mockResolvedValue({
    items: [{
      id: 1, organization_id: 10, team_id: 3, project_id: null, fiscal_year_id: 1, budget_category_id: 1,
      period_start: '2026-06-01', period_end: '2026-06-30', allocated_amount: 50000, consumed_amount: 10000,
      confirmed_amount: 10000, correction_delta_total: 0, currency: 'JPY', note: null, version: 0,
    }],
    total: 1, page: 0, size: 20,
  })
  listUncountedShifts.mockReset().mockResolvedValue(candidates())
  listAllocationClosePeriods.mockReset().mockResolvedValue(periods(['2026-06', '2026-06-01', '2026-06-30']))
  createMonthlyCloseCorrection.mockReset().mockResolvedValue({ id: 'c1', kind: 'ADD', line_kind: 'ADDED' })
  notifySuccess.mockReset()
  notifyWarn.mockReset()
  notifyError.mockReset()
})

describe('締め後に未計上の勤務のワンクリック追加', () => {
  it('割当の行から未計上の勤務を開き、時給未設定の勤務はボタン無効で理由を出す', async () => {
    const wrapper = await mountPage()
    const open = wrapper.find('[data-testid="uncounted-shifts-open-1"]')
    expect(open.exists()).toBe(true)
    await open.trigger('click')
    await flushPromises()

    expect(listUncountedShifts).toHaveBeenCalledWith(10, 1, '2026-06')
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(true)
    const disabled = wrapper.find('[data-testid="uncounted-shift-add-502-7"]')
    expect(disabled.exists()).toBe(true)
    expect(disabled.attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="uncounted-shift-unavailable-502-7"]').text()).not.toBe('')
  })

  it('初期値を埋めた確認ダイアログから理由を入れて1操作で ADD し、成功後は一覧から消える', async () => {
    const wrapper = await mountPage()
    const open = wrapper.find('[data-testid="uncounted-shifts-open-1"]')
    expect(open.exists()).toBe(true)
    await open.trigger('click')
    await flushPromises()
    const add = wrapper.find('[data-testid="uncounted-shift-add-501-6"]')
    expect(add.exists()).toBe(true)
    await add.trigger('click')
    await flushPromises()

    const rate = wrapper.find('[data-testid="uncounted-shift-add-rate"]')
    expect(rate.exists()).toBe(true)
    expect((rate.element as HTMLInputElement).value.replace(/[^0-9]/g, '')).toBe('1200')
    await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('再公開でスキップされた勤務')
    // 登録が成立した後の一覧からは消える（送信直前の取り直しではまだ残っている）
    createMonthlyCloseCorrection.mockImplementationOnce(async () => {
      listUncountedShifts.mockResolvedValue({ items: [candidates().items[1]] })
      return { id: 'c1', kind: 'ADD', line_kind: 'ADDED' }
    })
    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()

    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledWith(10, 1, '2026-06', expect.objectContaining({
      kind: 'ADD', slot_id: 501, shift_id: 91, user_id: 6, work_date: '2026-06-06', hours: 8, hourly_rate: 1200,
      reason: '再公開でスキップされた勤務',
      // 摘要は画面の言語の文言ではなく、言語に依存しないコードで保存する（実機の気付き）
      content: 'UNCOUNTED_SHIFT_ADD',
    }))
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(false)
  })

  it('複数月の割当では対象の締め月を選んで、後続月の未計上の勤務を表示・追加できる', async () => {
    listAllocations.mockResolvedValue({
      items: [{
        id: 2, organization_id: 10, team_id: 3, project_id: null, fiscal_year_id: 1, budget_category_id: 1,
        period_start: '2026-04-01', period_end: '2026-06-30', allocated_amount: 90000, consumed_amount: 10000,
        confirmed_amount: 10000, correction_delta_total: 0, currency: 'JPY', note: null, version: 0,
      }],
      total: 1, page: 0, size: 20,
    })
    listAllocationClosePeriods.mockResolvedValue(periods(
      ['2026-04', '2026-04-01', '2026-04-30'], ['2026-05', '2026-05-01', '2026-05-31'], ['2026-06', '2026-06-01', '2026-06-30']))
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-2"]').trigger('click')
    await flushPromises()
    // 既定は開始月
    expect(listUncountedShifts).toHaveBeenLastCalledWith(10, 2, '2026-04')

    const select = wrapper.findComponent(Select)
    expect(select.exists()).toBe(true)
    // 指で押せる高さ（44px）
    expect(select.classes()).toContain('min-h-11')
    expect((select.props('options') as { value: string }[]).map(o => o.value))
      .toEqual(['2026-04', '2026-05', '2026-06'])
    select.vm.$emit('update:modelValue', '2026-06')
    await flushPromises()
    expect(listUncountedShifts).toHaveBeenLastCalledWith(10, 2, '2026-06')

    await wrapper.find('[data-testid="uncounted-shift-add-501-6"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('6月締めの追加')
    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()
    expect(createMonthlyCloseCorrection).toHaveBeenCalledWith(10, 2, '2026-06', expect.objectContaining({
      kind: 'ADD', slot_id: 501,
    }))
  })

  // マスター御裁可（2026-12-16）: BUDGET_VIEW のみの閲覧者は一覧（人・勤務日）を見られるが、時給・時間の初期値は
  // BE が返さず、画面も初期値欄と追加ボタンを出さない（ADD は BUDGET_ADMIN）
  it('BUDGET_VIEW のみの閲覧者は一覧を見られるが、時給・時間の欄と追加ボタンは出ない', async () => {
    canManageBudget.value = false
    listUncountedShifts.mockResolvedValue({
      items: [
        { slot_id: 501, shift_id: 91, user_id: 6, work_date: '2026-06-06' },
        { slot_id: 502, shift_id: 91, user_id: 7, work_date: '2026-06-08' },
      ],
    })
    const wrapper = await mountPage()
    const open = wrapper.find('[data-testid="uncounted-shifts-open-1"]')
    expect(open.exists()).toBe(true)
    await open.trigger('click')
    await flushPromises()

    expect(listUncountedShifts).toHaveBeenCalledWith(10, 1, '2026-06')
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').text()).toContain('2026-06-06')
    expect(wrapper.find('[data-testid="uncounted-shift-add-501-6"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="uncounted-shift-add-502-7"]').exists()).toBe(false)
    const i18n = useNuxtApp().$i18n
    const headers = wrapper.findAll('th').map(th => th.text())
    expect(headers).not.toContain(i18n.t('shiftBudget.uncounted.hours'))
    expect(headers).not.toContain(i18n.t('shiftBudget.uncounted.rate'))
  })

  it('BUDGET_VIEW も無ければ未計上の勤務への導線を出さない', async () => {
    canManageBudget.value = false
    canViewBudget.value = false
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="uncounted-shifts-open-1"]').exists()).toBe(false)
    expect(listUncountedShifts).not.toHaveBeenCalled()
  })
  // Codex 検分 P1-2: 締め期間は締め日に従う（20日締めなら 5月 = 4/21〜5/20）。暦月を数えると、4/1〜4/30 の割当の
  // 4/21 以降の勤務が属する 5月締めを選べない。選択肢と既定値は BE の締め期間一覧から取る。
  it('締め日が末日でない組織では、暦月ではなく割当と重なる締め期間を選択肢にし、後ろの締め期間へ追加できる', async () => {
    listAllocations.mockResolvedValue({
      items: [{
        id: 3, organization_id: 10, team_id: 3, project_id: null, fiscal_year_id: 1, budget_category_id: 1,
        period_start: '2026-04-01', period_end: '2026-04-30', allocated_amount: 90000, consumed_amount: 10000,
        confirmed_amount: 10000, correction_delta_total: 0, currency: 'JPY', note: null, version: 0,
      }],
      total: 1, page: 0, size: 20,
    })
    listAllocationClosePeriods.mockResolvedValue(periods(
      ['2026-04', '2026-03-21', '2026-04-20'], ['2026-05', '2026-04-21', '2026-05-20']))
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-3"]').trigger('click')
    await flushPromises()
    expect(listAllocationClosePeriods).toHaveBeenCalledWith(10, 3)
    expect(listUncountedShifts).toHaveBeenLastCalledWith(10, 3, '2026-04')

    const select = wrapper.findComponent(Select)
    expect(select.exists()).toBe(true)
    expect((select.props('options') as { value: string }[]).map(o => o.value)).toEqual(['2026-04', '2026-05'])
    listUncountedShifts.mockResolvedValue({
      items: [{ slot_id: 601, shift_id: 92, user_id: 6, work_date: '2026-04-25', hours: 8, hourly_rate: 1200,
        add_available: true, unavailable_reason: null }],
      revision: 2,
    })
    select.vm.$emit('update:modelValue', '2026-05')
    await flushPromises()
    expect(listUncountedShifts).toHaveBeenLastCalledWith(10, 3, '2026-05')

    await wrapper.find('[data-testid="uncounted-shift-add-601-6"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('5月締めの追加')
    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()
    expect(createMonthlyCloseCorrection).toHaveBeenCalledWith(10, 3, '2026-05', expect.objectContaining({
      kind: 'ADD', slot_id: 601, work_date: '2026-04-25', expected_revision: 2,
    }))
  })

  // Codex 検分 P2-8: 締め期間を素早く切り替え、前の期間の応答が後から届いても、選択中の期間の一覧と revision を上書きしない
  it('締め期間の切替後に後着した古い期間の応答は捨て、選択中の期間の一覧と revision で追加する', async () => {
    listAllocations.mockResolvedValue({
      items: [{
        id: 2, organization_id: 10, team_id: 3, project_id: null, fiscal_year_id: 1, budget_category_id: 1,
        period_start: '2026-04-01', period_end: '2026-05-31', allocated_amount: 90000, consumed_amount: 10000,
        confirmed_amount: 10000, correction_delta_total: 0, currency: 'JPY', note: null, version: 0,
      }],
      total: 1, page: 0, size: 20,
    })
    listAllocationClosePeriods.mockResolvedValue(periods(
      ['2026-04', '2026-04-01', '2026-04-30'], ['2026-05', '2026-05-01', '2026-05-31']))
    let resolveApril: (v: unknown) => void = () => {}
    listUncountedShifts.mockImplementation((_org: number, _alloc: number, month: string) => {
      if (month === '2026-04') {
        return new Promise((resolve) => { resolveApril = resolve })
      }
      return Promise.resolve({
        items: [{ slot_id: 702, shift_id: 93, user_id: 7, work_date: '2026-05-10', hours: 4, hourly_rate: 1000,
          add_available: true, unavailable_reason: null }],
        revision: 5,
      })
    })
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-2"]').trigger('click')
    await flushPromises()
    // 4月の取得が終わらないうちに 5月へ切り替える
    wrapper.findComponent(Select).vm.$emit('update:modelValue', '2026-05')
    await flushPromises()
    expect(wrapper.find('[data-testid="uncounted-shift-row-702-7"]').exists()).toBe(true)
    // 4月の応答が後着する
    resolveApril({
      items: [{ slot_id: 701, shift_id: 93, user_id: 6, work_date: '2026-04-10', hours: 4, hourly_rate: 1000,
        add_available: true, unavailable_reason: null }],
      revision: 1,
    })
    await flushPromises()
    expect(wrapper.find('[data-testid="uncounted-shift-row-701-6"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="uncounted-shift-row-702-7"]').exists()).toBe(true)

    await wrapper.find('[data-testid="uncounted-shift-add-702-7"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('5月の追加')
    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()
    expect(createMonthlyCloseCorrection).toHaveBeenCalledWith(10, 2, '2026-05', expect.objectContaining({
      slot_id: 702, expected_revision: 5,
    }))
  })
})


// CMP-260909-2152 Codex r2 P2: 取得失敗を「未計上の勤務はありません」（0件）と区別する（FE 規約: 取得失敗を空状態へフォールバックさせない）
describe('締め後に未計上の勤務の取得失敗', () => {
  const EMPTY = '締め後に未計上の勤務はありません'

  it('未締め（409 BUDGET_024）は0件ではなく未締めの案内を出す', async () => {
    listUncountedShifts.mockRejectedValue(Object.assign(new Error('409'), {
      statusCode: 409, data: { error: { code: 'BUDGET_024', message: 'x' } },
    }))
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="uncounted-not-closed"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain(EMPTY)
    expect(wrapper.find('[data-testid="uncounted-load-error"]').exists()).toBe(false)
  })

  it('通信断などの失敗は0件ではなく再試行できるエラーを出し、再試行で一覧を取り直す', async () => {
    listUncountedShifts.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="uncounted-load-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain(EMPTY)
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(false)

    await wrapper.find('[data-testid="uncounted-load-error-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="uncounted-load-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(true)
  })

  it('締め期間一覧の取得失敗も再試行できるエラーを出し、再試行で期間と一覧を取り直す', async () => {
    listAllocationClosePeriods.mockRejectedValueOnce(Object.assign(new Error('500'), { statusCode: 500 }))
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="uncounted-load-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain(EMPTY)
    expect(listUncountedShifts).not.toHaveBeenCalled()

    await wrapper.find('[data-testid="uncounted-load-error-retry"]').trigger('click')
    await flushPromises()
    expect(listAllocationClosePeriods).toHaveBeenCalledTimes(2)
    expect(listUncountedShifts).toHaveBeenCalledWith(10, 1, '2026-06')
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(true)
  })
})


// CMP-260909-2152 Codex r3 P2-E: 一覧を開いた後に別の管理者が同じ締め期間を訂正すると、ADD は訂正番号の競合（409 BUDGET_026）になる。
// 競合時は一覧と訂正番号を取り直し、対象がまだ未計上なら同じダイアログから最新の訂正番号で再操作でき、既に計上済みなら再操作させない
// （古い訂正番号を送り続けて永久に失敗する状態にしない。失敗を握りつぶさない）。
describe('締め後追加の訂正番号の競合', () => {
  const conflict = () => Object.assign(new Error('409'), {
    statusCode: 409, data: { error: { code: 'BUDGET_026', message: 'x' } },
  })

  async function openAndConfirm() {
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-501-6"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('再公開でスキップされた勤務')
    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()
    return wrapper
  }

  it('競合後は一覧と訂正番号を取り直し、まだ未計上なら同じダイアログから最新の訂正番号で再操作できる', async () => {
    listUncountedShifts.mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValue({ ...candidates(), revision: 3 })
    createMonthlyCloseCorrection.mockRejectedValueOnce(conflict())
    const wrapper = await openAndConfirm()

    expect(createMonthlyCloseCorrection).toHaveBeenLastCalledWith(10, 1, '2026-06', expect.objectContaining({
      slot_id: 501, expected_revision: 1,
    }))
    expect(listUncountedShifts).toHaveBeenCalledTimes(3)
    expect(wrapper.find('[data-testid="uncounted-add-conflict"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="uncounted-shift-add-confirm"]').exists()).toBe(true)

    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(2)
    expect(createMonthlyCloseCorrection).toHaveBeenLastCalledWith(10, 1, '2026-06', expect.objectContaining({
      slot_id: 501, user_id: 6, expected_revision: 3,
    }))
  })

  // Codex r9 P2: 競合で取り直すと勤務枠が時給改定日をまたいで移動していることがある。古い時給のまま計上させない
  function movedAcrossRateChange() {
    return {
      items: [{ ...candidates().items[0], work_date: '2026-06-20', hourly_rate: 1300 }, candidates().items[1]],
      revision: 3,
    }
  }

  it('競合後に勤務日の時給の初期値が変わったら、時給を編集していなければ新しい初期値で再操作する', async () => {
    listUncountedShifts.mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValue(movedAcrossRateChange())
    createMonthlyCloseCorrection.mockRejectedValueOnce(conflict())
    const wrapper = await openAndConfirm()

    expect((wrapper.find('[data-testid="uncounted-shift-add-rate"]').element as HTMLInputElement).value
      .replace(/\.0+$/, '')).toBe('1300')
    expect(wrapper.find('[data-testid="uncounted-add-rate-changed"]').exists()).toBe(false)
    // 候補の中身が変わったので、最新の値を確認するまで送れない
    await wrapper.find('[data-testid="uncounted-add-confirm-latest"]').trigger('click')

    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()
    expect(createMonthlyCloseCorrection).toHaveBeenLastCalledWith(10, 1, '2026-06', expect.objectContaining({
      slot_id: 501, work_date: '2026-06-20', hourly_rate: 1300, expected_revision: 3,
    }))
  })

  it('競合後に勤務日の時給の初期値が変わったら、時給を編集済みなら差し替えず、変わったことを示して確認させる', async () => {
    listUncountedShifts.mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValue(movedAcrossRateChange())
    createMonthlyCloseCorrection.mockRejectedValueOnce(conflict())
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-501-6"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-rate"]').setValue('1250')
    await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('再公開でスキップされた勤務')
    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()

    expect((wrapper.find('[data-testid="uncounted-shift-add-rate"]').element as HTMLInputElement).value).toBe('1250')
    const changed = wrapper.find('[data-testid="uncounted-add-rate-changed"]')
    expect(changed.exists()).toBe(true)
    expect(changed.text()).toContain('1300')
  })

  it('競合後に対象が既に計上済みなら、ダイアログを閉じて一覧から消し、再操作させない', async () => {
    listUncountedShifts.mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValue({ items: [candidates().items[1]], revision: 2 })
    createMonthlyCloseCorrection.mockRejectedValueOnce(conflict())
    const wrapper = await openAndConfirm()

    expect(listUncountedShifts).toHaveBeenCalledTimes(3)
    expect(wrapper.find('[data-testid="uncounted-shift-add-confirm"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(false)
    expect(notifyWarn).toHaveBeenCalledTimes(1)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
  })

  // Codex r10 P2: 別の締め期間で同じ勤務枠×人が復活（BUDGET_030）・再公開で予定が作られた（BUDGET_031）場合は、表示中の
  // 期間の訂正番号は変わらない。これらの重複でも一覧を取り直し、計上済みならダイアログを閉じて古い候補を残さない
  it.each(['BUDGET_030', 'BUDGET_031'])('%s（別の経路で計上済み）でも一覧を取り直し、計上済みならダイアログを閉じて再操作させない', async (code) => {
    listUncountedShifts.mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValue({ items: [candidates().items[1]], revision: 1 })
    createMonthlyCloseCorrection.mockRejectedValueOnce(Object.assign(new Error('409'), {
      statusCode: 409, data: { error: { code, message: 'x' } },
    }))
    const wrapper = await openAndConfirm()

    expect(listUncountedShifts).toHaveBeenCalledTimes(3)
    expect(wrapper.find('[data-testid="uncounted-shift-add-confirm"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(false)
    expect(notifyWarn).toHaveBeenCalledTimes(1)
    expect(notifyError).not.toHaveBeenCalled()
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
  })
})


// CMP-260909-2152 Codex r6 P2: 未計上の勤務を開いたまま組織を切り替えたら、取得の世代を進めて両ダイアログと対象を破棄する。
// 旧組織の応答が後から届いても、新組織の画面に旧組織の勤務者・時給を出さない。
describe('組織の切替と未計上の勤務の後着応答', () => {
  function deferred<T>() {
    let resolve!: (v: T) => void
    const promise = new Promise<T>((r) => { resolve = r })
    return { promise, resolve }
  }

  async function switchOrganization(id: string) {
    scope.current = { type: 'organization', id }
    await flushPromises()
  }

  it('取得中に組織を切り替えると、旧組織の一覧の応答が後から届いても表示せずダイアログを閉じる', async () => {
    const late = deferred<ReturnType<typeof candidates>>()
    listUncountedShifts.mockReturnValueOnce(late.promise)
    const wrapper = await mountPage()
    try {
      await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
      await flushPromises()
      expect(listUncountedShifts).toHaveBeenCalledWith(10, 1, '2026-06')

      await switchOrganization('20')
      late.resolve(candidates())
      await flushPromises()

      expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="uncounted-shift-add-501-6"]').exists()).toBe(false)
      expect(wrapper.text()).not.toContain('2026-06-06')
    }
    finally {
      await switchOrganization('10')
    }
  })

  it('締め後追加の確認ダイアログを開いたまま組織を切り替えると、両ダイアログと対象を破棄し、旧組織へ ADD を送れない', async () => {
    const wrapper = await mountPage()
    try {
      await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
      await flushPromises()
      await wrapper.find('[data-testid="uncounted-shift-add-501-6"]').trigger('click')
      await flushPromises()
      expect(wrapper.find('[data-testid="uncounted-shift-add-rate"]').exists()).toBe(true)

      await switchOrganization('20')

      expect(wrapper.find('[data-testid="uncounted-shift-add-rate"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="uncounted-shift-add-confirm"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="uncounted-shift-row-501-6"]').exists()).toBe(false)
      expect(createMonthlyCloseCorrection).not.toHaveBeenCalled()
    }
    finally {
      await switchOrganization('10')
    }
  })
})

// CMP-260909-2152 Codex r8 P2: 締め後追加の送信中にダイアログを閉じて別の勤務の確認を開いたり、組織を切り替えたりしたら、
// 送信元の応答（成功・競合）が後から届いても今のダイアログを閉じたり、別の対象で競合の回復をしたりしない。
describe('締め後追加の送信結果は送信元のダイアログに限る', () => {
  function deferred<T>() {
    let resolve!: (v: T) => void
    let reject!: (e: unknown) => void
    const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
    return { promise, resolve, reject }
  }

  function twoAvailable() {
    return {
      items: [
        candidates().items[0],
        { slot_id: 503, shift_id: 92, user_id: 8, work_date: '2026-06-10', hours: 6, hourly_rate: 1300,
          add_available: true, unavailable_reason: null },
      ],
      revision: 1,
    }
  }

  /** 勤務A（501）の追加を送信したまま（応答待ち）にし、ダイアログを閉じて勤務B（503）の確認を開く。 */
  async function sendAThenOpenB(pending: Promise<unknown>) {
    listUncountedShifts.mockResolvedValue(twoAvailable())
    createMonthlyCloseCorrection.mockReturnValueOnce(pending)
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-501-6"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('勤務Aの追加')
    await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()
    expect(createMonthlyCloseCorrection).toHaveBeenCalledWith(10, 1, '2026-06', expect.objectContaining({ slot_id: 501 }))

    await wrapper.find('[data-testid="uncounted-shift-add-cancel"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-503-8"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('勤務Bの入力中')
    return wrapper
  }

  it('勤務Aの成功応答が勤務Bの確認を開いた後に届いても、Bのダイアログと入力を残す', async () => {
    const a = deferred<unknown>()
    const wrapper = await sendAThenOpenB(a.promise)

    a.resolve({ id: 'c1', kind: 'ADD', line_kind: 'ADDED' })
    await flushPromises()

    expect(wrapper.find('[data-testid="uncounted-shift-add-confirm"]').exists()).toBe(true)
    expect((wrapper.find('[data-testid="uncounted-shift-add-reason"]').element as HTMLInputElement).value)
      .toBe('勤務Bの入力中')
    expect((wrapper.find('[data-testid="uncounted-shift-add-rate"]').element as HTMLInputElement).value
      .replace(/\.0+$/, '')).toBe('1300')
    // Aの追加は成功しているので、成功の通知と一覧・金額の取り直しは行う
    expect(notifySuccess).toHaveBeenCalledTimes(1)
  })

  it('勤務Aの競合応答が勤務Bの確認を開いた後に届いても、Bを対象に競合の回復をしない', async () => {
    const a = deferred<unknown>()
    const wrapper = await sendAThenOpenB(a.promise)
    const listedBefore = listUncountedShifts.mock.calls.length

    a.reject(Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'BUDGET_026', message: 'x' } } }))
    await flushPromises()

    expect(wrapper.find('[data-testid="uncounted-add-conflict"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="uncounted-shift-add-confirm"]').exists()).toBe(true)
    expect((wrapper.find('[data-testid="uncounted-shift-add-reason"]').element as HTMLInputElement).value)
      .toBe('勤務Bの入力中')
    expect(listUncountedShifts.mock.calls.length).toBe(listedBefore)
    expect(notifyWarn).not.toHaveBeenCalled()
  })

  it('送信中に組織を切り替えると、旧組織の成功応答が後から届いても通知も取り直しもしない', async () => {
    const a = deferred<unknown>()
    listUncountedShifts.mockResolvedValue(twoAvailable())
    createMonthlyCloseCorrection.mockReturnValueOnce(a.promise)
    const wrapper = await mountPage()
    try {
      await wrapper.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
      await flushPromises()
      await wrapper.find('[data-testid="uncounted-shift-add-501-6"]').trigger('click')
      await flushPromises()
      await wrapper.find('[data-testid="uncounted-shift-add-reason"]').setValue('勤務Aの追加')
      await wrapper.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
      await flushPromises()

      scope.current = { type: 'organization', id: '20' }
      await flushPromises()
      const listedAfterSwitch = listAllocations.mock.calls.length

      a.resolve({ id: 'c1', kind: 'ADD', line_kind: 'ADDED' })
      await flushPromises()

      expect(notifySuccess).not.toHaveBeenCalled()
      expect(listAllocations.mock.calls.length).toBe(listedAfterSwitch)
      expect(wrapper.find('[data-testid="uncounted-shift-add-confirm"]').exists()).toBe(false)
    }
    finally {
      scope.current = { type: 'organization', id: '10' }
      await flushPromises()
    }
  })
})

// CMP-260909-2152 検分: 締め後追加も訂正画面と同じく、結果不明の再送・二重送信・拒否理由・操作停止を扱う
describe('締め後追加の再送と拒否', () => {
  const failure = (status: number, code: string) => Object.assign(new Error(String(status)), {
    statusCode: status, data: { error: { code, message: `理由:${code}` } },
  })
  const find = (w: Awaited<ReturnType<typeof mountPage>>, id: string) => w.find(`[data-testid="${id}"]`)
  const sent = (n: number) => createMonthlyCloseCorrection.mock.calls[n]![3] as Record<string, unknown>

  async function openAddDialog(w: Awaited<ReturnType<typeof mountPage>>, reason = '漏れ') {
    await find(w, 'uncounted-shift-add-501-6').trigger('click')
    await flushPromises()
    await find(w, 'uncounted-shift-add-reason').setValue(reason)
  }
  async function start() {
    listUncountedShifts.mockResolvedValue({ ...candidates(), revision: 1 })
    const w = await mountPage()
    await find(w, 'uncounted-shifts-open-1').trigger('click')
    await flushPromises()
    await openAddDialog(w)
    return w
  }
  async function confirm(w: Awaited<ReturnType<typeof mountPage>>) {
    await find(w, 'uncounted-shift-add-confirm').trigger('click')
    await flushPromises()
  }

  it.each([['通信断', new TypeError('Failed to fetch')], ['5xx', failure(503, 'COMMON_999')]])(
    '%s の後の再送は同じ要求を送り、内容を変えたら新しい command_id', async (_label, error) => {
      createMonthlyCloseCorrection.mockRejectedValue(error)
      const w = await start()
      await confirm(w)
      expect(find(w, 'uncounted-add-error').text()).toContain(useNuxtApp().$i18n.t('shiftBudget.corrections.unknownResult'))
      await confirm(w)
      expect(sent(1)).toEqual(sent(0))
      await find(w, 'uncounted-shift-add-reason').setValue('理由を変えた')
      await confirm(w)
      expect(sent(2).command_id).not.toBe(sent(0).command_id)
    })

  it('結果不明のまま閉じると一覧を取り直し、訂正番号が進んでいれば保留した要求を捨てる', async () => {
    createMonthlyCloseCorrection.mockRejectedValue(new TypeError('Failed to fetch'))
    const w = await start()
    await confirm(w)
    await find(w, 'uncounted-shift-add-cancel').trigger('click')
    await flushPromises()
    // 開いたとき・送信の直前・閉じたときの3回
    expect(listUncountedShifts).toHaveBeenCalledTimes(3)
    await openAddDialog(w)
    await confirm(w)
    expect(sent(1)).toEqual(sent(0))

    listUncountedShifts.mockResolvedValue({ ...candidates(), revision: 2 })
    await find(w, 'uncounted-shift-add-cancel').trigger('click')
    await flushPromises()
    await openAddDialog(w)
    // 直前の送信の結果が分からないまま別の訂正が入ったので、確認するまで送れない
    await confirm(w)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(2)
    await find(w, 'uncounted-add-confirm-latest').trigger('click')
    await confirm(w)
    expect(sent(2).command_id).not.toBe(sent(0).command_id)
    expect(sent(2).expected_revision).toBe(2)
  })

  it('送信中に二度押しても API は1回', async () => {
    createMonthlyCloseCorrection.mockReturnValue(new Promise(() => {}))
    const w = await start()
    const button = find(w, 'uncounted-shift-add-confirm')
    button.trigger('click')
    button.trigger('click')
    await flushPromises()
    await button.trigger('click')
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
  })

  it.each([[409, 'BUDGET_004'], [400, 'BUDGET_035'], [409, 'BUDGET_034']] as const)(
    '%i %s は BE の理由をダイアログに出して閉じない', async (status, code) => {
      createMonthlyCloseCorrection.mockRejectedValue(failure(status, code))
      const w = await start()
      await confirm(w)
      expect(find(w, 'uncounted-add-error').text()).toContain(`理由:${code}`)
      expect(find(w, 'uncounted-shift-add-confirm').exists()).toBe(true)
    })

  it.each(['BUDGET_025', 'BUDGET_033'])('%s は理由を出してこの締め期間の追加を止める', async (code) => {
    createMonthlyCloseCorrection.mockRejectedValue(failure(409, code))
    const w = await start()
    await confirm(w)
    expect(find(w, 'uncounted-add-blocked').text()).toContain(`理由:${code}`)
    expect(find(w, 'uncounted-blocked').text()).toContain(`理由:${code}`)
    expect(find(w, 'uncounted-shift-add-confirm').attributes('disabled')).toBeDefined()
    expect(find(w, 'uncounted-shift-add-501-6').attributes('disabled')).toBeDefined()
  })
})

// CMP-260909-2152 検分2回目: 開いている追加対象は、一覧の取得を採用するたびに（理由を問わず）最新の候補と照合する
describe('締め後追加の対象は最新の候補と照合する', () => {
  type Wrapper = Awaited<ReturnType<typeof mountPage>>
  const find = (w: Wrapper, id: string) => w.find(`[data-testid="${id}"]`)
  const inputValue = (w: Wrapper, id: string) => (find(w, id).element as HTMLInputElement).value.replace(/\.0+$/, '')
  const isDisabled = (w: Wrapper) => find(w, 'uncounted-shift-add-confirm').attributes('disabled') !== undefined
  const conflict = () => Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'BUDGET_026', message: 'x' } } })

  function deferred<T>() {
    let resolve!: (v: T) => void
    let reject!: (e: unknown) => void
    const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
    return { promise, resolve, reject }
  }

  const shiftB = { slot_id: 503, shift_id: 92, user_id: 8, work_date: '2026-06-10', hours: 6, hourly_rate: 1300,
    add_available: true, unavailable_reason: null }
  const list = (b: Partial<Record<keyof typeof shiftB, unknown>> | null, revision: number) => ({
    items: b ? [candidates().items[0], { ...shiftB, ...b }] : [candidates().items[0]],
    revision,
  })

  async function click(w: Wrapper, id: string) {
    await find(w, id).trigger('click')
    await flushPromises()
  }

  /** 勤務Aの追加を応答待ちのまま閉じ、勤務Bの確認を開く。 */
  async function sendAThenOpenB() {
    const a = deferred<unknown>()
    listUncountedShifts.mockResolvedValue(list({}, 1))
    createMonthlyCloseCorrection.mockReturnValueOnce(a.promise)
    const w = await mountPage()
    await click(w, 'uncounted-shifts-open-1')
    await click(w, 'uncounted-shift-add-501-6')
    await find(w, 'uncounted-shift-add-reason').setValue('勤務A')
    await click(w, 'uncounted-shift-add-confirm')
    await click(w, 'uncounted-shift-add-cancel')
    await click(w, 'uncounted-shift-add-503-8')
    await find(w, 'uncounted-shift-add-reason').setValue('勤務B')
    return { w, a }
  }

  async function succeed(a: ReturnType<typeof deferred<unknown>>) {
    a.resolve({ id: 'c1' })
    await flushPromises()
  }

  it('別の送信の成功の再取得で勤務Bの時間・時給が変わったら、最新値を示し、確認するまで送れない', async () => {
    const { w, a } = await sendAThenOpenB()
    listUncountedShifts.mockResolvedValue(list({ hours: 4, hourly_rate: 1400 }, 2))
    await succeed(a)

    expect(find(w, 'uncounted-add-latest').text()).toContain('2026-06-10')
    expect(inputValue(w, 'uncounted-shift-add-rate')).toBe('1400')
    expect((find(w, 'uncounted-shift-add-reason').element as HTMLInputElement).value).toBe('勤務B')
    expect(isDisabled(w)).toBe(true)
    await click(w, 'uncounted-shift-add-confirm')
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)

    await click(w, 'uncounted-add-confirm-latest')
    await click(w, 'uncounted-shift-add-confirm')
    expect(createMonthlyCloseCorrection).toHaveBeenLastCalledWith(10, 1, '2026-06', expect.objectContaining({
      slot_id: 503, hours: 4, hourly_rate: 1400, expected_revision: 2,
    }))
  })

  it('利用者が触った時給は残し、時給の初期値が変わったことを示す', async () => {
    const { w, a } = await sendAThenOpenB()
    await find(w, 'uncounted-shift-add-rate').setValue('1350')
    listUncountedShifts.mockResolvedValue(list({ hourly_rate: 1400 }, 2))
    await succeed(a)
    expect(inputValue(w, 'uncounted-shift-add-rate')).toBe('1350')
    expect(find(w, 'uncounted-add-rate-changed').text()).toContain('1400')
    expect(isDisabled(w)).toBe(true)
  })

  it.each([
    ['消えた', null, 'shiftBudget.uncounted.conflictGone'],
    ['追加不可になった', { add_available: false, unavailable_reason: 'PLANNED_EXISTS' }, 'shiftBudget.uncounted.reason.PLANNED_EXISTS'],
  ] as const)('別の送信の成功の再取得で勤務Bが%sら、理由を示して閉じる', async (_label, change, key) => {
    const { w, a } = await sendAThenOpenB()
    listUncountedShifts.mockResolvedValue(list(change, 2))
    await succeed(a)
    expect(find(w, 'uncounted-shift-add-confirm').exists()).toBe(false)
    expect(notifyWarn).toHaveBeenCalledWith(useNuxtApp().$i18n.t(key))
  })

  it('一覧の取得中は確定できず、変わっていなければ入力も操作もそのまま', async () => {
    const { w, a } = await sendAThenOpenB()
    const reload = deferred<unknown>()
    listUncountedShifts.mockReturnValueOnce(reload.promise)
    await succeed(a)
    expect(isDisabled(w)).toBe(true)
    reload.resolve(list({}, 2))
    await flushPromises()
    expect(isDisabled(w)).toBe(false)
    expect(find(w, 'uncounted-add-latest').exists()).toBe(false)
  })

  it('一覧の取得に失敗したら確定できず、ダイアログ内から再読込できて、入力は残る', async () => {
    const { w, a } = await sendAThenOpenB()
    listUncountedShifts.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await succeed(a)
    expect(find(w, 'uncounted-add-reload-failed').exists()).toBe(true)
    expect(isDisabled(w)).toBe(true)
    expect((find(w, 'uncounted-shift-add-reason').element as HTMLInputElement).value).toBe('勤務B')

    listUncountedShifts.mockResolvedValue(list({ hours: 4 }, 2))
    await click(w, 'uncounted-add-reload')
    expect(find(w, 'uncounted-add-reload-failed').exists()).toBe(false)
    expect(find(w, 'uncounted-add-latest').exists()).toBe(true)
    expect(isDisabled(w)).toBe(true)
  })

  it('競合の回復の取得が後の取得に追い越されたら、後の結果を採用するまで操作を再開しない', async () => {
    const { w, a } = await sendAThenOpenB()
    const recovery = deferred<unknown>()
    const latest = deferred<unknown>()
    // 送信直前の取り直し → 競合の回復 → 後の取得、の順
    listUncountedShifts.mockResolvedValueOnce(list({}, 1))
      .mockReturnValueOnce(recovery.promise).mockReturnValueOnce(latest.promise)
    createMonthlyCloseCorrection.mockRejectedValueOnce(conflict())
    await click(w, 'uncounted-shift-add-confirm')
    await succeed(a)
    recovery.resolve(list({}, 2))
    await flushPromises()
    expect(find(w, 'uncounted-add-conflict').exists()).toBe(false)
    expect(isDisabled(w)).toBe(true)

    latest.resolve(list({ hours: 4 }, 3))
    await flushPromises()
    expect(find(w, 'uncounted-add-conflict').exists()).toBe(true)
    expect(find(w, 'uncounted-add-latest').exists()).toBe(true)
    expect(isDisabled(w)).toBe(true)
  })

  it('2回目の競合で取り直しに失敗したら、前回の「読み直しました」を残さない', async () => {
    listUncountedShifts.mockResolvedValue({ ...candidates(), revision: 1 })
    createMonthlyCloseCorrection.mockRejectedValue(conflict())
    const w = await mountPage()
    await click(w, 'uncounted-shifts-open-1')
    await click(w, 'uncounted-shift-add-501-6')
    await find(w, 'uncounted-shift-add-reason').setValue('理由')
    await click(w, 'uncounted-shift-add-confirm')
    expect(find(w, 'uncounted-add-conflict').exists()).toBe(true)

    // 送信直前の取り直しは成功し、競合の回復の取り直しが失敗する
    listUncountedShifts.mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await click(w, 'uncounted-shift-add-confirm')
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(2)
    expect(find(w, 'uncounted-add-conflict').exists()).toBe(false)
    expect(find(w, 'uncounted-add-reload-failed').exists()).toBe(true)

    await click(w, 'uncounted-add-reload')
    expect(find(w, 'uncounted-add-conflict').exists()).toBe(true)
  })
})

describe('開いた後に取り直した内容の反映', () => {
  it('再読込で締めが解除されていたら、理由を示して追加ダイアログを閉じる', async () => {
    listUncountedShifts.mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockResolvedValueOnce({ ...candidates(), revision: 1 })
      .mockRejectedValue(Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'BUDGET_024', message: 'x' } } }))
    createMonthlyCloseCorrection.mockRejectedValueOnce(
      Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'BUDGET_026', message: 'x' } } }))
    const w = await mountPage()
    await w.find('[data-testid="uncounted-shifts-open-1"]').trigger('click')
    await flushPromises()
    await w.find('[data-testid="uncounted-shift-add-501-6"]').trigger('click')
    await w.find('[data-testid="uncounted-shift-add-reason"]').setValue('理由')
    await w.find('[data-testid="uncounted-shift-add-confirm"]').trigger('click')
    await flushPromises()

    expect(w.find('[data-testid="uncounted-shift-add-confirm"]').exists()).toBe(false)
    expect(notifyWarn).toHaveBeenCalledWith(useNuxtApp().$i18n.t('shiftBudget.uncounted.notClosed'))
  })

  async function refreshedFromDialog(w: Awaited<ReturnType<typeof mountPage>>, patch: Record<string, unknown>) {
    const [row] = (await listAllocations.mock.results[0]!.value).items
    w.findComponent({ name: 'ConfirmedConsumptionsDialog' }).vm.$emit('refreshed', { ...row, ...patch })
    await flushPromises()
  }

  async function allocationsWith(delta: number) {
    const res = await listAllocations()
    listAllocations.mockClear()
    return { ...res, items: [{ ...res.items[0], correction_delta_total: delta }] }
  }

  it('確定済み消化ダイアログの割当が一覧の行と違えば、受け取った値で置き換えず一覧を取り直す', async () => {
    const latest = await allocationsWith(2000)
    const w = await mountPage()
    expect(w.find('[data-testid="allocation-correction-mark-1"]').exists()).toBe(false)
    listAllocations.mockResolvedValue(latest)
    await refreshedFromDialog(w, { correction_delta_total: 2000 })
    expect(listAllocations).toHaveBeenCalledTimes(2)
    expect(w.find('[data-testid="allocation-correction-mark-1"]').text()).toContain('2,000')
  })

  it('確定済み消化ダイアログの古い応答は、一覧の新しい金額を巻き戻さない', async () => {
    listAllocations.mockResolvedValue(await allocationsWith(3000))
    const w = await mountPage()
    await refreshedFromDialog(w, { correction_delta_total: 1000 })
    expect(w.find('[data-testid="allocation-correction-mark-1"]').text()).toContain('3,000')
  })

  it('確定済み消化ダイアログの割当が一覧の行と同じ金額なら、一覧を取り直さない', async () => {
    const w = await mountPage()
    await refreshedFromDialog(w, {})
    expect(listAllocations).toHaveBeenCalledTimes(1)
  })
})

// CMP-260909-2152 検分3回目: 勤務枠の時間は一覧を開いた後に変わりうる（訂正番号は変わらない）ため、送信の直前に照合する
describe('締め後追加は送信の直前に最新の候補と照合する', () => {
  type Wrapper = Awaited<ReturnType<typeof mountPage>>
  const find = (w: Wrapper, id: string) => w.find(`[data-testid="${id}"]`)
  const t = (key: string) => useNuxtApp().$i18n.t(key)

  function deferred<T>() {
    let resolve!: (v: T) => void
    const promise = new Promise<T>((r) => { resolve = r })
    return { promise, resolve }
  }
  const list = (patch: Record<string, unknown> | null = {}, revision = 1) => ({
    items: patch ? [{ ...candidates().items[0], ...patch }, candidates().items[1]] : [candidates().items[1]],
    revision,
  })

  async function click(w: Wrapper, id: string) {
    await find(w, id).trigger('click')
    await flushPromises()
  }
  async function start() {
    listUncountedShifts.mockResolvedValue(list())
    const w = await mountPage()
    await click(w, 'uncounted-shifts-open-1')
    await click(w, 'uncounted-shift-add-501-6')
    await find(w, 'uncounted-shift-add-reason').setValue('理由')
    return w
  }
  const confirm = (w: Wrapper) => click(w, 'uncounted-shift-add-confirm')

  it('勤務時間が短くなっていたら送らず、最新の内容を確認してから最新の時間で送る', async () => {
    const w = await start()
    listUncountedShifts.mockResolvedValue(list({ hours: 4 }))
    await confirm(w)
    expect(createMonthlyCloseCorrection).not.toHaveBeenCalled()
    expect(find(w, 'uncounted-add-latest').exists()).toBe(true)

    await click(w, 'uncounted-add-confirm-latest')
    await confirm(w)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
    expect(createMonthlyCloseCorrection).toHaveBeenLastCalledWith(10, 1, '2026-06', expect.objectContaining({ hours: 4 }))
  })

  it.each([
    ['消えた', null, 'shiftBudget.uncounted.conflictGone'],
    ['追加不可になった', { add_available: false, unavailable_reason: 'PLANNED_EXISTS' }, 'shiftBudget.uncounted.reason.PLANNED_EXISTS'],
  ] as const)('候補が%sら送らず、理由を示して閉じ、割当一覧も取り直す', async (_label, patch, key) => {
    const w = await start()
    listUncountedShifts.mockResolvedValue(list(patch))
    await confirm(w)
    expect(createMonthlyCloseCorrection).not.toHaveBeenCalled()
    expect(find(w, 'uncounted-shift-add-confirm').exists()).toBe(false)
    expect(notifyWarn).toHaveBeenCalledWith(t(key))
    expect(listAllocations).toHaveBeenCalledTimes(2)
  })

  it('直前の取り直しに失敗したら送らず、ダイアログ内に失敗と再読込を出す', async () => {
    const w = await start()
    listUncountedShifts.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await confirm(w)
    expect(createMonthlyCloseCorrection).not.toHaveBeenCalled()
    expect(find(w, 'uncounted-add-reload-failed').exists()).toBe(true)
    expect(find(w, 'uncounted-add-reload').exists()).toBe(true)
  })

  it('取り直しの間は二重に送れず、ボタンは処理中の表示になる', async () => {
    const w = await start()
    const verify = deferred<unknown>()
    listUncountedShifts.mockReturnValueOnce(verify.promise)
    const button = find(w, 'uncounted-shift-add-confirm')
    button.trigger('click')
    button.trigger('click')
    await flushPromises()
    expect(find(w, 'uncounted-shift-add-confirm').classes()).toContain('p-button-loading')
    expect(createMonthlyCloseCorrection).not.toHaveBeenCalled()
    verify.resolve(list())
    await flushPromises()
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
  })

  it.each(['閉じた', '別の対象を開いた', '期間を切り替えた', '組織を切り替えた'])('取り直しの間に%sら送らない', async (action) => {
    listAllocationClosePeriods.mockResolvedValue(periods(['2026-06', '2026-06-01', '2026-06-30'], ['2026-07', '2026-07-01', '2026-07-31']))
    const w = await start()
    const verify = deferred<unknown>()
    listUncountedShifts.mockReturnValueOnce(verify.promise)
    try {
      await confirm(w)
      if (action === '閉じた') await click(w, 'uncounted-shift-add-cancel')
      if (action === '別の対象を開いた') {
        await click(w, 'uncounted-shift-add-cancel')
        // 取り直し中は一覧の行が隠れるので、同じ勤務を開き直す操作は対象の差し替えで代える
        await click(w, 'uncounted-shifts-open-1')
        await click(w, 'uncounted-shift-add-501-6')
        await find(w, 'uncounted-shift-add-reason').setValue('別の理由')
      }
      if (action === '期間を切り替えた') {
        w.findComponent(Select).vm.$emit('update:modelValue', '2026-07')
        await flushPromises()
      }
      if (action === '組織を切り替えた') {
        scope.current = { type: 'organization', id: '20' }
        await flushPromises()
      }
      verify.resolve(list())
      await flushPromises()
      expect(createMonthlyCloseCorrection).not.toHaveBeenCalled()
    }
    finally {
      scope.current = { type: 'organization', id: '10' }
      await flushPromises()
    }
  })

  it('結果不明の再送で登録済みと分かったら、計上済みの案内で閉じて割当一覧も取り直す', async () => {
    createMonthlyCloseCorrection.mockRejectedValue(new TypeError('Failed to fetch'))
    const w = await start()
    await confirm(w)
    listUncountedShifts.mockResolvedValue(list(null, 2))
    await confirm(w)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
    expect(find(w, 'uncounted-shift-add-confirm').exists()).toBe(false)
    // 直前の送信で登録されていた可能性がある（登録されなかったと読める文は出さない）
    expect(notifyWarn).toHaveBeenCalledWith('直前の送信で、この勤務はすでに登録されている可能性があります。締めと訂正の履歴で確かめてください。')
    expect(listAllocations).toHaveBeenCalledTimes(2)
  })

  it('結果不明のまま閉じると割当一覧も取り直し、訂正後の額と訂正の印を最新にする', async () => {
    createMonthlyCloseCorrection.mockRejectedValue(new TypeError('Failed to fetch'))
    const w = await start()
    await confirm(w)
    const res = await listAllocations.mock.results[0]!.value
    listAllocations.mockResolvedValue({ ...res, items: [{ ...res.items[0], correction_delta_total: 9600 }] })
    await click(w, 'uncounted-shift-add-cancel')
    expect(find(w, 'allocation-correction-mark-1').text()).toContain('9,600')
  })
})

// CMP-260909-2152 検分4回目
describe('締め後追加の確定後の入力と、結果不明の要求が捨てられた後の再操作', () => {
  type Wrapper = Awaited<ReturnType<typeof mountPage>>
  const find = (w: Wrapper, id: string) => w.find(`[data-testid="${id}"]`)
  const input = (w: Wrapper, id: string) => w.findAllComponents(InputText).find(c => c.attributes('data-testid') === id)!
  const isDisabled = (w: Wrapper, id: string) => find(w, id).attributes('disabled') !== undefined
  const list = (revision: number) => ({ ...candidates(), revision })
  const sent = (n: number) => createMonthlyCloseCorrection.mock.calls[n]![3] as Record<string, unknown>
  const lost = (w: Wrapper) => find(w, 'uncounted-add-lost')

  function deferred<T>() {
    let resolve!: (v: T) => void
    let reject!: (e: unknown) => void
    const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
    return { promise, resolve, reject }
  }
  async function click(w: Wrapper, id: string) {
    await find(w, id).trigger('click')
    await flushPromises()
  }
  async function openAdd(w: Wrapper, id = '501-6') {
    await click(w, `uncounted-shift-add-${id}`)
    await find(w, 'uncounted-shift-add-reason').setValue('理由')
  }
  async function start() {
    listUncountedShifts.mockResolvedValue(list(1))
    const w = await mountPage()
    await click(w, 'uncounted-shifts-open-1')
    await openAdd(w)
    return w
  }
  const confirm = (w: Wrapper) => click(w, 'uncounted-shift-add-confirm')

  it('確定してから結果が出るまで時給と理由は編集できず、送る値は確定を押した時点の値になる', async () => {
    const w = await start()
    const verify = deferred<unknown>()
    const send = deferred<unknown>()
    listUncountedShifts.mockReturnValueOnce(verify.promise)
    createMonthlyCloseCorrection.mockReturnValueOnce(send.promise)
    await confirm(w)
    expect(isDisabled(w, 'uncounted-shift-add-rate')).toBe(true)
    expect(isDisabled(w, 'uncounted-shift-add-reason')).toBe(true)
    // 編集不可をすり抜けた入力があっても、送る値は変わらない
    input(w, 'uncounted-shift-add-rate').vm.$emit('update:modelValue', '1500')
    input(w, 'uncounted-shift-add-reason').vm.$emit('update:modelValue', '差し替えた理由')
    verify.resolve(list(1))
    await flushPromises()
    expect(sent(0)).toMatchObject({ hourly_rate: 1200, reason: '理由' })
    expect(isDisabled(w, 'uncounted-shift-add-rate')).toBe(true)
    expect(isDisabled(w, 'uncounted-shift-add-reason')).toBe(true)
    send.reject(new TypeError('Failed to fetch'))
    await flushPromises()
    expect(isDisabled(w, 'uncounted-shift-add-rate')).toBe(false)
    expect(isDisabled(w, 'uncounted-shift-add-reason')).toBe(false)
  })

  async function expectConfirmationRequired(w: Wrapper, calls: number, revision: number) {
    expect(lost(w).exists()).toBe(true)
    expect(isDisabled(w, 'uncounted-shift-add-confirm')).toBe(true)
    await confirm(w)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(calls)
    expect(find(w, 'uncounted-add-error').exists()).toBe(false)
    createMonthlyCloseCorrection.mockResolvedValue({ id: 'c2' })
    await click(w, 'uncounted-add-confirm-latest')
    expect(find(w, 'uncounted-add-error').exists()).toBe(false)
    await confirm(w)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(calls + 1)
    expect(sent(calls).expected_revision).toBe(revision)
    expect(sent(calls).command_id).not.toBe(sent(calls - 1).command_id)
  }

  it('登録後に取り消されて候補に戻っていたら、その確定操作では送らず、確認してから送る', async () => {
    createMonthlyCloseCorrection.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const w = await start()
    await confirm(w)
    listUncountedShifts.mockResolvedValue(list(3))
    await confirm(w)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
    await expectConfirmationRequired(w, 1, 3)
  })

  it('結果不明のまま閉じて同じ勤務を開き直しても、確認を求める', async () => {
    createMonthlyCloseCorrection.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const w = await start()
    await confirm(w)
    listUncountedShifts.mockResolvedValue(list(3))
    await click(w, 'uncounted-shift-add-cancel')
    await openAdd(w)
    await expectConfirmationRequired(w, 1, 3)
  })

  it.each(['結果不明になった後', '送信中'])('別の送信の成功の取り直しで%sに訂正番号が進んでも、確認を求める', async (when) => {
    const shiftB = { ...candidates().items[0]!, slot_id: 503, user_id: 8 }
    const both = (revision: number) => ({ items: [candidates().items[0], shiftB], revision })
    const a = deferred<unknown>()
    const b = deferred<unknown>()
    createMonthlyCloseCorrection.mockReturnValueOnce(a.promise).mockReturnValueOnce(b.promise)
    listUncountedShifts.mockResolvedValue(both(1))
    const w = await mountPage()
    await click(w, 'uncounted-shifts-open-1')
    await openAdd(w)
    await confirm(w)
    await click(w, 'uncounted-shift-add-cancel')
    await openAdd(w, '503-8')
    await confirm(w)
    if (when === '結果不明になった後') b.reject(new TypeError('Failed to fetch'))
    await flushPromises()
    listUncountedShifts.mockResolvedValue(both(2))
    a.resolve({ id: 'c1' })
    await flushPromises()
    if (when === '送信中') b.reject(new TypeError('Failed to fetch'))
    await flushPromises()
    await expectConfirmationRequired(w, 2, 2)
  })

  it('送信中に閉じて開き直し、捨てた後に最初の成功応答が届いても、確認を押すまで送らない', async () => {
    const first = deferred<unknown>()
    createMonthlyCloseCorrection.mockReturnValueOnce(first.promise)
    const w = await start()
    await confirm(w)
    await click(w, 'uncounted-shift-add-cancel')
    await openAdd(w)
    // 登録の後に別の管理者が取り消し、訂正番号が進んだ
    listUncountedShifts.mockResolvedValue(list(3))
    await confirm(w)
    expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
    first.resolve({ id: 'c1' })
    await flushPromises()
    await expectConfirmationRequired(w, 1, 3)
  })

  it.each(['終わった', '終わらない', '失敗した'])(
    '送信中に閉じて開き直した後に成功応答が届いたら、一覧の取り直しが%sときも確認を押すまで送らない', async (reload) => {
      const first = deferred<unknown>()
      createMonthlyCloseCorrection.mockReturnValueOnce(first.promise)
      const w = await start()
      await confirm(w)
      await click(w, 'uncounted-shift-add-cancel')
      await openAdd(w)
      // 登録の後に別の管理者が取り消し、勤務は候補に戻っている
      const pending = deferred<unknown>()
      if (reload === '終わった') listUncountedShifts.mockResolvedValue(list(3))
      if (reload === '終わらない') listUncountedShifts.mockReturnValueOnce(pending.promise)
      if (reload === '失敗した') listUncountedShifts.mockRejectedValueOnce(new TypeError('Failed to fetch'))
      first.resolve({ id: 'c1' })
      await flushPromises()
      expect(lost(w).exists()).toBe(true)
      expect(isDisabled(w, 'uncounted-shift-add-confirm')).toBe(true)
      await confirm(w)
      expect(createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)

      listUncountedShifts.mockResolvedValue(list(3))
      if (reload === '終わらない') pending.resolve(list(3))
      if (reload === '失敗した') await click(w, 'uncounted-add-reload')
      await flushPromises()
      // もう一度開き直しても確認待ちは残る
      await click(w, 'uncounted-shift-add-cancel')
      await openAdd(w)
      await expectConfirmationRequired(w, 1, 3)
    })

  it('候補が一覧から外れた案内は、確認できた事実だけを伝える', async () => {
    const w = await start()
    listUncountedShifts.mockResolvedValue({ items: [candidates().items[1]], revision: 1 })
    await confirm(w)
    expect(notifyWarn).toHaveBeenCalledWith('対象の勤務が未計上の一覧から外れたため、追加を中止しました。')
  })
})

describe('開いている確定済み消化ダイアログは、一覧の新しい金額に合わせる', () => {
  type Wrapper = Awaited<ReturnType<typeof mountPage>>
  const find = (w: Wrapper, id: string) => w.find(`[data-testid="${id}"]`)
  const row = (delta: number) => ({
    id: 1, organization_id: 10, team_id: 3, period_start: '2026-06-01', period_end: '2026-06-30',
    allocated_amount: 60000, consumed_amount: 10000, confirmed_amount: 10000 + delta, confirmed_consumption_count: 2,
    correction_delta_total: delta, currency: 'JPY', note: null, version: 0,
  })
  const consumptions = { allocation_id: 1, confirmed_count: 2, confirmed_amount: 10000, posted_amount: 10000,
    releasable: false, items: [] }
  const total = (w: Wrapper) => find(w, 'confirmed-consumptions-correction-total').text()

  beforeEach(() => {
    listAllocations.mockReset().mockResolvedValue({ items: [row(0)], total: 1 })
    getAllocation.mockReset().mockResolvedValue(row(0))
    listConfirmedConsumptions.mockReset().mockResolvedValue(consumptions)
  })

  async function open() {
    const w = await mountPage()
    await find(w, 'allocation-open-confirmed-1').trigger('click')
    await flushPromises()
    return w
  }
  async function reloadList(w: Wrapper) {
    w.findComponent(DataTable).vm.$emit('page', { page: 0, rows: 20 })
    await flushPromises()
  }

  it.each(['明細の取得中', '表示した後'])('%sに一覧の金額が変わったら取り直し、一致したら止まる', async (when) => {
    let resolveFirst: (v: unknown) => void = () => {}
    if (when === '明細の取得中') {
      listConfirmedConsumptions.mockReturnValueOnce(new Promise((resolve) => { resolveFirst = resolve }))
    }
    const w = await open()
    listAllocations.mockResolvedValue({ items: [row(9600)], total: 1 })
    getAllocation.mockResolvedValue(row(9600))
    await reloadList(w)
    resolveFirst(consumptions)
    await flushPromises()

    expect(total(w)).toContain('9,600')
    expect(find(w, 'allocation-correction-mark-1').text()).toContain('9,600')
    expect(getAllocation).toHaveBeenCalledTimes(2)
    expect(listAllocations).toHaveBeenCalledTimes(2)
  })

  it('一覧と詳細が食い違ったままでも、取り直しは繰り返さない', async () => {
    getAllocation.mockResolvedValue(row(1000))
    listAllocations.mockResolvedValueOnce({ items: [row(0)], total: 1 })
      .mockResolvedValue({ items: [row(3000)], total: 1 })
    await open()
    await flushPromises()
    expect(getAllocation).toHaveBeenCalledTimes(2)
    expect(listAllocations).toHaveBeenCalledTimes(3)
  })
})
