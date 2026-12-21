import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { defineComponent, reactive, ref } from 'vue'
import Select from 'primevue/select'
import Button from 'primevue/button'
import Dashboard from './dashboard.vue'

/**
 * CMP-260909-2152 PR-α 試練108 AC31α（FE・月次締めダイアログの期間選択）。
 *
 * dashboard.vue の月次締めダイアログは、自由入力の YYYY-MM をやめ「終了済みの期間」を選ぶ形にする。
 * - 期間は useShiftBudgetApi の listClosePeriods(orgId, from, to) が返す（GET /close-periods?from&to、from/to は YYYY-MM）。
 * - 選べるのは period_end が今日（Asia/Tokyo）以前（終了日当日を含む）の期間だけ。
 *   CMP-260909-2152 Codex 再検分 P2-4: 終了済みかどうかは BE が業務日（ShiftBudgetBusinessDateProvider）で判定した
 *   ended を正とし、利用者端末のタイムゾーンの「今日」では判定しない。
 *   未終了期間は選択肢に出さない、または disabled（options の disabled=true）にする。
 * - 既定は終了済みの最新期間。確認文言とトーストに期間（YYYY-MM-DD〜YYYY-MM-DD）を出す。
 * - 締め実行は既存どおり executeMonthlyClose({ organization_id, year_month: 期間キー })。
 * - ダイアログ内のセレクトは data-testid=monthly-close-period-select、確認文言は monthly-close-confirm。
 * - 締め日設定画面への導線 data-testid=closing-settings-link（BUDGET_ADMIN のみ、href=/admin/shift-budget/settings）。
 * 実装前は自由入力のままのため red。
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

// 今日は 2026-11-17（JST）。17日締め: 2026-11 の期間は 10/18〜11/17（終了日が今日＝選べる）、2026-12 は未終了。
function periods() {
  return {
    items: [
      { period_key: '2026-09', period_start: '2026-08-18', period_end: '2026-09-17', closing_day: 17, ended: true },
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
  return wrapper.findAll('button').find(b => b.text() === '実行')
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
    year_month: '2026-11', closed_allocations: 1, already_closed_allocations: 0, failed_allocations: 0, closed_consumptions: 5,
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

describe('試練108 AC31α 月次締めダイアログ: 期間選択', () => {
  it('試練108 AC31α 自由入力の YYYY-MM をやめ、組織指定で期間一覧を取得してセレクトで選ばせる', async () => {
    const wrapper = await openDialog()
    expect(listClosePeriods).toHaveBeenCalledWith(10, expect.stringMatching(/^\d{4}-\d{2}$/), expect.stringMatching(/^\d{4}-\d{2}$/))
    expect(wrapper.find('input[placeholder="YYYY-MM"]').exists()).toBe(false)
    expect(periodSelect(wrapper).exists()).toBe(true)
  })

  it('試練108 AC31α 選べるのは終了済み（終了日が今日以前）の期間だけ。未終了は出さないか disabled', async () => {
    const wrapper = await openDialog()
    const options = periodSelect(wrapper).props('options') as { value: string, disabled?: boolean }[]
    const selectable = options.filter(o => !o.disabled).map(o => o.value)
    expect(selectable).toEqual(expect.arrayContaining(['2026-09', '2026-10', '2026-11']))
    expect(selectable).not.toContain('2026-12')
  })

  it('試練108 AC31α 既定は終了済みの最新期間（終了日が今日の 2026-11）', async () => {
    const wrapper = await openDialog()
    expect(periodSelect(wrapper).props('modelValue')).toBe('2026-11')
  })

  it('試練108 AC31α 期間表示（label）に開始日と終了日を出す', async () => {
    const wrapper = await openDialog()
    const options = periodSelect(wrapper).props('options') as { value: string, label: string }[]
    const label = options.find(o => o.value === '2026-11')!.label
    expect(label).toContain('2026-10-18')
    expect(label).toContain('2026-11-17')
  })

  it('試練108 AC31α 終了済みの期間が1つも無いときは実行できない', async () => {
    listClosePeriods.mockResolvedValue({
      items: [{ period_key: '2026-12', period_start: '2026-11-18', period_end: '2026-12-17', closing_day: 17, ended: false }],
    })
    const wrapper = await openDialog()
    const exec = executeButton(wrapper)
    expect(exec).toBeDefined()
    expect(exec!.attributes('disabled')).toBeDefined()
    await exec!.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).not.toHaveBeenCalled()
  })
})

describe('CMP-260909-2152 再検分 P2-4 締め可否は BE の業務日で判定する', () => {
  it('利用者端末のタイムゾーンでは前日（LA 11/16）でも、BE が終了済み（ended=true）とした 2026-11 を選べて既定になる', async () => {
    userTimezone.value = 'America/Los_Angeles' // 2026-11-17T03:00Z は LA で 11/16 19:00
    const wrapper = await openDialog()
    const options = periodSelect(wrapper).props('options') as { value: string, disabled?: boolean }[]
    expect(options.find(o => o.value === '2026-11')?.disabled).toBeFalsy()
    expect(periodSelect(wrapper).props('modelValue')).toBe('2026-11')
  })

  it('利用者端末のタイムゾーンでは翌日（キリティマティ 11/18）でも、BE が未終了（ended=false）とした期間は選べず実行しない', async () => {
    vi.setSystemTime(new Date('2026-11-17T12:00:00Z')) // JST 11/17 21:00、Pacific/Kiritimati（UTC+14）では 11/18 02:00
    userTimezone.value = 'Pacific/Kiritimati'
    listClosePeriods.mockResolvedValue({
      // 18日締め: 2026-11 は 10/19〜11/18。JST の業務日 11/17 では未終了
      items: [{ period_key: '2026-11', period_start: '2026-10-19', period_end: '2026-11-18', closing_day: 18, ended: false }],
    })
    const wrapper = await openDialog()
    const options = periodSelect(wrapper).props('options') as { value: string, disabled?: boolean }[]
    expect(options.find(o => o.value === '2026-11')?.disabled).toBe(true)
    const exec = executeButton(wrapper)
    if (exec) await exec.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).not.toHaveBeenCalled()
  })
})

describe('試練108 AC31α 月次締めダイアログ: 確認文言・実行・トースト', () => {
  it('試練108 AC31α 確認文言に選んだ期間（開始日と終了日）を出し、選び直すと追随する', async () => {
    const wrapper = await openDialog()
    const confirm = () => wrapper.get('[data-testid="monthly-close-confirm"]').text()
    expect(confirm()).toContain('2026-10-18')
    expect(confirm()).toContain('2026-11-17')
    periodSelect(wrapper).vm.$emit('update:modelValue', '2026-10')
    await flushPromises()
    expect(confirm()).toContain('2026-09-18')
    expect(confirm()).toContain('2026-10-17')
  })

  it('試練108 AC31α 実行は選んだ期間キーを year_month で渡し、成功トーストに期間を出す', async () => {
    const wrapper = await openDialog()
    await executeButton(wrapper)!.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).toHaveBeenCalledTimes(1)
    expect(executeMonthlyClose).toHaveBeenCalledWith({
      organization_id: 10, year_month: '2026-11', expected_period_start: '2026-10-18', expected_period_end: '2026-11-17',
    })
    expect(notifySuccess).toHaveBeenCalledTimes(1)
    const message = String(notifySuccess.mock.calls[0]![0])
    expect(message).toContain('2026-10-18')
    expect(message).toContain('2026-11-17')
  })

  it('試練108 AC31α 古い期間を選んで実行すると、その期間キーで締める', async () => {
    const wrapper = await openDialog()
    periodSelect(wrapper).vm.$emit('update:modelValue', '2026-10')
    await flushPromises()
    await executeButton(wrapper)!.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).toHaveBeenCalledWith({
      organization_id: 10, year_month: '2026-10', expected_period_start: '2026-09-18', expected_period_end: '2026-10-17',
    })
  })

  it('試練108 AC31α 未終了期間を選んでも実行しない（409 を待たずに止める）', async () => {
    const wrapper = await openDialog()
    periodSelect(wrapper).vm.$emit('update:modelValue', '2026-12')
    await flushPromises()
    const exec = executeButton(wrapper)
    if (exec) await exec.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).not.toHaveBeenCalled()
  })
})

describe('試練108 AC31α 月次締め: 権限と導線', () => {
  it('試練108 AC31α BUDGET_ADMIN でなければ月次締めボタンも締め日設定への導線も出さない', async () => {
    canManageBudget.value = false
    const wrapper = await mountSuspended(Dashboard, { global: { stubs: { Dialog: InlineDialog } } })
    await flushPromises()
    expect(wrapper.findAll('button').some(b => b.text().includes('月次締め'))).toBe(false)
    expect(wrapper.find('[data-testid="closing-settings-link"]').exists()).toBe(false)
  })

  it('試練108 AC31α BUDGET_ADMIN には締め日設定画面への導線がある', async () => {
    const wrapper = await mountSuspended(Dashboard, { global: { stubs: { Dialog: InlineDialog } } })
    await flushPromises()
    const link = wrapper.find('[data-testid="closing-settings-link"]')
    expect(link.exists()).toBe(true)
    expect(link.attributes('href')).toBe('/admin/shift-budget/settings')
  })
})

/**
 * CMP-260909-2152 Codex 検分3 P2-1: 段取り役は Post 失敗・ABORTED を HTTP 200 の failed_allocations>0 に集計する。
 * 画面は失敗件数を見て、全件失敗・部分成功・締め済みを区別して通知する。
 * - 全件失敗（closed=0・failed>0）: 成功／情報を出さず、失敗件数と未締めの割当が残る旨をエラー通知し、ダイアログを閉じない（再実行できる）。
 * - 部分成功（closed>0・failed>0）: 成功ではなく警告で、締めた件数・失敗件数・未締めが残る旨を出し、ダイアログを閉じて再読込する。
 * - 締め済み（already>0・closed=0・failed=0）: 情報通知。失敗が混ざれば失敗を優先する。
 */
function closeResult(closed: number, already: number, failed: number) {
  return {
    year_month: '2026-11', closed_allocations: closed, already_closed_allocations: already, failed_allocations: failed,
    closed_consumptions: closed * 3,
    processed_organization_ids: closed > 0 ? [10] : [],
    failed_organization_ids: failed > 0 ? [10] : [],
    already_closed_organization_ids: already > 0 ? [10] : [],
  }
}

async function runClose(result: ReturnType<typeof closeResult>) {
  executeMonthlyClose.mockResolvedValue(result)
  const wrapper = await openDialog()
  await executeButton(wrapper)!.trigger('click')
  await flushPromises()
  return wrapper
}

describe('CMP-260909-2152 Codex 検分3 P2-1 締め結果の失敗件数を通知に反映する', () => {
  it('全件失敗は成功を出さず、失敗件数と未締めが残る旨をエラー通知し、ダイアログを閉じない', async () => {
    const wrapper = await runClose(closeResult(0, 0, 2))
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(notifyInfo).not.toHaveBeenCalled()
    expect(notifyError).toHaveBeenCalledTimes(1)
    const message = String(notifyError.mock.calls[0]![0])
    expect(message).toContain('2026-11-17')
    expect(message).toContain('失敗 2 件')
    expect(message).toContain('未締め')
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(true)
  })

  it('部分成功は成功ではなく警告で、締めた件数・失敗件数・未締めが残る旨を出し、ダイアログを閉じる', async () => {
    const wrapper = await runClose(closeResult(1, 0, 1))
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(notifyWarn).toHaveBeenCalledTimes(1)
    const message = String(notifyWarn.mock.calls[0]![0])
    expect(message).toContain('締め 1 件')
    expect(message).toContain('失敗 1 件')
    expect(message).toContain('未締め')
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(false)
  })

  it('締め済みと失敗が混在（closed=0・already>0・failed>0）は締め済み扱いにせず失敗として通知する', async () => {
    const wrapper = await runClose(closeResult(0, 3, 1))
    expect(notifyInfo).not.toHaveBeenCalled()
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(notifyError).toHaveBeenCalledTimes(1)
    expect(String(notifyError.mock.calls[0]![0])).toContain('失敗 1 件')
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(true)
  })

  it('締め済みのみ（already>0・closed=0・failed=0）は締め済みの情報通知を出し、ダイアログを閉じる', async () => {
    const wrapper = await runClose(closeResult(0, 3, 0))
    expect(notifyInfo).toHaveBeenCalledTimes(1)
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(notifyError).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(false)
  })
})

/**
 * CMP-260909-2152 α Codex 検分 P2: 締めダイアログを開いたまま組織を切り替えると、旧組織の期間一覧・選択・期間表示が残り、
 * executeMonthlyClose が現在（新）組織を使うため、旧組織の期間を確認した操作で新組織を締めてしまう。
 * - 組織変更時にダイアログと選択を破棄する。
 * - 期間一覧の応答は取得元組織とリクエスト世代が現在と一致するときだけ反映する（旧応答を反映しない）。
 * - 締め実行時、ダイアログが表示している期間の取得元組織と現在の組織が一致しなければ close API を呼ばない。
 */
function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((r) => { resolve = r })
  return { promise, resolve }
}

function periodsOfOrg20() {
  return {
    items: [
      { period_key: '2026-10', period_start: '2026-10-01', period_end: '2026-10-31', closing_day: 0, ended: true },
      { period_key: '2026-11', period_start: '2026-11-01', period_end: '2026-11-30', closing_day: 0, ended: false },
    ],
  }
}

async function openMonthlyCloseButton(wrapper: VueWrapper) {
  const button = wrapper.findAll('button').find(b => b.text().includes('月次締め'))
  expect(button, '月次締めボタン').toBeDefined()
  await button!.trigger('click')
  await flushPromises()
}

describe('CMP-260909-2152 α Codex 検分 P2 組織切替で締めダイアログの期間を持ち越さない', () => {
  it('ダイアログを開いたまま組織を切り替えるとダイアログと選択を破棄し、close API を呼ばない', async () => {
    const wrapper = await openDialog()
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(true)
    scope.current = { type: 'organization', id: '20' }
    await flushPromises()
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(false)
    expect(wrapper.findAllComponents(Select).some(c => c.attributes('data-testid') === 'monthly-close-period-select')).toBe(false)
    expect(executeButton(wrapper)).toBeUndefined()
    expect(executeMonthlyClose).not.toHaveBeenCalled()
  })

  it('切替後に新組織でダイアログを開き直すと、新組織の期間だけを出す（旧組織の選択を持ち越さない）', async () => {
    const wrapper = await openDialog()
    scope.current = { type: 'organization', id: '20' }
    await flushPromises()
    listClosePeriods.mockResolvedValue(periodsOfOrg20())
    await openMonthlyCloseButton(wrapper)
    expect(listClosePeriods).toHaveBeenLastCalledWith(20, expect.any(String), expect.any(String))
    const options = periodSelect(wrapper).props('options') as { value: string, label: string }[]
    expect(options.map(o => o.value)).toEqual(['2026-10', '2026-11'])
    expect(periodSelect(wrapper).props('modelValue')).toBe('2026-10')
    expect(wrapper.get('[data-testid="monthly-close-confirm"]').text()).toContain('2026-10-31')
  })

  it('期間一覧の取得中に組織を切り替えると、旧組織の応答を反映しない', async () => {
    const pendingA = deferred<ReturnType<typeof periods>>()
    listClosePeriods.mockReturnValueOnce(pendingA.promise)
    const wrapper = await openDialog()
    scope.current = { type: 'organization', id: '20' }
    await flushPromises()
    listClosePeriods.mockResolvedValueOnce(periodsOfOrg20())
    await openMonthlyCloseButton(wrapper)
    // 旧組織（10）の応答が後着する
    pendingA.resolve(periods())
    await flushPromises()
    const options = periodSelect(wrapper).props('options') as { value: string }[]
    expect(options.map(o => o.value)).toEqual(['2026-10', '2026-11'])
    expect(periodSelect(wrapper).props('modelValue')).toBe('2026-10')
    expect(wrapper.get('[data-testid="monthly-close-confirm"]').text()).toContain('2026-10-31')
    expect(wrapper.get('[data-testid="monthly-close-confirm"]').text()).not.toContain('2026-11-17')
  })

  it('期間一覧の取得中に組織を切り替えると、旧組織の取得失敗も新組織の画面にエラーを出さない', async () => {
    let rejectA!: (e: unknown) => void
    listClosePeriods.mockReturnValueOnce(new Promise((_, reject) => { rejectA = reject }))
    await openDialog()
    scope.current = { type: 'organization', id: '20' }
    await flushPromises()
    rejectA(new Error('network'))
    await flushPromises()
    expect(notifyError).not.toHaveBeenCalled()
  })

  it('ダイアログが表示している期間の取得元組織と現在の組織が一致しなければ close API を呼ばない', async () => {
    const wrapper = await openDialog()
    const exec = executeButton(wrapper)
    expect(exec).toBeDefined()
    // 組織切替の watcher が走る前（同じ tick）に実行を押しても、旧組織の期間で新組織を締めない
    scope.current = { type: 'organization', id: '20' }
    await exec!.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).not.toHaveBeenCalled()
    expect(notifyError).toHaveBeenCalledTimes(1)
    expect(String(notifyError.mock.calls[0]![0])).toContain('組織')
  })

  it('割当一覧の取得中に組織を切り替えると、旧組織の応答で割当一覧を上書きしない', async () => {
    const pendingA = deferred<{ items: unknown[], total: number, page: number, size: number }>()
    listAllocations.mockReturnValueOnce(pendingA.promise)
    const wrapper = await mountSuspended(Dashboard, { global: { stubs: { Dialog: InlineDialog } } })
    listAllocations.mockResolvedValueOnce({
      items: [{ id: 2002, period_start: '2026-11-01', period_end: '2026-11-30', allocated_amount: 100, consumed_amount: 10, currency: 'JPY' }],
      total: 1, page: 0, size: 100,
    })
    scope.current = { type: 'organization', id: '20' }
    await flushPromises()
    pendingA.resolve({
      items: [{ id: 1001, period_start: '2026-10-18', period_end: '2026-11-17', allocated_amount: 100, consumed_amount: 10, currency: 'JPY' }],
      total: 1, page: 0, size: 100,
    })
    await flushPromises()
    expect(wrapper.text()).toContain('2026-11-30')
    expect(wrapper.text()).not.toContain('2026-11-17')
  })
})

/**
 * CMP-260909-2152 Codex 検分 r18 P2-2: 確認ダイアログで表示した期間の境界を締め API へ送り、BE が確認後の境界変更を
 * 409 SHIFT_BUDGET_040 で拒否したら、期間を読み直してダイアログで改めて確認を求める（自動で再送しない）。
 */
describe('CMP-260909-2152 r18 P2-2 確認した境界の照合と再確認', () => {
  function boundaryChanged() {
    return Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'SHIFT_BUDGET_040' } } })
  }

  it('409 SHIFT_BUDGET_040 を受けたら期間を読み直し、ダイアログを閉じずに新しい境界で改めて確認を求める（自動で再送しない）', async () => {
    executeMonthlyClose.mockRejectedValueOnce(boundaryChanged())
    const wrapper = await openDialog()
    // 確認後に別の管理者が 2026-11 から16日締めへ変更した
    listClosePeriods.mockResolvedValue({
      items: [
        { period_key: '2026-10', period_start: '2026-09-18', period_end: '2026-10-17', closing_day: 17, ended: true },
        { period_key: '2026-11', period_start: '2026-10-18', period_end: '2026-11-16', closing_day: 16, ended: true },
      ],
    })
    await executeButton(wrapper)!.trigger('click')
    await flushPromises()

    expect(listClosePeriods).toHaveBeenCalledTimes(2)
    expect(executeMonthlyClose).toHaveBeenCalledTimes(1)
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="monthly-close-boundary-changed"]').text()).toContain('締め期間が変更')
    expect(periodSelect(wrapper).props('modelValue')).toBe('2026-11')
    const confirm = wrapper.get('[data-testid="monthly-close-confirm"]').text()
    expect(confirm).toContain('2026-11-16')
    expect(confirm).not.toContain('2026-11-17')

    // 改めて確認して実行すると、読み直した境界を送る
    executeMonthlyClose.mockResolvedValueOnce({
      year_month: '2026-11', closed_allocations: 1, already_closed_allocations: 0, failed_allocations: 0, closed_consumptions: 5,
      processed_organization_ids: [10], failed_organization_ids: [], already_closed_organization_ids: [],
    })
    await executeButton(wrapper)!.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).toHaveBeenLastCalledWith({
      organization_id: 10, year_month: '2026-11', expected_period_start: '2026-10-18', expected_period_end: '2026-11-16',
    })
    expect(notifySuccess).toHaveBeenCalledTimes(1)
  })
})

/**
 * CMP-260909-2152 r19 P3: 034 を受けた後の期間の読み直しに失敗したら、古い期間のまま再送させない。
 * 実行ボタンは無効のままにし、再読込を案内する。
 */
describe('CMP-260909-2152 r19 P3 034 後の期間読み直しの失敗', () => {
  it('読み直しに失敗したら実行ボタンを無効にして再読込を案内し、再送させない', async () => {
    executeMonthlyClose.mockRejectedValueOnce(
      Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'SHIFT_BUDGET_040' } } }),
    )
    const wrapper = await openDialog()
    listClosePeriods.mockRejectedValue(new Error('network'))
    await executeButton(wrapper)!.trigger('click')
    await flushPromises()

    expect(listClosePeriods).toHaveBeenCalledTimes(2)
    const exec = executeButton(wrapper)
    expect(exec!.attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="monthly-close-reload-failed"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="monthly-close-confirm"]').exists()).toBe(false)
    await exec!.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).toHaveBeenCalledTimes(1)
  })
})

/**
 * CMP-260909-2152 Codex 検分 r18 P2-4: 手動締めは、選んだ期間より前に未締めの期間があれば、それも古い順に先に確定する。
 * 確認文でそれを明示し、取得済みの期間一覧から選んだ期間より前の終了済みの期間を古い順に列挙する（締め済みかどうかは
 * 既存 API では分からないので「このうち未締めのもの」と断る）。
 */
describe('CMP-260909-2152 r18 P2-4 手動締めの確認文に過去期間の追いつきを明示する', () => {
  it('選んだ期間より前の未締め期間も古い順に確定することを示し、候補の期間を古い順に列挙する', async () => {
    const wrapper = await openDialog()
    const notice = wrapper.get('[data-testid="monthly-close-catch-up"]').text()
    expect(notice).toContain('古い順')
    const items = wrapper.findAll('[data-testid="monthly-close-catch-up-period"]').map(i => i.text())
    expect(items).toHaveLength(2)
    expect(items[0]).toContain('2026-08-18')
    expect(items[0]).toContain('2026-09-17')
    expect(items[1]).toContain('2026-09-18')
    expect(items[1]).toContain('2026-10-17')
  })

  it('選んだ期間より前の期間が一覧に無ければ列挙はしないが、追いつきの説明は出す', async () => {
    const wrapper = await openDialog()
    periodSelect(wrapper).vm.$emit('update:modelValue', '2026-09')
    await flushPromises()
    expect(wrapper.get('[data-testid="monthly-close-catch-up"]').text()).toContain('古い順')
    expect(wrapper.findAll('[data-testid="monthly-close-catch-up-period"]')).toHaveLength(0)
  })
})

/**
 * CMP-260909-2152 Codex 検分 r20 P2: 手動締めで 12 か月より前の期間も選べるようにする。
 * 初回は今日を含む期間の 12 か月前〜翌月を取得し、「前の期間を表示」（monthly-close-load-older）で 12 か月ずつ遡って一覧に足す。
 * 選択中の期間は保ち、遡って選んだ古い期間をそのまま締められる。境界変更（040）の読み直しでも遡った範囲を落とさない。
 */
describe('CMP-260909-2152 r20 P2 手動締めで 12 か月より前の期間も選べる', () => {
  function olderPeriods() {
    return {
      items: [
        { period_key: '2025-08', period_start: '2025-07-18', period_end: '2025-08-17', closing_day: 17, ended: true },
        { period_key: '2025-09', period_start: '2025-08-18', period_end: '2025-09-17', closing_day: 17, ended: true },
      ],
    }
  }

  it('「前の期間を表示」で表示中より前の 12 か月を取得して一覧に足し、選択中の期間は保つ', async () => {
    const wrapper = await openDialog()
    expect(listClosePeriods).toHaveBeenLastCalledWith(10, '2025-11', '2026-12')
    listClosePeriods.mockResolvedValueOnce(olderPeriods())
    await wrapper.get('[data-testid="monthly-close-load-older"]').trigger('click')
    await flushPromises()

    expect(listClosePeriods).toHaveBeenLastCalledWith(10, '2024-11', '2025-10')
    const options = periodSelect(wrapper).props('options') as { value: string }[]
    expect(options.map(o => o.value)).toEqual(['2025-08', '2025-09', '2026-09', '2026-10', '2026-11', '2026-12'])
    expect(periodSelect(wrapper).props('modelValue')).toBe('2026-11')
  })

  it('遡って選んだ 13 か月以上前の期間を、その期間キーと境界で締める', async () => {
    const wrapper = await openDialog()
    listClosePeriods.mockResolvedValueOnce(olderPeriods())
    await wrapper.get('[data-testid="monthly-close-load-older"]').trigger('click')
    await flushPromises()
    periodSelect(wrapper).vm.$emit('update:modelValue', '2025-08')
    await flushPromises()
    expect(wrapper.get('[data-testid="monthly-close-confirm"]').text()).toContain('2025-08-17')

    await executeButton(wrapper)!.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).toHaveBeenCalledWith({
      organization_id: 10, year_month: '2025-08', expected_period_start: '2025-07-18', expected_period_end: '2025-08-17',
    })
  })

  it('続けて押すとさらに 12 か月前を取得する', async () => {
    const wrapper = await openDialog()
    listClosePeriods.mockResolvedValueOnce(olderPeriods())
    await wrapper.get('[data-testid="monthly-close-load-older"]').trigger('click')
    await flushPromises()
    listClosePeriods.mockResolvedValueOnce({ items: [] })
    await wrapper.get('[data-testid="monthly-close-load-older"]').trigger('click')
    await flushPromises()
    expect(listClosePeriods).toHaveBeenLastCalledWith(10, '2023-11', '2024-10')
  })

  it('境界変更（409 SHIFT_BUDGET_040）の読み直しは遡った範囲ごと取り直し、選んだ古い期間を保つ', async () => {
    const wrapper = await openDialog()
    listClosePeriods.mockResolvedValueOnce(olderPeriods())
    await wrapper.get('[data-testid="monthly-close-load-older"]').trigger('click')
    await flushPromises()
    periodSelect(wrapper).vm.$emit('update:modelValue', '2025-08')
    await flushPromises()
    executeMonthlyClose.mockRejectedValueOnce(
      Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'SHIFT_BUDGET_040' } } }),
    )
    listClosePeriods.mockResolvedValueOnce({ items: [...olderPeriods().items, ...periods().items] })
    await executeButton(wrapper)!.trigger('click')
    await flushPromises()

    expect(listClosePeriods).toHaveBeenLastCalledWith(10, '2024-11', '2026-12')
    expect(periodSelect(wrapper).props('modelValue')).toBe('2025-08')
  })

  it('前の期間の取得に失敗したらエラーを通知し、表示中の一覧と選択は変えない', async () => {
    const wrapper = await openDialog()
    listClosePeriods.mockRejectedValueOnce(new Error('network'))
    await wrapper.get('[data-testid="monthly-close-load-older"]').trigger('click')
    await flushPromises()
    expect(notifyError).toHaveBeenCalledTimes(1)
    const options = periodSelect(wrapper).props('options') as { value: string }[]
    expect(options.map(o => o.value)).toEqual(['2026-09', '2026-10', '2026-11', '2026-12'])
    expect(periodSelect(wrapper).props('modelValue')).toBe('2026-11')
  })
})

/**
 * CMP-260909-2152 Codex 検分 r21 P3: 「前の期間を表示」の取得中に締めを実行させない（同時実行を防ぐ）。
 * 締めの 040 の読み直しが取得の世代を進めた場合も、読み直しの時点でローディングを外し、続けて遡れるようにする。
 */
describe('CMP-260909-2152 r21 P3 前の期間の取得と締めを同時に走らせない', () => {
  it('前の期間の取得中は実行ボタンを無効にし、取得が終われば実行できる', async () => {
    const wrapper = await openDialog()
    const pending = deferred<{ items: unknown[] }>()
    listClosePeriods.mockReturnValueOnce(pending.promise)
    await wrapper.get('[data-testid="monthly-close-load-older"]').trigger('click')
    await flushPromises()

    const exec = executeButton(wrapper)
    expect(exec!.attributes('disabled')).toBeDefined()
    await exec!.trigger('click')
    await flushPromises()
    expect(executeMonthlyClose).not.toHaveBeenCalled()

    pending.resolve({ items: [] })
    await flushPromises()
    expect(executeButton(wrapper)!.attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-testid="monthly-close-load-older"]').attributes('disabled')).toBeUndefined()
  })

  it('遡り取得が未完了のまま境界変更（040）の読み直しが走ると、読み直しが遡り取得を無効にしてローディングを外し、後着応答の後も再び遡れる', async () => {
    const wrapper = await openDialog()
    // 締めを送信（応答は保留）
    let rejectClose!: (e: unknown) => void
    executeMonthlyClose.mockReturnValueOnce(new Promise((_, reject) => { rejectClose = reject }))
    await executeButton(wrapper)!.trigger('click')
    await flushPromises()
    // 送信中は遡りボタンが無効だが、その防御をすり抜けて遡り取得が走った状態を作る（関数側の世代とローディングの扱いを検証する）
    const older = deferred<{ items: unknown[] }>()
    listClosePeriods.mockReturnValueOnce(older.promise)
    const loadOlderButton = wrapper.findAllComponents(Button)
      .find(c => c.attributes('data-testid') === 'monthly-close-load-older')
    expect(loadOlderButton, 'monthly-close-load-older').toBeDefined()
    loadOlderButton!.vm.$emit('click', new MouseEvent('click'))
    await flushPromises()
    expect(listClosePeriods).toHaveBeenCalledTimes(2)

    // 締めが 040 で返り、期間一覧の読み直しが遡り取得を無効にする
    listClosePeriods.mockResolvedValueOnce(periods())
    rejectClose(Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'SHIFT_BUDGET_040' } } }))
    await flushPromises()
    expect(listClosePeriods).toHaveBeenCalledTimes(3)

    // 無効になった遡り取得の応答が後着しても一覧へ反映せず、ローディングも残らない
    older.resolve({
      items: [{ period_key: '2025-08', period_start: '2025-07-18', period_end: '2025-08-17', closing_day: 17, ended: true }],
    })
    await flushPromises()
    const options = periodSelect(wrapper).props('options') as { value: string }[]
    expect(options.map(o => o.value)).not.toContain('2025-08')

    // 再び遡れる（ボタンはローディング・無効のままにならず、押すと取得する）
    expect(loadOlderButton!.props('loading')).toBe(false)
    const loadOlder = wrapper.get('[data-testid="monthly-close-load-older"]')
    expect(loadOlder.attributes('disabled')).toBeUndefined()
    listClosePeriods.mockResolvedValueOnce({ items: [] })
    await loadOlder.trigger('click')
    await flushPromises()
    expect(listClosePeriods).toHaveBeenCalledTimes(4)
    expect(listClosePeriods).toHaveBeenLastCalledWith(10, '2024-11', '2025-10')
  })
})
