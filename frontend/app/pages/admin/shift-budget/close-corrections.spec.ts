import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, reactive, ref } from 'vue'
import Select from 'primevue/select'
import CloseCorrections from './close-corrections.vue'
import {
  ADDED_ID,
  addRow,
  apiError,
  confirmed,
  deferred,
  historyPage,
  masked,
  original,
  periods,
  reverseAddRow,
  reverseReversalRow,
  row,
} from '../../../../tests/unit/fixtures/shiftBudgetCorrections'

/**
 * CMP-260909-2152 訂正画面（/admin/shift-budget/close-corrections）の試練。
 * モックは API と、組織・権限・URL の境界だけ。応答は BE の形（snake_case、VIEW は金額系が null）。
 */

const scope = reactive({ current: { type: 'organization', id: '10' }, loadFromStorage: vi.fn() })
const route = reactive({
  path: '/admin/shift-budget/close-corrections',
  fullPath: '/admin/shift-budget/close-corrections',
  name: 'admin-shift-budget-close-corrections',
  params: {},
  meta: {},
  hash: '',
  query: { allocationId: '1', month: '2026-06' } as Record<string, string>,
})
const canManageBudget = ref(true)
const canViewBudget = ref(true)
const ensureLoaded = vi.fn(async () => {})
const navigateToMock = vi.fn()
const api = {
  getAllocation: vi.fn(),
  listAllocationClosePeriods: vi.fn(),
  listMonthlyCloseCorrections: vi.fn(),
  listConfirmedConsumptions: vi.fn(),
  createMonthlyCloseCorrection: vi.fn(),
  reverseMonthlyCloseCorrection: vi.fn(),
}
const notifySuccess = vi.fn()
const notifyError = vi.fn()
const notifyWarn = vi.fn()

mockNuxtImport('useScopeStore', () => () => scope)
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigateToMock(...args))
mockNuxtImport('useNotification', () => () => ({ error: notifyError, success: notifySuccess, info: vi.fn(), warn: notifyWarn }))
mockNuxtImport('useShiftBudgetApi', () => () => api)
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget, canViewBudget, ensureLoaded }),
}))

const InlineDialog = defineComponent({
  props: { visible: Boolean, header: { type: String, default: '' } },
  emits: ['update:visible'],
  template: '<div v-if="visible"><h2 data-testid="dialog-header">{{ header }}</h2><slot /><slot name="footer" /></div>',
})

type Wrapper = Awaited<ReturnType<typeof mountSuspended>>

const t = (key: string, params: Record<string, unknown> = {}) => useNuxtApp().$i18n.t(key, params)
const find = (w: Wrapper, id: string) => w.find(`[data-testid="${id}"]`)
const exists = (w: Wrapper, id: string) => find(w, id).exists()
/** 桁区切りを除いた本文。 */
const plain = (w: Wrapper, id: string) => find(w, id).text().replace(/,/g, '')
const disabled = (w: Wrapper, id: string) => find(w, id).attributes('disabled') !== undefined

async function click(w: Wrapper, id: string) {
  await find(w, id).trigger('click')
  await flushPromises()
}
async function fill(w: Wrapper, id: string, value: string) {
  await find(w, id).setValue(value)
  await flushPromises()
}

async function mountPage() {
  const wrapper = await mountSuspended(CloseCorrections, { global: { stubs: { Dialog: InlineDialog } } })
  await flushPromises()
  return wrapper
}

/** 履歴の応答を差し替える（全件を1ページで返す）。 */
function history(items: Parameters<typeof historyPage>[0], closeOver: Parameters<typeof historyPage>[1] = {}) {
  api.listMonthlyCloseCorrections.mockResolvedValue(historyPage(items, closeOver))
}

/** 元明細 60 の「訂正」ダイアログを開き、3 時間・理由を入れる。 */
async function openModify(w: Wrapper, hours = '3', reason = '打刻の誤り') {
  await click(w, 'correction-line-modify-original-60')
  await fill(w, 'correction-hours', hours)
  await fill(w, 'correction-reason', reason)
}

const sentBody = (n = 0) => api.createMonthlyCloseCorrection.mock.calls[n]![3] as Record<string, unknown>

beforeEach(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
  scope.current = { type: 'organization', id: '10' }
  route.query = { allocationId: '1', month: '2026-06' }
  canManageBudget.value = true
  canViewBudget.value = true
  ensureLoaded.mockReset().mockImplementation(async () => {})
  navigateToMock.mockReset()
  notifySuccess.mockReset()
  notifyError.mockReset()
  notifyWarn.mockReset()
  api.getAllocation.mockReset().mockResolvedValue({ id: 1, currency: 'JPY' })
  api.listAllocationClosePeriods.mockReset()
    .mockResolvedValue(periods(['2026-05', true], ['2026-06', true], ['2026-07', false]))
  api.listMonthlyCloseCorrections.mockReset().mockResolvedValue(historyPage([]))
  api.listConfirmedConsumptions.mockReset().mockResolvedValue(confirmed([
    original(),
    original({ id: 61, user_id: 24, work_date: '2026-06-19' }),
  ]))
  api.createMonthlyCloseCorrection.mockReset().mockResolvedValue({ id: 'new', kind: 'MODIFY', line_kind: 'ORIGINAL' })
  api.reverseMonthlyCloseCorrection.mockReset().mockResolvedValue({ id: 'rev', kind: 'REVERSAL' })
})

describe('締め期間の選択と見出し', () => {
  it('UI-0: month を省略すると締め済みの最新の期間を読む', async () => {
    route.query = { allocationId: '1' }
    await mountPage()
    expect(api.listMonthlyCloseCorrections).toHaveBeenCalledWith(10, 1, '2026-06', 0, 100)
  })

  it('UI-0: 未締めの月を指定したら未締めの案内を出し、別の月を読まない', async () => {
    route.query = { allocationId: '1', month: '2026-07' }
    const w = await mountPage()
    expect(exists(w, 'close-corrections-not-closed')).toBe(true)
    expect(api.listMonthlyCloseCorrections).not.toHaveBeenCalled()
  })

  it('UI-0: 全期間が未締めなら未締めの案内', async () => {
    route.query = { allocationId: '1' }
    api.listAllocationClosePeriods.mockResolvedValue(periods(['2026-06', false]))
    const w = await mountPage()
    expect(exists(w, 'close-corrections-not-closed')).toBe(true)
    expect(api.listMonthlyCloseCorrections).not.toHaveBeenCalled()
  })

  it('UI-19: 締めた時点・締め後・訂正後の合計を API の値のまま分けて出し、追加額は訂正累計の内訳と示す', async () => {
    history([addRow()], { close: { posted_total: 27001 } })
    const w = await mountPage()
    expect(plain(w, 'close-summary-original-amount')).toContain('18000')
    expect(plain(w, 'close-summary-line-count')).toContain('3')
    expect(plain(w, 'close-summary-added-count')).toContain('1')
    expect(plain(w, 'close-summary-added-amount')).toContain('12000')
    expect(plain(w, 'close-summary-correction-total')).toContain('9000')
    // 18000 + 9000（や + 12000）を画面で足さず posted_total を出す
    expect(plain(w, 'close-summary-posted-total')).toContain('27001')
    expect(w.text()).toContain(t('shiftBudget.corrections.addedIsBreakdown'))
  })

  it('UI-21: 元明細 0 件の締め・訂正 0 件でも、締めの事実を出して空表示にする', async () => {
    api.listConfirmedConsumptions.mockResolvedValue(confirmed([]))
    history([], { close: {
      original_amount: 0, original_line_count: 0, revision: 0, posted_total: 0,
      added_count: 0, added_amount: 0, correction_delta_total: 0,
    } })
    const w = await mountPage()
    expect(plain(w, 'close-summary-original-amount')).toContain('0')
    expect(exists(w, 'close-summary-closed-at')).toBe(true)
    expect(exists(w, 'correction-history-empty')).toBe(true)
    expect(exists(w, 'correction-lines-empty')).toBe(true)
    expect(exists(w, 'close-corrections-load-error')).toBe(false)
    expect(exists(w, 'close-corrections-not-closed')).toBe(false)
  })
})

describe('権限と URL 直打ち', () => {
  it('UI-1: BUDGET_VIEW のみは見出しと履歴だけ。金額系の欄・明細・操作は DOM に無く、確定明細を呼ばない', async () => {
    canManageBudget.value = false
    history([masked(row())])
    const w = await mountPage()
    expect(exists(w, 'close-summary-posted-total')).toBe(true)
    expect(exists(w, 'history-row-corr-1')).toBe(true)
    expect(find(w, 'history-row-corr-1').text()).toContain('打刻の誤り')
    expect(exists(w, 'history-row-corr-1-delta')).toBe(false)
    expect(exists(w, 'close-corrections-view-only')).toBe(true)
    expect(exists(w, 'correction-lines')).toBe(false)
    expect(exists(w, 'history-values-corr-1')).toBe(false)
    expect(w.findAll('[data-testid^="correction-line-"]')).toHaveLength(0)
    expect(w.findAll('[data-testid^="history-reverse-"]')).toHaveLength(0)
    expect(api.listConfirmedConsumptions).not.toHaveBeenCalled()
  })

  it('UI-1: BUDGET_VIEW のみは行ごとの増減額の欄を出さず、月全体の増減の合計と権限の案内を出す', async () => {
    canManageBudget.value = false
    history([row(), reverseAddRow(), row({ id: 'corr-zero', revision: 3, posted_delta: 0 })].map(masked))
    const w = await mountPage()
    expect(plain(w, 'close-summary-correction-total')).toContain('9000')
    expect(w.findAll('[data-testid^="history-row-"][data-testid$="-delta"]')).toHaveLength(0)
    for (const id of ['corr-1', 'corr-rev-1', 'corr-zero']) {
      const text = find(w, `history-row-${id}`).text()
      expect(text).not.toContain(t('shiftBudget.corrections.delta'))
      expect(text).not.toContain('null')
    }
    expect(find(w, 'correction-history-values-hidden').text())
      .toBe(t('shiftBudget.corrections.valuesHidden'))
  })

  it('UI-1: BUDGET_ADMIN には行ごとの増減額を正・負・0 とも出し、権限の案内は出さない', async () => {
    history([row(), reverseAddRow(), row({ id: 'corr-zero', revision: 3, posted_delta: 0 })])
    const w = await mountPage()
    expect(plain(w, 'history-row-corr-1-delta')).toContain('+3000')
    expect(plain(w, 'history-row-corr-rev-1-delta')).toContain('-12000')
    expect(plain(w, 'history-row-corr-zero-delta')).toMatch(/: 0 /)
    expect(exists(w, 'correction-history-values-hidden')).toBe(false)
  })

  it('UI-1: BUDGET_VIEW のみは応答に値が入っていても行ごとの増減額の欄を出さない', async () => {
    canManageBudget.value = false
    history([row()])
    const w = await mountPage()
    expect(exists(w, 'history-row-corr-1')).toBe(true)
    expect(exists(w, 'history-row-corr-1-delta')).toBe(false)
  })

  it('UI-1: BUDGET_ADMIN の表示でも値が無い行は増減額の欄を出さない', async () => {
    history([masked(row())])
    const w = await mountPage()
    expect(exists(w, 'history-row-corr-1')).toBe(true)
    expect(exists(w, 'history-row-corr-1-delta')).toBe(false)
  })

  it('UI-1: BUDGET_ADMIN には前後の時間・時給・金額を出す', async () => {
    history([row()])
    const w = await mountPage()
    const values = plain(w, 'history-values-corr-1')
    for (const v of ['2', '3', '3000', '6000', '9000']) expect(values).toContain(v)
  })

  it('UI-13: 組織の権限が確定するまで何も呼ばない', async () => {
    const gate = deferred<undefined>()
    ensureLoaded.mockImplementation(() => gate.promise)
    await mountPage()
    for (const fn of Object.values(api)) expect(fn).not.toHaveBeenCalled()
    gate.resolve(undefined)
    await flushPromises()
    expect(api.listMonthlyCloseCorrections).toHaveBeenCalledTimes(1)
  })

  it('UI-13: 予算の閲覧権限が無ければ何も呼ばず、ダッシュボードへ戻す', async () => {
    canViewBudget.value = false
    canManageBudget.value = false
    const w = await mountPage()
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
    for (const fn of Object.values(api)) expect(fn).not.toHaveBeenCalled()
    expect(exists(w, 'close-summary-posted-total')).toBe(false)
  })

  it('UI-13: 組織スコープでなければ組織の選択を案内する', async () => {
    scope.current = { type: 'personal', id: '' }
    const w = await mountPage()
    expect(w.text()).toContain(t('shiftBudget.scope.selectOrganization'))
    for (const fn of Object.values(api)) expect(fn).not.toHaveBeenCalled()
  })

  it.each([undefined, '', 'abc', '0', '-1', '1.5'])('UI-13: allocationId=%j は無効な指定の案内だけ', async (id) => {
    route.query = id === undefined ? {} : { allocationId: id }
    const w = await mountPage()
    expect(exists(w, 'close-corrections-invalid')).toBe(true)
    for (const fn of Object.values(api)) expect(fn).not.toHaveBeenCalled()
  })

  it.each(['2026-13', 'abc', '2025-01'])('UI-0: month=%j は無効な指定の案内で、履歴を読まない', async (month) => {
    route.query = { allocationId: '1', month }
    const w = await mountPage()
    expect(exists(w, 'close-corrections-invalid')).toBe(true)
    expect(api.listMonthlyCloseCorrections).not.toHaveBeenCalled()
  })

  it('UI-13: 他組織の割当は、データも操作も出さず BE の理由を出す', async () => {
    const error = apiError(404, 'SHIFT_BUDGET_002', '割当が見つかりません')
    api.getAllocation.mockRejectedValue(error)
    api.listAllocationClosePeriods.mockRejectedValue(error)
    const w = await mountPage()
    expect(find(w, 'close-corrections-load-error').text()).toContain('割当が見つかりません')
    expect(exists(w, 'close-summary-posted-total')).toBe(false)
    expect(exists(w, 'correction-lines')).toBe(false)
    expect(api.listMonthlyCloseCorrections).not.toHaveBeenCalled()
  })
})

describe('未締め・取得失敗・0件', () => {
  it('UI-11: 409 BUDGET_024 は未締めの案内（エラーにも空表示にもしない）', async () => {
    api.listMonthlyCloseCorrections.mockRejectedValue(apiError(409, 'BUDGET_024'))
    const w = await mountPage()
    expect(exists(w, 'close-corrections-not-closed')).toBe(true)
    expect(exists(w, 'close-corrections-load-error')).toBe(false)
    expect(exists(w, 'correction-history-empty')).toBe(false)
  })

  it('未締めの月を開いたら、どの月の話か分かるように締め期間の選択欄にその月を示す', async () => {
    route.query = { allocationId: '1', month: '2026-07' }
    const w = await mountPage()
    expect(exists(w, 'close-corrections-not-closed')).toBe(true)
    expect(w.findComponent(Select).props('modelValue')).toBe('2026-07')
  })

  it('UI-11: 取得失敗は再試行つきのエラーで、再試行で表示できる', async () => {
    api.listMonthlyCloseCorrections.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const w = await mountPage()
    expect(exists(w, 'close-corrections-load-error')).toBe(true)
    expect(exists(w, 'correction-history-empty')).toBe(false)
    expect(exists(w, 'close-corrections-not-closed')).toBe(false)
    await find(w, 'close-corrections-load-error').find('button').trigger('click')
    await flushPromises()
    expect(exists(w, 'close-corrections-load-error')).toBe(false)
    expect(exists(w, 'correction-history-empty')).toBe(true)
  })

  it('UI-11: 確定明細の取得失敗を「明細0件」にしない', async () => {
    api.listConfirmedConsumptions.mockRejectedValue(new TypeError('Failed to fetch'))
    const w = await mountPage()
    expect(exists(w, 'close-corrections-load-error')).toBe(true)
    expect(exists(w, 'correction-lines-empty')).toBe(false)
  })

  it.each(['BUDGET_025', 'BUDGET_033'])('UI-8: 取得で 409 %s なら期間全体の操作を止めて理由を出す', async (code) => {
    api.listMonthlyCloseCorrections.mockRejectedValue(apiError(409, code))
    const w = await mountPage()
    expect(w.text()).toContain(`理由:${code}`)
    expect(w.findAll('[data-testid^="correction-line-modify-"]')).toHaveLength(0)
    expect(w.findAll('[data-testid^="correction-line-cancel-"]')).toHaveLength(0)
  })
})

describe('訂正・取消の登録', () => {
  it('UI-2: 元明細の訂正を MODIFY・ORIGINAL・表示中の revision で送り、見出し・明細・履歴を取り直す', async () => {
    const w = await mountPage()
    await openModify(w)
    history([row({ id: 'new', revision: 6 })], { close: { revision: 6, posted_total: 30000 } })
    await click(w, 'correction-submit')

    expect(api.createMonthlyCloseCorrection).toHaveBeenCalledWith(10, 1, '2026-06', expect.objectContaining({
      kind: 'MODIFY', line_kind: 'ORIGINAL', consumption_id: 60, hours: 3, hourly_rate: 3000,
      reason: '打刻の誤り', expected_revision: 5,
    }))
    expect(sentBody().command_id).toMatch(/^[0-9a-f-]{36}$/)
    expect(notifySuccess).toHaveBeenCalledTimes(1)
    expect(exists(w, 'correction-submit')).toBe(false)
    expect(plain(w, 'close-summary-posted-total')).toContain('30000')
    expect(plain(w, 'correction-line-original-60-hours')).toContain('3')
    expect(plain(w, 'correction-line-original-60-amount')).toContain('9000')
    expect(exists(w, 'history-row-new')).toBe(true)
  })

  it('UI-3: 追加明細の訂正は line_kind=ADDED・added_line_id で送る', async () => {
    history([addRow()])
    const w = await mountPage()
    expect(exists(w, `correction-line-added-badge-added-${ADDED_ID}`)).toBe(true)
    await click(w, `correction-line-modify-added-${ADDED_ID}`)
    await fill(w, 'correction-hours', '5')
    await fill(w, 'correction-reason', '延長')
    await click(w, 'correction-submit')
    expect(sentBody()).toMatchObject({ kind: 'MODIFY', line_kind: 'ADDED', added_line_id: ADDED_ID, hours: 5 })
    expect(sentBody().consumption_id ?? null).toBeNull()
  })

  it('UI-3: 追加明細の取消は CANCEL・ADDED・added_line_id で送る', async () => {
    history([addRow()])
    const w = await mountPage()
    await click(w, `correction-line-cancel-added-${ADDED_ID}`)
    await fill(w, 'correction-reason', '勤務していない')
    await click(w, 'correction-submit')
    expect(sentBody()).toMatchObject({ kind: 'CANCEL', line_kind: 'ADDED', added_line_id: ADDED_ID, expected_revision: 5 })
  })

  it('UI-4: 元明細の取消は CANCEL で送る', async () => {
    const w = await mountPage()
    await click(w, 'correction-line-cancel-original-61')
    await fill(w, 'correction-reason', '欠勤')
    await click(w, 'correction-submit')
    expect(sentBody()).toMatchObject({ kind: 'CANCEL', line_kind: 'ORIGINAL', consumption_id: 61, reason: '欠勤' })
  })

  it('UI-4: 最新の訂正だけに取消ボタンがあり、reversals API で送る', async () => {
    history([
      row({ id: 'c1', revision: 1 }),
      row({ id: 'c2', revision: 2, after_hours: 4, after_amount: 12000 }),
    ])
    const w = await mountPage()
    expect(exists(w, 'history-reverse-c1')).toBe(false)
    await click(w, 'history-reverse-c2')
    await fill(w, 'correction-reason', '戻す')
    await click(w, 'correction-submit')
    expect(api.reverseMonthlyCloseCorrection).toHaveBeenCalledWith(10, 1, '2026-06', 'c2',
      { command_id: expect.any(String), expected_revision: 5, reason: '戻す' })
    expect(api.createMonthlyCloseCorrection).not.toHaveBeenCalled()
  })

  it('UI-4: ADD→取消の取消→さらに取消の取消ができる', async () => {
    history([addRow(), reverseAddRow()])
    const w = await mountPage()
    // ABSENT: 明細には出さず、履歴から戻す
    expect(exists(w, `correction-line-added-${ADDED_ID}`)).toBe(false)
    expect(exists(w, `history-reverse-${ADDED_ID}`)).toBe(false)
    await click(w, 'history-reverse-corr-rev-1')
    await fill(w, 'correction-reason', 'やはり追加する')
    history([addRow(), reverseAddRow(), reverseReversalRow()], { close: { revision: 6 } })
    await click(w, 'correction-submit')

    expect(api.reverseMonthlyCloseCorrection.mock.calls[0]![3]).toBe('corr-rev-1')
    expect(exists(w, `correction-line-added-${ADDED_ID}`)).toBe(true)
    expect(exists(w, 'history-reverse-corr-rev-1')).toBe(false)
    expect(exists(w, 'history-reverse-corr-rev-2')).toBe(true)
  })

  it('UI-5: CONFIRMED は訂正と取消、CANCELLED は訂正だけ（同値で復活できる）', async () => {
    history([row({ id: 'c1', kind: 'CANCEL', after_hours: 2, after_amount: 0, after_line_status: 'CANCELLED' })])
    const w = await mountPage()
    expect(exists(w, 'correction-line-cancel-original-61')).toBe(true)
    expect(exists(w, 'correction-line-modify-original-61')).toBe(true)
    expect(exists(w, 'correction-line-cancel-original-60')).toBe(false)
    expect(exists(w, 'correction-line-modify-original-60')).toBe(true)
    await click(w, 'correction-line-modify-original-60')
    await fill(w, 'correction-reason', '復活')
    expect(disabled(w, 'correction-submit')).toBe(false)
    await click(w, 'correction-submit')
    expect(sentBody()).toMatchObject({ kind: 'MODIFY', consumption_id: 60, hours: 2, hourly_rate: 3000 })
  })

  it('UI-6: 理由が空白のみ・時間0・変更なしは送れない。時給0は送れる', async () => {
    const w = await mountPage()
    await openModify(w, '3', '   ')
    expect(disabled(w, 'correction-submit')).toBe(true)
    await fill(w, 'correction-reason', '理由')
    await fill(w, 'correction-hours', '0')
    expect(disabled(w, 'correction-submit')).toBe(true)
    await fill(w, 'correction-hours', '2')
    expect(disabled(w, 'correction-submit')).toBe(true)
    await fill(w, 'correction-rate', '')
    expect(disabled(w, 'correction-submit')).toBe(true)
    await fill(w, 'correction-rate', '0')
    expect(disabled(w, 'correction-submit')).toBe(false)
    await click(w, 'correction-submit')
    expect(sentBody()).toMatchObject({ hours: 2, hourly_rate: 0 })
  })

  it('UI-22: 訂正・取消・取消の取消の入力欄に、予算の閲覧者にも見える旨を示す', async () => {
    history([row({ id: 'c1', consumption_id: 61 })])
    const w = await mountPage()
    for (const opener of ['correction-line-modify-original-60', 'correction-line-cancel-original-60', 'history-reverse-c1']) {
      await click(w, opener)
      expect(find(w, 'correction-visibility-note').text()).toBe(t('shiftBudget.corrections.visibilityNote'))
      await click(w, 'correction-dialog-cancel')
    }
  })
})

describe('二重送信・再送・競合', () => {
  it('UI-7: 送信中に二度押しても API は1回', async () => {
    const pending = deferred<unknown>()
    api.createMonthlyCloseCorrection.mockReturnValue(pending.promise)
    const w = await mountPage()
    await openModify(w)
    const submit = find(w, 'correction-submit')
    submit.trigger('click')
    submit.trigger('click')
    await flushPromises()
    await submit.trigger('click')
    expect(api.createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
  })

  it('UI-7: 通信断の後の再送は初回の要求をそのまま送り、内容を変えたら新しい command_id', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValue(new TypeError('Failed to fetch'))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    expect(exists(w, 'correction-dialog-error')).toBe(true)
    await click(w, 'correction-submit')
    expect(sentBody(1)).toEqual(sentBody(0))
    await fill(w, 'correction-hours', '4')
    await click(w, 'correction-submit')
    expect(sentBody(2).command_id).not.toBe(sentBody(0).command_id)
    expect(sentBody(2).hours).toBe(4)
  })

  it('UI-8: 409 BUDGET_026 は取り直して、新しい command_id と最新の revision で再操作させる', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValueOnce(apiError(409, 'BUDGET_026'))
    const w = await mountPage()
    await openModify(w)
    history([row({ id: 'other', consumption_id: 61 })], { close: { revision: 6 } })
    await click(w, 'correction-submit')

    expect(api.listMonthlyCloseCorrections).toHaveBeenCalledTimes(2)
    expect(exists(w, 'close-corrections-conflict')).toBe(true)
    expect(exists(w, 'history-row-other')).toBe(true)
    await click(w, 'correction-submit')
    expect(sentBody(1).expected_revision).toBe(6)
    expect(sentBody(1).command_id).not.toBe(sentBody(0).command_id)
  })

  it.each([[404, 'BUDGET_028'], [409, 'BUDGET_029'], [409, 'BUDGET_030'], [409, 'BUDGET_031']] as const)(
    'UI-8: %i %s は最新を取り直す',
    async (status, code) => {
      history([row()])
      api.reverseMonthlyCloseCorrection.mockRejectedValue(apiError(status, code))
      const w = await mountPage()
      await click(w, 'history-reverse-corr-1')
      await fill(w, 'correction-reason', '戻す')
      await click(w, 'correction-submit')
      expect(api.listMonthlyCloseCorrections).toHaveBeenCalledTimes(2)
      expect(exists(w, 'close-corrections-conflict')).toBe(true)
    },
  )

  it.each(['BUDGET_025', 'BUDGET_033'])('UI-8: 登録で 409 %s なら期間全体の操作を止めて理由を出す', async (code) => {
    api.createMonthlyCloseCorrection.mockRejectedValue(apiError(409, code))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    expect(find(w, 'close-corrections-blocked').text()).toContain(`理由:${code}`)
    expect(w.findAll('[data-testid^="correction-line-modify-"]')).toHaveLength(0)
    expect(w.findAll('[data-testid^="correction-line-cancel-"]')).toHaveLength(0)
  })

  it.each([
    [400, 'BUDGET_035'], [400, 'SHIFT_BUDGET_043'], [404, 'BUDGET_027'],
    [409, 'BUDGET_004'], [409, 'BUDGET_032'], [409, 'BUDGET_034'], [403, 'COMMON_002'],
  ] as const)('UI-8: %i %s は BE の理由をダイアログに出して閉じない', async (status, code) => {
    api.createMonthlyCloseCorrection.mockRejectedValue(apiError(status, code))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    expect(find(w, 'correction-dialog-error').text()).toContain(`理由:${code}`)
    expect(notifySuccess).not.toHaveBeenCalled()
  })

  it('UI-7: 登録成功後の再取得の失敗は登録失敗と言わず、再取得だけをやり直せる', async () => {
    const w = await mountPage()
    await openModify(w)
    api.listMonthlyCloseCorrections.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await click(w, 'correction-submit')

    // 登録は済んでいるが、最新の状態は確認できていない
    expect(notifyWarn).toHaveBeenCalledWith(t('shiftBudget.corrections.registeredButUnverified'))
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(notifyError).not.toHaveBeenCalledWith(t('shiftBudget.corrections.submitError'))
    expect(exists(w, 'correction-submit')).toBe(false)
    expect(exists(w, 'close-corrections-reload-failed')).toBe(true)
    history([row({ id: 'new' })], { close: { revision: 6 } })
    await click(w, 'close-corrections-reload')
    expect(exists(w, 'history-row-new')).toBe(true)
    expect(api.createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)
    // 後続の訂正が無ければ、通知を重ねて出さない
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(notifyWarn).toHaveBeenCalledTimes(1)
  })

  it('UI-7: 5xx も結果不明として、初回の要求をそのまま再送する', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValue(apiError(503, 'COMMON_999'))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    expect(find(w, 'correction-dialog-error').text()).toContain(t('shiftBudget.corrections.unknownResult'))
    await click(w, 'correction-submit')
    expect(sentBody(1)).toEqual(sentBody(0))
  })

  it('UI-7: 結果不明のまま閉じたら取り直し、同じ内容で開き直すと保留中の要求を再送し、内容を変えたら新しく送る', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValue(new TypeError('Failed to fetch'))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    history([], { close: { revision: 5 } })
    await click(w, 'correction-dialog-cancel')
    expect(api.listMonthlyCloseCorrections).toHaveBeenCalledTimes(2)
    expect(api.listConfirmedConsumptions).toHaveBeenCalledTimes(2)

    await openModify(w)
    await click(w, 'correction-submit')
    expect(sentBody(1)).toEqual(sentBody(0))
    history([row({ id: 'other', consumption_id: 61 })], { close: { revision: 6 } })
    await click(w, 'correction-dialog-cancel')
    await openModify(w, '4')
    await click(w, 'correction-submit')
    expect(sentBody(2).command_id).not.toBe(sentBody(0).command_id)
    expect(sentBody(2).expected_revision).toBe(6)
  })

  it('UI-7: 結果不明の取消が実は登録済みで、取消の取消の後に同じ取消を送ると新しい要求になる', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const w = await mountPage()
    await click(w, 'correction-line-cancel-original-60')
    await fill(w, 'correction-reason', '理由A')
    await click(w, 'correction-submit')

    const cancelled = row({
      id: 'c1', revision: 6, kind: 'CANCEL', reason: '理由A',
      after_hours: 0, after_amount: 0, after_line_status: 'CANCELLED',
    })
    history([cancelled], { close: { revision: 6 } })
    await click(w, 'correction-dialog-cancel')
    expect(exists(w, 'correction-line-cancel-original-60')).toBe(false)

    await click(w, 'history-reverse-c1')
    await fill(w, 'correction-reason', '戻す')
    history([cancelled, row({
      id: 'c2', revision: 7, kind: 'REVERSAL', reverses_correction_id: 'c1', after_hours: 2, after_amount: 6000,
    })], { close: { revision: 7 } })
    await click(w, 'correction-submit')

    await click(w, 'correction-line-cancel-original-60')
    await fill(w, 'correction-reason', '理由A')
    await click(w, 'correction-submit')
    expect(sentBody(1).command_id).not.toBe(sentBody(0).command_id)
    expect(sentBody(1).expected_revision).toBe(7)
  })

  it('UI-7: 結果不明の訂正が実は登録済みで、取消の取消の後に同じ訂正を送ると新しい要求になる', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')

    const modified = row({ id: 'c1', revision: 6 })
    history([modified], { close: { revision: 6 } })
    await click(w, 'correction-dialog-cancel')

    await click(w, 'history-reverse-c1')
    await fill(w, 'correction-reason', '戻す')
    history([modified, row({
      id: 'c2', revision: 7, kind: 'REVERSAL', reverses_correction_id: 'c1', after_hours: 2, after_amount: 6000,
    })], { close: { revision: 7 } })
    await click(w, 'correction-submit')

    await openModify(w)
    await click(w, 'correction-submit')
    expect(sentBody(1).command_id).not.toBe(sentBody(0).command_id)
    expect(sentBody(1).expected_revision).toBe(7)
  })

  it('UI-7: 捨てた要求の応答が遅れて届いても、新しい要求の保留を壊さない', async () => {
    const stale = deferred<unknown>()
    api.createMonthlyCloseCorrection
      .mockReturnValueOnce(stale.promise)
      .mockResolvedValueOnce({ id: 'other', kind: 'MODIFY', line_kind: 'ORIGINAL' })
      .mockRejectedValue(new TypeError('Failed to fetch'))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    await click(w, 'correction-dialog-cancel')
    // 別の明細の登録で取り直し、revision が進む
    history([row({ id: 'other', revision: 6, consumption_id: 61 })], { close: { revision: 6 } })
    await click(w, 'correction-line-modify-original-61')
    await fill(w, 'correction-hours', '3')
    await fill(w, 'correction-reason', '別の明細')
    await click(w, 'correction-submit')

    await openModify(w)
    await click(w, 'correction-submit')
    expect(sentBody(2).expected_revision).toBe(6)
    stale.reject(apiError(409, 'BUDGET_026'))
    await flushPromises()
    await click(w, 'correction-submit')
    expect(sentBody(3)).toEqual(sentBody(2))
  })

  it('UI-7: 締め期間を切り替えたら保留中の要求は捨てる', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValue(new TypeError('Failed to fetch'))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    for (const month of ['2026-05', '2026-06']) {
      w.findComponent(Select).vm.$emit('update:modelValue', month)
      await flushPromises()
    }
    await openModify(w)
    await click(w, 'correction-submit')
    expect(sentBody(1).command_id).not.toBe(sentBody(0).command_id)
  })

  it('UI-7: 登録成功後の再取得に失敗している間は、再読込以外の操作を無効にする', async () => {
    history([row({ id: 'c1', consumption_id: 61 })])
    const w = await mountPage()
    await openModify(w)
    api.listMonthlyCloseCorrections.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await click(w, 'correction-submit')

    for (const id of ['correction-line-modify-original-60', 'correction-line-cancel-original-60', 'history-reverse-c1']) {
      expect(disabled(w, id)).toBe(true)
    }
    expect(w.findComponent(Select).props('disabled')).toBe(true)
    expect(disabled(w, 'close-corrections-reload')).toBe(false)
    await click(w, 'close-corrections-reload')
    expect(disabled(w, 'correction-line-modify-original-60')).toBe(false)
  })
})

describe('100件を超える履歴', () => {
  const many = Array.from({ length: 101 }, (_, i) =>
    row({ id: `c${i + 1}`, revision: i + 1, after_hours: i === 100 ? 7 : 3, after_amount: i === 100 ? 21000 : 9000 }))

  it('UI-9: 101件目まで取り、現在値と最新の訂正を101件目で判定する', async () => {
    api.listMonthlyCloseCorrections.mockImplementation(async (_o, _a, _m, page: number, size: number) =>
      historyPage(many.slice(page * size, (page + 1) * size), { page, size, total: 101 }))
    const w = await mountPage()
    expect(plain(w, 'correction-line-original-60-hours')).toContain('7')
    expect(exists(w, 'history-reverse-c101')).toBe(true)
    expect(exists(w, 'history-reverse-c100')).toBe(false)
  })

  it('UI-9: 3回取り直しても revision が揃わない間は操作できない', async () => {
    let revision = 0
    api.listMonthlyCloseCorrections.mockImplementation(async (_o, _a, _m, page: number, size: number) =>
      historyPage(many.slice(page * size, (page + 1) * size), {
        close: { revision: revision++ }, page, size, total: 101,
      }))
    const w = await mountPage()
    expect(api.listMonthlyCloseCorrections).toHaveBeenCalledTimes(6)
    expect(exists(w, 'close-corrections-unstable')).toBe(true)
    expect(w.findAll('[data-testid^="correction-line-modify-"]')).toHaveLength(0)
    expect(w.findAll('[data-testid^="history-reverse-"]')).toHaveLength(0)
  })
})

describe('締め期間ごとの明細', () => {
  it('UI-10: 選んだ期間の元明細だけを並べ、期間キーが null の明細は操作できないと示す', async () => {
    api.listConfirmedConsumptions.mockResolvedValue(confirmed([
      original(),
      original({ id: 70, close_period_key: '2026-05', work_date: '2026-05-10' }),
      original({ id: 80, close_period_key: null }),
    ]))
    const w = await mountPage()
    expect(exists(w, 'correction-line-original-60')).toBe(true)
    expect(exists(w, 'correction-line-original-70')).toBe(false)
    expect(exists(w, 'correction-line-original-80')).toBe(true)
    expect(find(w, 'correction-line-period-unknown-original-80').text()).toBe(t('shiftBudget.corrections.periodUnknown'))
    expect(exists(w, 'correction-line-modify-original-80')).toBe(false)
    expect(exists(w, 'correction-line-cancel-original-80')).toBe(false)
  })
})

describe('古い応答', () => {
  const stale = historyPage([row({ id: 'stale' })], { close: { original_amount: 11111 } })
  const fresh = historyPage([row({ id: 'fresh' })], { close: { original_amount: 22222 } })

  it('UI-12: 期間を切り替えた後に届いた古い応答は捨てる', async () => {
    const slow = deferred<unknown>()
    api.listMonthlyCloseCorrections.mockImplementation((_o, _a, month: string) =>
      month === '2026-06' ? slow.promise : Promise.resolve(fresh))
    const w = await mountPage()
    w.findComponent(Select).vm.$emit('update:modelValue', '2026-05')
    await flushPromises()
    slow.resolve(stale)
    await flushPromises()
    expect(exists(w, 'history-row-fresh')).toBe(true)
    expect(exists(w, 'history-row-stale')).toBe(false)
    expect(plain(w, 'close-summary-original-amount')).toContain('22222')
  })

  it('UI-12: 組織を切り替えた後に届いた旧組織の応答は出さない', async () => {
    const slow = deferred<unknown>()
    api.listMonthlyCloseCorrections.mockImplementation((org: number) =>
      org === 10 ? slow.promise : Promise.reject(apiError(404, 'SHIFT_BUDGET_002')))
    const w = await mountPage()
    expect(api.listMonthlyCloseCorrections).toHaveBeenCalledWith(10, 1, '2026-06', 0, 100)
    scope.current = { type: 'organization', id: '11' }
    await flushPromises()
    expect(api.listMonthlyCloseCorrections).toHaveBeenCalledWith(11, 1, '2026-06', 0, 100)
    slow.resolve(stale)
    await flushPromises()
    expect(exists(w, 'history-row-stale')).toBe(false)
    expect(w.text().replace(/,/g, '')).not.toContain('11111')
  })

  it('UI-12: 閉じて別の明細を開いた後に届いた古い失敗は、今のダイアログを変えない', async () => {
    const slow = deferred<unknown>()
    api.createMonthlyCloseCorrection.mockReturnValueOnce(slow.promise)
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    await click(w, 'correction-dialog-cancel')
    await click(w, 'correction-line-modify-original-61')
    await fill(w, 'correction-hours', '6')
    await fill(w, 'correction-reason', '別の明細')
    slow.reject(apiError(409, 'BUDGET_034'))
    await flushPromises()
    expect(exists(w, 'correction-dialog-error')).toBe(false)
    expect(disabled(w, 'correction-submit')).toBe(false)
    await click(w, 'correction-submit')
    expect(sentBody(1)).toMatchObject({ consumption_id: 61, hours: 6 })
  })
})

describe('摘要と言語', () => {
  it('UI-18: 摘要コードは画面の言語に訳し、自由記述はそのまま出す', async () => {
    history([addRow(), row({ id: 'c2', revision: 2, content: '手入力の摘要' })])
    const w = await mountPage()
    expect(find(w, `history-row-${ADDED_ID}`).text()).toContain(t('shiftBudget.correctionContent.UNCOUNTED_SHIFT_ADD'))
    expect(w.text()).not.toContain('UNCOUNTED_SHIFT_ADD')
    expect(find(w, 'history-row-c2').text()).toContain('手入力の摘要')
  })

  it('UI-17: 英語表示では画面の文言に日本語が残らない', async () => {
    await useNuxtApp().$i18n.setLocale('en')
    history([addRow({ reason: 'skipped' }), row({ id: 'c2', revision: 2, reason: 'fix' })])
    const w = await mountPage()
    expect(w.text()).toContain(t('shiftBudget.corrections.title'))
    expect(w.text()).not.toContain('shiftBudget.')
    expect(w.text()).not.toMatch(/[\u3040-\u30ff\u4e00-\u9fff]/)
  })
})

/** 明細 60 を別の管理者が訂正した後の履歴（時給だけ 1500 へ）。 */
const othersChange = () => row({
  id: 'others', revision: 6, after_hours: 2, after_hourly_rate: 1500, after_amount: 3000,
})
const value = (w: Wrapper, id: string) => (find(w, id).element as HTMLInputElement).value
const reasonValue = (w: Wrapper) => (find(w, 'correction-reason').element as HTMLTextAreaElement).value

/** 明細 61 の訂正を送って閉じ、60 のダイアログを開く。返り値の resolve で 61 の応答が届く。 */
async function sendOtherThenOpen60(w: Wrapper) {
  const slow = deferred<unknown>()
  api.createMonthlyCloseCorrection.mockReturnValueOnce(slow.promise)
  await click(w, 'correction-line-modify-original-61')
  await fill(w, 'correction-hours', '6')
  await fill(w, 'correction-reason', '別の明細')
  await click(w, 'correction-submit')
  await click(w, 'correction-dialog-cancel')
  await openModify(w)
  return slow
}

describe('開いているダイアログの対象が他の操作で変わった', () => {
  it('別操作の成功の再取得で対象が変わったら、最新値を示し、未編集の欄を同期し、確認するまで送れない', async () => {
    const w = await mountPage()
    const slow = await sendOtherThenOpen60(w)
    history([othersChange()], { close: { revision: 6 } })
    slow.resolve({ id: 'x', kind: 'MODIFY' })
    await flushPromises()

    const latest = plain(w, 'correction-latest')
    expect(latest).toContain('1500')
    expect(latest).toContain(t('shiftBudget.corrections.lineStatus.CONFIRMED'))
    expect(value(w, 'correction-hours')).toBe('3')
    expect(value(w, 'correction-rate')).toBe('1500')
    expect(reasonValue(w)).toBe('打刻の誤り')
    expect(disabled(w, 'correction-submit')).toBe(true)
    await click(w, 'correction-submit')
    expect(api.createMonthlyCloseCorrection).toHaveBeenCalledTimes(1)

    await click(w, 'correction-confirm-latest')
    expect(exists(w, 'correction-latest')).toBe(false)
    await click(w, 'correction-submit')
    expect(sentBody(1)).toMatchObject({ consumption_id: 60, hours: 3, hourly_rate: 1500, expected_revision: 6 })
  })

  it('競合（BUDGET_026）で対象の時給が変わっていたら、確認するまで再送できない。さらに変わればまた確認を求める', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValue(apiError(409, 'BUDGET_026'))
    const w = await mountPage()
    await openModify(w)
    history([othersChange()], { close: { revision: 6 } })
    await click(w, 'correction-submit')
    expect(value(w, 'correction-rate')).toBe('1500')
    expect(disabled(w, 'correction-submit')).toBe(true)

    await click(w, 'correction-confirm-latest')
    expect(disabled(w, 'correction-submit')).toBe(false)
    history([othersChange(), row({ id: 'again', revision: 7, after_hours: 5, after_hourly_rate: 1500 })],
      { close: { revision: 7 } })
    await click(w, 'correction-submit')
    // 時間は利用者が触った欄なので入力を残す
    expect(value(w, 'correction-hours')).toBe('3')
    expect(exists(w, 'correction-latest')).toBe(true)
    expect(disabled(w, 'correction-submit')).toBe(true)
  })

  it('対象が操作できなくなったら閉じて理由を示す', async () => {
    const w = await mountPage()
    const slow = deferred<unknown>()
    api.createMonthlyCloseCorrection.mockReturnValueOnce(slow.promise)
    await openModify(w)
    await click(w, 'correction-submit')
    await click(w, 'correction-dialog-cancel')
    await click(w, 'correction-line-cancel-original-60')
    history([row({ id: 'x', revision: 6, kind: 'CANCEL', after_line_status: 'CANCELLED' })], { close: { revision: 6 } })
    slow.resolve({ id: 'x', kind: 'CANCEL' })
    await flushPromises()
    expect(exists(w, 'correction-submit')).toBe(false)
    expect(exists(w, 'close-corrections-target-gone')).toBe(true)
  })
})

describe('登録の応答と履歴の照合', () => {
  it('再送の応答の訂正が最新でなければ「登録しました」と言わず、後続の訂正を案内する', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce({ id: 'c1', kind: 'MODIFY' })
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    history([row({ id: 'c1', revision: 6 }), row({ id: 'c2', revision: 7, kind: 'REVERSAL', after_hours: 2 })],
      { close: { revision: 7 } })
    await click(w, 'correction-submit')
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(notifyWarn).toHaveBeenCalledWith(t('shiftBudget.corrections.registeredButSuperseded'))
  })
})

describe('古い送信の応答と操作停止', () => {
  async function staleThenOpen(w: Wrapper) {
    const slow = deferred<unknown>()
    api.createMonthlyCloseCorrection.mockReturnValueOnce(slow.promise)
    await openModify(w)
    await click(w, 'correction-submit')
    await click(w, 'correction-dialog-cancel')
    await click(w, 'correction-line-modify-original-61')
    await fill(w, 'correction-hours', '6')
    await fill(w, 'correction-reason', '別の明細')
    return slow
  }

  it.each(['BUDGET_024', 'BUDGET_025', 'BUDGET_033'])(
    '古い %s は再取得が成功すれば画面も今のダイアログも変えない', async (code) => {
      const w = await mountPage()
      const slow = await staleThenOpen(w)
      slow.reject(apiError(409, code))
      await flushPromises()
      expect(api.listMonthlyCloseCorrections).toHaveBeenCalledTimes(2)
      expect(exists(w, 'close-corrections-blocked')).toBe(false)
      expect(exists(w, 'close-corrections-not-closed')).toBe(false)
      expect(value(w, 'correction-hours')).toBe('6')
      expect(disabled(w, 'correction-submit')).toBe(false)
    })

  it.each(['BUDGET_024', 'BUDGET_025', 'BUDGET_033'])(
    '再取得も %s なら、入力を残したままダイアログにも理由を出して送れない', async (code) => {
      const w = await mountPage()
      const slow = await staleThenOpen(w)
      api.listMonthlyCloseCorrections.mockRejectedValue(apiError(409, code))
      slow.reject(apiError(409, code))
      await flushPromises()
      expect(find(w, 'correction-dialog-blocked').text()).toContain(`理由:${code}`)
      expect(value(w, 'correction-hours')).toBe('6')
      expect(disabled(w, 'correction-submit')).toBe(true)
    })

  it('送信中のダイアログで 409 BUDGET_025 を受けても入力を消さず、理由を示して送れない', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValue(apiError(409, 'BUDGET_025'))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    expect(find(w, 'correction-dialog-blocked').text()).toContain('理由:BUDGET_025')
    expect(value(w, 'correction-hours')).toBe('3')
    expect(disabled(w, 'correction-submit')).toBe(true)
  })
})

describe('競合後の再取得の失敗', () => {
  it('読み直した案内は出さず、ダイアログ内の再読込で取り直せて、入力は残る', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValueOnce(apiError(409, 'BUDGET_026'))
    const w = await mountPage()
    await openModify(w)
    api.listMonthlyCloseCorrections.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await click(w, 'correction-submit')
    expect(exists(w, 'close-corrections-conflict')).toBe(false)
    expect(exists(w, 'correction-dialog-reload-failed')).toBe(true)
    expect(value(w, 'correction-hours')).toBe('3')
    expect(disabled(w, 'correction-submit')).toBe(true)

    await click(w, 'correction-dialog-reload')
    expect(exists(w, 'correction-dialog-reload-failed')).toBe(false)
    expect(exists(w, 'close-corrections-conflict')).toBe(true)
    expect(value(w, 'correction-hours')).toBe('3')
    expect(disabled(w, 'correction-submit')).toBe(false)
  })
})

describe('無効な締め月', () => {
  it.each(['abc', '2026-13', ''])('month=%j は API を呼ぶ前に無効とする', async (month) => {
    route.query = { allocationId: '1', month }
    const w = await mountPage()
    expect(exists(w, 'close-corrections-invalid')).toBe(true)
    for (const fn of Object.values(api)) expect(fn).not.toHaveBeenCalled()
    expect(w.findComponent(Select).exists()).toBe(false)
  })

  it('割当の期間外の月は、期間の選択欄を出さない', async () => {
    route.query = { allocationId: '1', month: '2025-01' }
    const w = await mountPage()
    expect(exists(w, 'close-corrections-invalid')).toBe(true)
    expect(w.findComponent(Select).exists()).toBe(false)
  })
})

describe('金額の上限', () => {
  it('時間×時給が明細金額の上限を超える入力は理由を出して送れない', async () => {
    const w = await mountPage()
    await openModify(w, '999.99')
    await fill(w, 'correction-rate', '99999999.99')
    expect(w.text()).toContain(t('shiftBudget.corrections.errors.AMOUNT_TOO_LARGE'))
    expect(disabled(w, 'correction-submit')).toBe(true)
  })
})

describe('登録直後の履歴取得の失敗と後続の訂正', () => {
  it('再読込に成功した時点で後続の訂正があれば案内する', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce({ id: 'c1', kind: 'MODIFY' })
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    api.listMonthlyCloseCorrections.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await click(w, 'correction-submit')
    expect(notifyWarn).toHaveBeenCalledWith(t('shiftBudget.corrections.registeredButUnverified'))

    // 2回目の再読込の失敗では同じ案内を重ねない
    api.listMonthlyCloseCorrections.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await click(w, 'close-corrections-reload')
    expect(notifyWarn).toHaveBeenCalledTimes(1)

    history([row({ id: 'c1', revision: 6 }), row({ id: 'c2', revision: 7, kind: 'REVERSAL', after_hours: 2 })],
      { close: { revision: 7 } })
    await click(w, 'close-corrections-reload')
    expect(notifyWarn).toHaveBeenLastCalledWith(t('shiftBudget.corrections.registeredButSuperseded'))
    expect(notifySuccess).not.toHaveBeenCalled()
  })
})

describe('再競合で取り直しに失敗', () => {
  it('前回の「読み直しました」を残さない', async () => {
    api.createMonthlyCloseCorrection.mockRejectedValue(apiError(409, 'BUDGET_026'))
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    expect(exists(w, 'close-corrections-conflict')).toBe(true)

    api.listMonthlyCloseCorrections.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await click(w, 'correction-submit')
    expect(exists(w, 'correction-dialog-reload-failed')).toBe(true)
    expect(exists(w, 'close-corrections-conflict')).toBe(false)

    await click(w, 'correction-dialog-reload')
    expect(exists(w, 'close-corrections-conflict')).toBe(true)
  })
})

// CMP-260909-2152 検分4回目
describe('送信中の入力と、登録後に取り消された明細', () => {
  it('送信中は時間・時給・理由を編集できない', async () => {
    const pending = deferred<unknown>()
    api.createMonthlyCloseCorrection.mockReturnValue(pending.promise)
    const w = await mountPage()
    await openModify(w)
    const ids = ['correction-hours', 'correction-rate', 'correction-reason']
    expect(ids.map(id => disabled(w, id))).toEqual([false, false, false])
    await click(w, 'correction-submit')
    expect(ids.map(id => disabled(w, id))).toEqual([true, true, true])
    pending.reject(new TypeError('Failed to fetch'))
    await flushPromises()
    expect(ids.map(id => disabled(w, id))).toEqual([false, false, false])
  })

  it('結果不明の訂正が登録後に取り消され、値が元に戻っていても、確認を求める', async () => {
    const w = await mountPage()
    // 別の明細の送信が後から成功し、その取り直しで 60 の訂正と取消が見える
    const slow = await sendOtherThenOpen60(w)
    api.createMonthlyCloseCorrection.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await click(w, 'correction-submit')
    history([
      row({ id: 'c1', revision: 6 }),
      row({ id: 'c2', revision: 7, kind: 'REVERSAL', after_hours: 2, after_hourly_rate: 3000, after_amount: 6000 }),
    ], { close: { revision: 7 } })
    slow.resolve({ id: 'x', kind: 'MODIFY' })
    await flushPromises()

    expect(exists(w, 'correction-latest')).toBe(true)
    expect(disabled(w, 'correction-submit')).toBe(true)
  })
})

describe('操作ごとの言葉・何が起きるか・金額の見通し（アリシゼーションの指摘）', () => {
  /** 金額の行（桁区切りと空白の揺れを除く）。 */
  const preview = (w: Wrapper) => plain(w, 'correction-amount-preview')
  const change = (current: string, next: string) =>
    t('shiftBudget.corrections.amountChange', { current: `${current} JPY`, next: next === '-' ? '-' : `${next} JPY` })

  const OPENERS = {
    MODIFY: 'correction-line-modify-original-60',
    CANCEL: 'correction-line-cancel-original-60',
    REVERSE: 'history-reverse-corr-1',
  } as const

  it('明細の行は「計上を取り消す」、履歴は「この訂正を取り消す」', async () => {
    history([row({ consumption_id: 61 })])
    const w = await mountPage()
    expect(find(w, 'correction-line-cancel-original-60').text()).toBe('計上を取り消す')
    expect(find(w, 'history-reverse-corr-1').text()).toBe('この訂正を取り消す')
  })

  it.each([
    ['MODIFY', '勤務の訂正', '訂正を登録する', '訂正を登録しました'],
    ['CANCEL', '計上の取消', '計上を取り消す', '計上を取り消しました'],
    ['REVERSE', '訂正の取消', 'この訂正を取り消す', '訂正を取り消しました'],
  ] as const)('%s: ダイアログの題・説明・確定ボタン・成功の案内が操作に対応し、閉じるボタンは「閉じる」', async (mode, title, submit, done) => {
    history([row({ consumption_id: 61 })])
    const w = await mountPage()
    await click(w, OPENERS[mode])
    expect(find(w, 'dialog-header').text()).toBe(title)
    expect(find(w, 'correction-effect').text()).toBe(t(`shiftBudget.corrections.effect.${mode}`))
    expect(find(w, 'correction-submit').text()).toBe(submit)
    expect(find(w, 'correction-dialog-cancel').text()).toBe('閉じる')
    if (mode === 'MODIFY') await fill(w, 'correction-hours', '3')
    await fill(w, 'correction-reason', '理由')
    history([row({ id: mode === 'REVERSE' ? 'rev' : 'new', revision: 6, consumption_id: mode === 'REVERSE' ? 61 : 60 }), row({ consumption_id: 61 })],
      { close: { revision: 6 } })
    await click(w, 'correction-submit')
    expect(notifySuccess.mock.calls).toEqual([[done]])
  })

  it('訂正は入力した時間×時給を登録後の金額にし、入力が不正な間は出さない', async () => {
    const w = await mountPage()
    await click(w, 'correction-line-modify-original-60')
    await fill(w, 'correction-hours', '3')
    // 理由を書く前でも分かる
    expect(preview(w)).toBe(change('6000', '9000'))
    await fill(w, 'correction-hours', '2.75')
    await fill(w, 'correction-rate', '1234.56')
    expect(preview(w)).toBe(change('6000', '3395.04'))
    await fill(w, 'correction-hours', '0')
    expect(preview(w)).toBe(change('6000', '-'))
    await fill(w, 'correction-hours', '999.99')
    await fill(w, 'correction-rate', '99999999.99')
    expect(preview(w)).toBe(change('6000', '-'))
  })

  it('計上の取消の登録後は 0', async () => {
    const w = await mountPage()
    await click(w, 'correction-line-cancel-original-60')
    expect(preview(w)).toBe(change('6000', '0'))
  })

  it('訂正の取消は、訂正前の金額があればその値を登録後に出す', async () => {
    history([row()])
    const w = await mountPage()
    await click(w, 'history-reverse-corr-1')
    expect(preview(w)).toBe(change('9000', '6000'))
  })

  it('追加の取り消しを取り消す（明細に並ばない）ときは、0 から元の金額へ戻る', async () => {
    history([addRow(), reverseAddRow()])
    const w = await mountPage()
    await click(w, 'history-reverse-corr-rev-1')
    expect(preview(w)).toBe(change('0', '12000'))
  })

  it('訂正の取消で訂正前の金額が無ければ、金額は出さず説明だけにする', async () => {
    history([row({ before_amount: null })])
    const w = await mountPage()
    await click(w, 'history-reverse-corr-1')
    expect(exists(w, 'correction-effect')).toBe(true)
    expect(exists(w, 'correction-amount-preview')).toBe(false)
  })

  it('送信中は送った時点の見通しのまま。競合で最新が変われば最新の値を基に出し直す', async () => {
    const pending = deferred<unknown>()
    api.createMonthlyCloseCorrection.mockReturnValueOnce(pending.promise)
    const w = await mountPage()
    await openModify(w)
    await click(w, 'correction-submit')
    expect(preview(w)).toBe(change('6000', '9000'))
    history([row({ id: 'other', revision: 6, after_hours: 4, after_amount: 12000 })], { close: { revision: 6 } })
    pending.reject(apiError(409, 'BUDGET_026'))
    await flushPromises()
    expect(preview(w)).toBe(change('12000', '9000'))
  })

  it('理由を打っても注意文の場所が残る（確定ボタンが動かない）', async () => {
    const w = await mountPage()
    await click(w, 'correction-line-cancel-original-60')
    const slot = () => find(w, 'correction-reason-error')
    expect(slot().classes()).not.toContain('invisible')
    await fill(w, 'correction-reason', '理由')
    expect(slot().exists()).toBe(true)
    expect(slot().classes()).toContain('invisible')
  })

  it('訂正では「時間か時給を変更してください」の場所も残る', async () => {
    const w = await mountPage()
    await click(w, 'correction-line-modify-original-60')
    const slot = () => find(w, 'correction-value-error')
    expect(slot().classes()).not.toContain('invisible')
    await fill(w, 'correction-hours', '3')
    expect(slot().exists()).toBe(true)
    expect(slot().classes()).toContain('invisible')
  })

  it('締め期間の選択欄は 44px 以上', async () => {
    const w = await mountPage()
    expect(w.findComponent(Select).classes()).toContain('min-h-11')
  })

  it('BUDGET_VIEW のみには金額の見通しもダイアログも出ない', async () => {
    canManageBudget.value = false
    history([masked(row())])
    const w = await mountPage()
    expect(exists(w, 'correction-amount-preview')).toBe(false)
    expect(exists(w, 'correction-submit')).toBe(false)
  })
})
