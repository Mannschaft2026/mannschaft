import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { computed, defineComponent } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import FailedEvents from '~/pages/admin/shift-budget/failed-events.vue'
import type { FailedEventResponse, FailedEventStatus } from '~/types/shiftBudget'

// 組織の切り替えと権限の喪失を画面へ伝えるため、スコープと管理権限はリアクティブに持つ。
const { state, scope, adminFlag } = await vi.hoisted(async () => {
  const { reactive, ref } = await import('vue')
  const state = {
    events: [] as FailedEventResponse[],
    list: vi.fn(async (..._args: unknown[]): Promise<FailedEventResponse[]> => state.events),
    retry: vi.fn(),
    resolve: vi.fn(),
    success: vi.fn(),
    info: vi.fn(),
    warn: vi.fn(),
    error: vi.fn(),
  }
  return {
    state,
    scope: reactive({ current: { type: 'organization', id: 42 } }),
    adminFlag: ref(true),
  }
})

mockNuxtImport('useScopeStore', () => () => scope)
mockNuxtImport('useShiftBudgetApi', () => () => ({
  listFailedEvents: state.list,
  retryFailedEvent: state.retry,
  resolveFailedEvent: state.resolve,
}))
mockNuxtImport('useNotification', () => () => ({
  success: state.success, info: state.info, warn: state.warn, error: state.error,
}))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string | null) => value ?? '-' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({
    canManageBudget: adminFlag,
    // 入口ガード（useShiftBudgetViewGuard）は BUDGET_VIEW で判定する。管理権限の有無とは独立（閲覧のみの利用者も本文を見る）。
    canViewBudget: computed(() => true),
    ensureLoaded: vi.fn(async () => undefined),
  }),
}))

function event(id: number, type: string, status: FailedEventStatus = 'PENDING'): FailedEventResponse {
  return {
    id, organization_id: 42, event_type: type, status,
    source_id: null, error_message: '元の診断', retry_count: 0, last_retried_at: null,
    created_at: '2026-01-01T00:00:00', updated_at: '2026-01-01T00:00:00',
  }
}

describe('CMP-260910-1606 失敗イベントの操作導線', () => {
  beforeEach(() => {
    adminFlag.value = true
    scope.current = { type: 'organization', id: 42 }
    state.events = []
    vi.clearAllMocks()
  })

  it('既知の対応3種だけ再実行を提供しEXHAUSTEDは許可する', async () => {
    state.events = [
      event(1001, 'THRESHOLD_ALERT'), event(1002, 'WORKFLOW_START'),
      event(1003, 'NOTIFICATION_SEND', 'EXHAUSTED'),
      event(1004, 'CONSUMPTION_RECORD'), event(1005, 'CONSUMPTION_CANCEL'),
      event(1006, 'FUTURE_TYPE'), event(1007, ''),
      event(1008, 'THRESHOLD_ALERT', 'SUCCEEDED'), event(1009, 'NOTIFICATION_SEND', 'MANUAL_RESOLVED'),
      event(1010, null as unknown as string),
    ]
    const wrapper = await mountSuspended(FailedEvents)
    await flushPromises()
    const rows = wrapper.findAll('tbody tr')
    expect(rows).toHaveLength(10)
    for (const row of rows) {
      const id = Number(row.find('td').text())
      const retries = row.findAll('button').filter(button => button.text() === 'shiftBudget.failedEvent.retry')
      expect(retries, `ID:${id}: ${row.html()}`).toHaveLength(id <= 1003 ? 1 : 0)
      if (id === 1008) {
        expect(row.text()).toContain('shiftBudget.failedEvent.statusValue.SUCCEEDED')
        expect(row.find('.p-tag').classes()).toContain('p-tag-success')
      }
      if (id === 1004 || id === 1005) {
        // CMP-260909-0544: error_message は画面に出さず、種別ごとの説明を出す。
        // 元の診断情報は API 応答・DB に保持されており（本画面は描画しないだけ）、CMP-260910-1606 の意図は損なわない。
        expect(row.text()).not.toContain('元の診断')
        expect(row.text()).toContain(`shiftBudget.failedEvent.summaryValue.${id === 1004 ? 'CONSUMPTION_RECORD' : 'CONSUMPTION_CANCEL'}`)
        expect(row.findAll('button').some(button => button.text() === 'shiftBudget.failedEvent.resolve')).toBe(true)
      }
    }
    expect(state.retry).not.toHaveBeenCalled()
  })

  it('期間締めの失敗(MONTHLY_CLOSE)は専用の種別名と説明を出し、再実行は出さない', async () => {
    state.events = [event(2001, 'MONTHLY_CLOSE'), event(2002, 'MONTHLY_CLOSE', 'EXHAUSTED')]
    const wrapper = await mountSuspended(FailedEvents)
    await flushPromises()
    const rows = wrapper.findAll('tbody tr')
    expect(rows).toHaveLength(2)
    for (const row of rows) {
      expect(row.text()).toContain('shiftBudget.failedEvent.eventTypeValue.MONTHLY_CLOSE')
      expect(row.text()).toContain('shiftBudget.failedEvent.summaryValue.MONTHLY_CLOSE')
      expect(row.text()).not.toContain('eventTypeValue.UNKNOWN')
      expect(row.findAll('button').some(button => button.text() === 'shiftBudget.failedEvent.retry')).toBe(false)
      expect(row.findAll('button').some(button => button.text() === 'shiftBudget.failedEvent.resolve')).toBe(true)
    }
  })

  it('権限なしでは対応種にも管理操作を提供しない', async () => {
    adminFlag.value = false
    state.events = [event(1001, 'THRESHOLD_ALERT')]
    const wrapper = await mountSuspended(FailedEvents)
    await flushPromises()
    expect(wrapper.findAll('tbody button')).toHaveLength(0)
  })

  it('空一覧でも再実行を送らない', async () => {
    const wrapper = await mountSuspended(FailedEvents)
    await flushPromises()
    expect(wrapper.findAll('tbody button')).toHaveLength(0)
    expect(state.retry).not.toHaveBeenCalled()
  })
})

/** Portal を避けるための Dialog 代役。閉じる手段の可否（closable / closeOnEscape）も属性で観測する。 */
const DialogStub = defineComponent({
  name: 'Dialog',
  props: {
    visible: { type: Boolean, default: false },
    header: { type: String, default: '' },
    closable: { type: Boolean, default: true },
    closeOnEscape: { type: Boolean, default: true },
  },
  template: `<div v-if="visible" class="dialog-stub" :data-closable="String(closable)" :data-escape="String(closeOnEscape)">
    <h2>{{ header }}</h2><slot /><slot name="footer" />
  </div>`,
})

/** JSON の import は i18n プラグインがコンパイル済みの形へ変換するので、生の文言はファイルから読む。 */
function failedEventMessages(locale: string) {
  const file = resolve(process.cwd(), `app/locales/${locale}/shiftBudget.json`)
  return (JSON.parse(readFileSync(file, 'utf-8')) as {
    shiftBudget: { failedEvent: { subtitle: string, summaryValue: { WORKFLOW_START: string } } }
  }).shiftBudget.failedEvent
}

const KEY = 'shiftBudget.failedEvent'
const CANCEL = 'shiftBudget.allocation.form.cancel'

async function mountPage() {
  const wrapper = await mountSuspended(FailedEvents, { global: { stubs: { Dialog: DialogStub } } })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

function button(wrapper: VueWrapper, scope: string, label: string) {
  const found = wrapper.findAll(`${scope} button`).find(b => b.text() === label)
  if (!found) throw new Error(`button not found: ${scope} ${label}`)
  return found
}

async function openAndConfirm(wrapper: VueWrapper, action: 'retry' | 'resolve') {
  await button(wrapper, 'tbody', `${KEY}.${action}`).trigger('click')
  await button(wrapper, '.dialog-stub', `${KEY}.${action}`).trigger('click')
  await flushPromises()
}

/** 行を ID で特定して、その行のボタンを返す。 */
function rowButton(wrapper: VueWrapper, id: number, action: 'retry' | 'resolve') {
  const row = wrapper.findAll('tbody tr').find(r => r.find('td').text() === String(id))
  if (!row) throw new Error(`row not found: ${id}`)
  const found = row.findAll('button').find(b => b.text() === `${KEY}.${action}`)
  if (!found) throw new Error(`button not found: ${id} ${action}`)
  return found
}

function rowIds(wrapper: VueWrapper) {
  return wrapper.findAll('tbody tr').map(row => row.find('td').text())
}

function notified() {
  return [state.success, state.info, state.warn, state.error].flatMap(fn => fn.mock.calls.map(c => c[0]))
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<T>((ok, ng) => { resolve = ok; reject = ng })
  return { promise, resolve, reject }
}

const mounted: VueWrapper[] = []

function resetScreen() {
  // 前の試験の画面がスコープの変化に反応して API を呼ばないように外す。
  for (const wrapper of mounted.splice(0)) wrapper.unmount()
  adminFlag.value = true
  scope.current = { type: 'organization', id: 42 }
  state.events = [event(3001, 'WORKFLOW_START')]
  vi.resetAllMocks()
  state.list.mockImplementation(async () => state.events)
}

describe('CMP-260909-2152 失敗イベントの再実行結果の表示', () => {
  beforeEach(resetScreen)

  it.each([
    ['SUCCEEDED', 'success', 'retrySuccess'],
    ['PENDING', 'error', 'retryFailed'],
    ['EXHAUSTED', 'error', 'retryExhausted'],
    ['RETRYING', 'info', 'retryProcessing'],
    ['MANUAL_RESOLVED', 'info', 'retryManualResolved'],
    ['FUTURE_STATUS', 'info', 'retryProcessing'],
  ] as const)('200 でも応答の status=%s に応じて %s を1件だけ出す', async (status, severity, key) => {
    state.retry.mockResolvedValue(event(3001, 'WORKFLOW_START', status as FailedEventStatus))
    const wrapper = await mountPage()
    await openAndConfirm(wrapper, 'retry')
    expect(state[severity]).toHaveBeenCalledWith(`${KEY}.${key}`)
    expect(notified()).toEqual([`${KEY}.${key}`])
    expect(wrapper.find('.dialog-stub').exists()).toBe(false)
  })

  it.each(['retry', 'resolve'] as const)('%s の送信中は操作できず、連打しても要求1回・案内1件', async (action) => {
    const pending = deferred<FailedEventResponse>()
    state[action].mockReturnValue(pending.promise)
    state.events = [event(3001, 'WORKFLOW_START'), { ...event(3002, 'NOTIFICATION_SEND'), source_id: 9002 }]
    const wrapper = await mountPage()
    await rowButton(wrapper, 3001, action).trigger('click')
    const confirm = button(wrapper, '.dialog-stub', `${KEY}.${action}`)
    confirm.element.dispatchEvent(new MouseEvent('click'))
    confirm.element.dispatchEvent(new MouseEvent('click'))
    await flushPromises()
    expect(state[action]).toHaveBeenCalledTimes(1)
    expect(confirm.attributes('disabled')).toBeDefined()
    expect(confirm.classes()).toContain('p-button-loading')
    expect(button(wrapper, '.dialog-stub', CANCEL).attributes('disabled')).toBeDefined()
    expect(wrapper.find('.dialog-stub').attributes('data-closable')).toBe('false')
    expect(wrapper.find('.dialog-stub').attributes('data-escape')).toBe('false')
    pending.resolve(event(3001, 'WORKFLOW_START', action === 'retry' ? 'SUCCEEDED' : 'MANUAL_RESOLVED'))
    await flushPromises()
    expect(notified()).toHaveLength(1)
    expect(wrapper.find('.dialog-stub').exists()).toBe(false)
    expect(state[action]).toHaveBeenLastCalledWith(42, 3001, expect.any(AbortSignal))
    // 完了後は別の行（3002）を開いて操作できる
    state[action].mockResolvedValue(event(3002, 'NOTIFICATION_SEND', 'SUCCEEDED'))
    await rowButton(wrapper, 3002, action).trigger('click')
    expect(wrapper.find('.dialog-stub dl').text()).toContain('9002')
    await button(wrapper, '.dialog-stub', `${KEY}.${action}`).trigger('click')
    await flushPromises()
    expect(state[action]).toHaveBeenCalledTimes(2)
    expect(state[action]).toHaveBeenLastCalledWith(42, 3002, expect.any(AbortSignal))
  })

  const conflict = { status: 409, data: { error: { code: 'SHIFT_BUDGET_031' } } }

  it.each([
    ['SUCCEEDED', [event(3001, 'WORKFLOW_START', 'SUCCEEDED')], 'info', 'retryAlreadySucceeded'],
    ['RETRYING', [event(3001, 'WORKFLOW_START', 'RETRYING')], 'warn', 'retryConflict'],
    ['行なし', [], 'warn', 'retryConflict'],
  ] as const)('409 は読み直した行(%s)に合う案内にする', async (_name, reloaded, severity, key) => {
    state.retry.mockImplementation(async () => {
      state.events = [...reloaded]
      throw conflict
    })
    const wrapper = await mountPage()
    await openAndConfirm(wrapper, 'retry')
    expect(state[severity]).toHaveBeenCalledWith(`${KEY}.${key}`)
    expect(notified()).toEqual([`${KEY}.${key}`])
  })

  it.each(['retry', 'resolve'] as const)('%s の確認ダイアログに種別と対象 ID を出す', async (action) => {
    state.events = [{ ...event(3001, 'WORKFLOW_START'), source_id: 555 }]
    const wrapper = await mountPage()
    await button(wrapper, 'tbody', `${KEY}.${action}`).trigger('click')
    const text = wrapper.find('.dialog-stub').text()
    expect(text).toContain(`${KEY}.eventTypeValue.WORKFLOW_START`)
    expect(text).toContain(`${KEY}.sourceId`)
    expect(text).toContain('555')
    expect(text.includes(`${KEY}.resolveDescription`)).toBe(action === 'resolve')
  })

  it('再実行成功の行には補正済マークを出さない', async () => {
    state.events = [event(3001, 'WORKFLOW_START', 'SUCCEEDED')]
    const wrapper = await mountPage()
    expect(rowIds(wrapper)).toEqual(['3001'])
    expect(wrapper.findAll('tbody button')).toHaveLength(0)
  })

  it('絞り込みに再実行成功を含める', async () => {
    const wrapper = await mountPage()
    const options = wrapper.findComponent({ name: 'Select' }).props('options') as { value: string | null }[]
    expect(options.map(o => o.value)).toEqual(
      [null, 'PENDING', 'RETRYING', 'SUCCEEDED', 'EXHAUSTED', 'MANUAL_RESOLVED'])
  })

  it('操作列は右に固定し、ボタンの文言を折り返さない', async () => {
    const wrapper = await mountPage()
    expect(wrapper.findComponent({ name: 'DataTable' }).props('scrollable')).toBe(true)
    expect(wrapper.findAll('th').at(-1)?.classes()).toContain('p-datatable-frozen-column')
    for (const b of wrapper.findAll('tbody button')) expect(b.classes()).toContain('whitespace-nowrap')
  })

  it('ボタンの文言は内容の幅を持ち、狭い画面の固定列が潰れたり広がり過ぎたりしない', async () => {
    const wrapper = await mountPage()
    const labels = wrapper.findAll('tbody .p-button-label')
    expect(labels).toHaveLength(2)
    for (const label of labels) {
      expect(label.classes()).toEqual(expect.arrayContaining(['w-max', 'max-w-[6.5rem]', 'md:max-w-none']))
    }
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('%s: 画面説明に内部語 hook を使わない', (locale) => {
    expect(failedEventMessages(locale).subtitle).not.toMatch(/hook|フック|훅/i)
  })

  it.each([
    ['ja', 'テンプレート'], ['en', 'template'], ['zh', '模板'],
    ['ko', '템플릿'], ['es', 'plantilla'], ['de', 'Vorlage'],
  ] as const)('%s: 承認フロー開始の概要はテンプレートの確認を案内する', (locale, word) => {
    expect(failedEventMessages(locale).summaryValue.WORKFLOW_START).toContain(word)
  })
})

const ACTIONS = ['retry', 'resolve'] as const
const doneStatus = { retry: 'SUCCEEDED', resolve: 'MANUAL_RESOLVED' } as const
const doneKey = { retry: 'retryAlreadySucceeded', resolve: 'resolveSuccess' } as const
const rejectedKey = { retry: 'retryError', resolve: 'resolveError' } as const

async function switchOrganization(id: number) {
  scope.current = { type: 'organization', id }
  await flushPromises()
}

/** 組織 42 と 43 で別の一覧を返す。 */
function listByOrganization(a: () => Promise<FailedEventResponse[]>, b: () => Promise<FailedEventResponse[]>) {
  state.list.mockImplementation((...args: unknown[]) => (args[0] === 42 ? a() : b()))
}

describe('CMP-260909-2152 組織の切り替えと古い応答', () => {
  beforeEach(resetScreen)

  it('切り替え前の組織の一覧が後から届いても上書きしない', async () => {
    const late = deferred<FailedEventResponse[]>()
    listByOrganization(() => late.promise, async () => [event(4301, 'WORKFLOW_START')])
    const wrapper = await mountPage()
    await switchOrganization(43)
    late.resolve([event(3001, 'WORKFLOW_START')])
    await flushPromises()
    expect(rowIds(wrapper)).toEqual(['4301'])
  })

  it('切り替え前の取得の失敗は案内せず、新しい組織の読み込み中表示も消さない', async () => {
    const lateA = deferred<FailedEventResponse[]>()
    const pendingB = deferred<FailedEventResponse[]>()
    listByOrganization(() => lateA.promise, () => pendingB.promise)
    const wrapper = await mountPage()
    await switchOrganization(43)
    lateA.reject(new Error('network'))
    await flushPromises()
    expect(notified()).toEqual([])
    expect(wrapper.findComponent({ name: 'PageLoading' }).exists()).toBe(true)
    pendingB.resolve([event(4301, 'WORKFLOW_START')])
    await flushPromises()
    expect(rowIds(wrapper)).toEqual(['4301'])
  })

  it('絞り込みを続けて変えたら、古い絞り込みの応答を捨てる', async () => {
    const wrapper = await mountPage()
    const older = deferred<FailedEventResponse[]>()
    state.list.mockImplementationOnce(() => older.promise)
    state.list.mockImplementationOnce(async () => [event(5002, 'WORKFLOW_START', 'EXHAUSTED')])
    const select = () => wrapper.findComponent({ name: 'Select' })
    select().vm.$emit('update:modelValue', 'PENDING')
    await flushPromises()
    select().vm.$emit('update:modelValue', 'EXHAUSTED')
    await flushPromises()
    older.resolve([event(5001, 'WORKFLOW_START')])
    await flushPromises()
    expect(rowIds(wrapper)).toEqual(['5002'])
  })

  it.each(ACTIONS)('%s の確認ダイアログを開いたまま組織を切り替えると閉じ、一覧も入れ替わる', async (action) => {
    listByOrganization(async () => state.events, async () => [event(4301, 'WORKFLOW_START')])
    const wrapper = await mountPage()
    await rowButton(wrapper, 3001, action).trigger('click')
    expect(wrapper.find('.dialog-stub').exists()).toBe(true)
    await switchOrganization(43)
    expect(wrapper.find('.dialog-stub').exists()).toBe(false)
    expect(rowIds(wrapper)).toEqual(['4301'])
    expect(state[action]).not.toHaveBeenCalled()
  })

  it.each(ACTIONS)('%s の確定時に管理権限が失われていたら送らない', async (action) => {
    const wrapper = await mountPage()
    await rowButton(wrapper, 3001, action).trigger('click')
    const confirm = button(wrapper, '.dialog-stub', `${KEY}.${action}`)
    adminFlag.value = false
    await confirm.trigger('click')
    await flushPromises()
    expect(state[action]).not.toHaveBeenCalled()
  })

  it.each(ACTIONS)('%s の応答が組織の切り替え後に届いても案内も再取得もせず、新しい組織で操作できる', async (action) => {
    for (const settle of ['resolve', 'reject'] as const) {
      resetScreen()
      const late = deferred<FailedEventResponse>()
      state[action].mockReturnValueOnce(late.promise)
      listByOrganization(async () => state.events, async () => [event(4301, 'WORKFLOW_START')])
      const wrapper = await mountPage()
      await rowButton(wrapper, 3001, action).trigger('click')
      await button(wrapper, '.dialog-stub', `${KEY}.${action}`).trigger('click')
      await switchOrganization(43)
      // 応答を待たずに、新しい組織の行を開いて確定できる
      const pendingB = deferred<FailedEventResponse>()
      state[action].mockReturnValueOnce(pendingB.promise)
      await rowButton(wrapper, 4301, action).trigger('click')
      const confirmB = button(wrapper, '.dialog-stub', `${KEY}.${action}`)
      expect(confirmB.attributes('disabled')).toBeUndefined()
      await confirmB.trigger('click')
      expect(state[action]).toHaveBeenCalledTimes(2)
      const listCalls = state.list.mock.calls.length
      if (settle === 'resolve') late.resolve(event(3001, 'WORKFLOW_START', doneStatus[action]))
      else late.reject(new Error('network'))
      await flushPromises()
      expect(notified()).toEqual([])
      expect(state.list.mock.calls.length).toBe(listCalls)
      expect(wrapper.find('.dialog-stub').exists()).toBe(true)
      // 切り替え前の要求の完了が、新しい組織の送信中の保護を解かない
      expect(confirmB.attributes('disabled')).toBeDefined()
      expect(button(wrapper, '.dialog-stub', CANCEL).attributes('disabled')).toBeDefined()
      confirmB.element.dispatchEvent(new MouseEvent('click'))
      await flushPromises()
      expect(state[action]).toHaveBeenCalledTimes(2)
    }
  })

  it.each(ACTIONS)('%s: 組織を A→B→A と往復しても、最初の A の応答は捨てる', async (action) => {
    for (const settle of ['resolve', 'reject'] as const) {
      resetScreen()
      const first = deferred<FailedEventResponse>()
      const second = deferred<FailedEventResponse>()
      state[action].mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
      listByOrganization(async () => state.events, async () => [event(4301, 'WORKFLOW_START')])
      const wrapper = await mountPage()
      await rowButton(wrapper, 3001, action).trigger('click')
      await button(wrapper, '.dialog-stub', `${KEY}.${action}`).trigger('click')
      await switchOrganization(43)
      await switchOrganization(42)
      await rowButton(wrapper, 3001, action).trigger('click')
      const confirm = button(wrapper, '.dialog-stub', `${KEY}.${action}`)
      await confirm.trigger('click')
      const listCalls = state.list.mock.calls.length
      if (settle === 'resolve') first.resolve(event(3001, 'WORKFLOW_START', doneStatus[action]))
      else first.reject(new Error('network'))
      await flushPromises()
      expect(notified()).toEqual([])
      expect(state.list.mock.calls.length).toBe(listCalls)
      expect(wrapper.find('.dialog-stub').exists()).toBe(true)
      expect(confirm.attributes('disabled')).toBeDefined()
      expect(button(wrapper, '.dialog-stub', CANCEL).attributes('disabled')).toBeDefined()
      expect(state[action]).toHaveBeenCalledTimes(2)
      second.resolve(event(3001, 'WORKFLOW_START', doneStatus[action]))
      await flushPromises()
      expect(notified()).toHaveLength(1)
      expect(wrapper.find('.dialog-stub').exists()).toBe(false)
    }
  })

  it.each(ACTIONS)('%s の応答がページ離脱後に届いても案内も再取得もしない', async (action) => {
    for (const settle of ['resolve', 'reject'] as const) {
      resetScreen()
      const late = deferred<FailedEventResponse>()
      state[action].mockReturnValueOnce(late.promise)
      const wrapper = await mountPage()
      await rowButton(wrapper, 3001, action).trigger('click')
      await button(wrapper, '.dialog-stub', `${KEY}.${action}`).trigger('click')
      await flushPromises()
      const listCalls = state.list.mock.calls.length
      wrapper.unmount()
      if (settle === 'resolve') late.resolve(event(3001, 'WORKFLOW_START', doneStatus[action]))
      else late.reject(new Error('network'))
      await flushPromises()
      expect(notified()).toEqual([])
      expect(state.list.mock.calls.length).toBe(listCalls)
    }
  })
})

describe('CMP-260909-2152 拒否と結果不明の区別', () => {
  beforeEach(resetScreen)

  const unknownErrors = [
    ['通信断', new Error('Failed to fetch')],
    ['500', { status: 500 }],
    ['504', { response: { status: 504 } }],
  ] as const

  describe.each(ACTIONS)('%s', (action) => {
    it.each([403, 404])('%i の拒否は失敗の案内で、読み直さない', async (status) => {
      state[action].mockRejectedValue({ status })
      const wrapper = await mountPage()
      await openAndConfirm(wrapper, action)
      expect(state.error).toHaveBeenCalledWith(`${KEY}.${rejectedKey[action]}`)
      expect(notified()).toEqual([`${KEY}.${rejectedKey[action]}`])
      expect(state.list).toHaveBeenCalledTimes(1)
    })

    it.each(unknownErrors)('%s で読み直した行が完了状態なら、成功していると案内する', async (_name, failure) => {
      state[action].mockImplementation(async () => {
        state.events = [event(3001, 'WORKFLOW_START', doneStatus[action])]
        throw failure
      })
      const wrapper = await mountPage()
      await openAndConfirm(wrapper, action)
      expect(state.success).toHaveBeenCalledWith(`${KEY}.${doneKey[action]}`)
      expect(notified()).toEqual([`${KEY}.${doneKey[action]}`])
      expect(state.list).toHaveBeenCalledTimes(2)
      expect(wrapper.find('.dialog-stub').exists()).toBe(false)
    })

    it.each(unknownErrors)('%s で完了を確認できなければ、結果未確認と案内する', async (_name, failure) => {
      state[action].mockRejectedValue(failure)
      const wrapper = await mountPage()
      await openAndConfirm(wrapper, action)
      expect(state.warn).toHaveBeenCalledWith(`${KEY}.resultUnknown`)
      expect(notified()).toEqual([`${KEY}.resultUnknown`])
      expect(state.list).toHaveBeenCalledTimes(2)
      expect(wrapper.find('.dialog-stub').exists()).toBe(false)
    })

    it('結果不明の後の読み直しに失敗したら、最新の状態を確認できないことだけを案内する', async () => {
      state[action].mockRejectedValue(new Error('Failed to fetch'))
      const wrapper = await mountPage()
      state.list.mockRejectedValue(new Error('Failed to fetch'))
      await openAndConfirm(wrapper, action)
      expect(notified()).toEqual([`${KEY}.latestStateUnknown`])
    })

    it('応答が返らなければ上限で打ち切り、結果不明として操作できる状態に戻す', async () => {
      let signal: AbortSignal | undefined
      const first = deferred<FailedEventResponse>()
      const second = deferred<FailedEventResponse>()
      state[action]
        .mockImplementationOnce((_org: number, _id: number, received: AbortSignal) => {
          signal = received
          return first.promise
        })
        .mockImplementationOnce(() => second.promise)
      const wrapper = await mountPage()
      await rowButton(wrapper, 3001, action).trigger('click')
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      try {
        await button(wrapper, '.dialog-stub', `${KEY}.${action}`).trigger('click')
        // BE・中継の上限（100 秒）より前には打ち切らない
        await vi.advanceTimersByTimeAsync(110_000)
        expect(notified()).toEqual([])
        expect(signal?.aborted).toBe(false)
        await vi.advanceTimersByTimeAsync(10_000)
      }
      finally {
        vi.useRealTimers()
      }
      await flushPromises()
      expect(signal?.aborted).toBe(true)
      expect(notified()).toEqual([`${KEY}.resultUnknown`])
      expect(wrapper.find('.dialog-stub').exists()).toBe(false)
      // 行のボタンを実際に押すとダイアログが開き、もう一度送れる
      await rowButton(wrapper, 3001, action).trigger('click')
      expect(wrapper.find('.dialog-stub').exists()).toBe(true)
      const confirm = button(wrapper, '.dialog-stub', `${KEY}.${action}`)
      expect(confirm.attributes('disabled')).toBeUndefined()
      await confirm.trigger('click')
      expect(state[action]).toHaveBeenCalledTimes(2)
      // 打ち切った最初の要求が後から完了しても、案内も再取得も増えず、2 回目の送信中のまま
      const listCalls = state.list.mock.calls.length
      first.resolve(event(3001, 'WORKFLOW_START', doneStatus[action]))
      await flushPromises()
      expect(notified()).toEqual([`${KEY}.resultUnknown`])
      expect(state.list.mock.calls.length).toBe(listCalls)
      expect(confirm.attributes('disabled')).toBeDefined()
      second.resolve(event(3001, 'WORKFLOW_START', doneStatus[action]))
      await flushPromises()
    })
  })

  it('409 の後の読み直しに失敗したら、更新した一覧の確認を促さない', async () => {
    state.retry.mockRejectedValue({ status: 409, data: { error: { code: 'SHIFT_BUDGET_031' } } })
    const wrapper = await mountPage()
    state.list.mockRejectedValue(new Error('Failed to fetch'))
    await openAndConfirm(wrapper, 'retry')
    expect(notified()).toEqual([`${KEY}.latestStateUnknown`])
  })

  it('一覧の応答が返らなければ上限で打ち切り、取得失敗を案内する', async () => {
    const wrapper = await mountPage()
    state.list.mockImplementation(() => new Promise<FailedEventResponse[]>(() => {}))
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', 'PENDING')
      await vi.advanceTimersByTimeAsync(15_000)
    }
    finally {
      vi.useRealTimers()
    }
    await flushPromises()
    expect(state.list.mock.calls.at(-1)?.[4]).toBeInstanceOf(AbortSignal)
    expect(notified()).toEqual([`${KEY}.loadError`])
    expect(wrapper.findComponent({ name: 'PageLoading' }).exists()).toBe(false)
  })
})

const LOAD_ERROR = '[data-testid="failed-events-load-error"]'

/** 一覧を取得できなかった画面。古い行も「登録がない」の空表示も出さず、再読み込みだけを出す。 */
function expectLoadErrorScreen(wrapper: VueWrapper) {
  const panel = wrapper.find(LOAD_ERROR)
  expect(panel.exists()).toBe(true)
  expect(panel.text()).toContain(`${KEY}.loadError`)
  expect(wrapper.find(`${LOAD_ERROR.slice(0, -2)}-retry"]`).text()).toBe(`${KEY}.reload`)
  expect(wrapper.findAll('tbody tr')).toHaveLength(0)
  expect(wrapper.text()).not.toContain(`${KEY}.empty`)
}

async function reloadFromErrorScreen(wrapper: VueWrapper) {
  state.list.mockImplementation(async () => state.events)
  await wrapper.find(`${LOAD_ERROR.slice(0, -2)}-retry"]`).trigger('click')
  await flushPromises()
  expect(wrapper.find(LOAD_ERROR).exists()).toBe(false)
  expect(rowIds(wrapper)).toEqual(state.events.map(e => String(e.id)))
}

async function changeFilter(wrapper: VueWrapper, value: FailedEventStatus | null) {
  wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', value)
  await flushPromises()
}

describe('CMP-260909-2152 一覧を取得できなかったとき', () => {
  beforeEach(resetScreen)

  it('CMP-261123-1831: 入口通過後の一覧403は権限エラー、成功0件は空一覧として表示する', async () => {
    state.list.mockRejectedValue({ status: 403, message: 'internal detail' })
    const wrapper = await mountPage()
    expect(state.list.mock.calls[0]?.slice(0, 4)).toEqual([42, null, 0, 20])
    expectLoadErrorScreen(wrapper)
    expect(wrapper.find(LOAD_ERROR).text()).toContain('loadErrorState.states.forbidden.message')
    expect(wrapper.text()).not.toContain('internal detail')
    expect(wrapper.findAll('tbody button')).toHaveLength(0)

    state.events = []
    state.list.mockResolvedValue([])
    await wrapper.find(`${LOAD_ERROR.slice(0, -2)}-retry"]`).trigger('click')
    await flushPromises()
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(false)
    expect(wrapper.text()).toContain(`${KEY}.empty`)
  })

  it('最初の表示で失敗したら画面内に案内と再読み込みを出し、成功したら消える', async () => {
    state.list.mockRejectedValue({ status: 500 })
    const wrapper = await mountPage()
    expectLoadErrorScreen(wrapper)
    expect(notified()).toEqual([`${KEY}.loadError`])
    await reloadFromErrorScreen(wrapper)
  })

  it('再読み込みも失敗したら案内を残す', async () => {
    state.list.mockRejectedValue(new Error('Failed to fetch'))
    const wrapper = await mountPage()
    await wrapper.find(`${LOAD_ERROR.slice(0, -2)}-retry"]`).trigger('click')
    await flushPromises()
    expectLoadErrorScreen(wrapper)
    expect(state.list).toHaveBeenCalledTimes(2)
  })

  it('絞り込みの変更で失敗したら古い行を消し、次の成功で案内が消える', async () => {
    const wrapper = await mountPage()
    state.list.mockRejectedValue({ status: 500 })
    await changeFilter(wrapper, 'PENDING')
    expectLoadErrorScreen(wrapper)
    state.list.mockImplementation(async () => state.events)
    await changeFilter(wrapper, 'EXHAUSTED')
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(false)
    expect(rowIds(wrapper)).toEqual(['3001'])
  })

  it('組織を切り替えたら、前の組織の取得失敗の案内は残さない', async () => {
    listByOrganization(async () => { throw new Error('network') }, async () => [event(4301, 'WORKFLOW_START')])
    const wrapper = await mountPage()
    await switchOrganization(43)
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(false)
    expect(rowIds(wrapper)).toEqual(['4301'])
  })

  describe.each(ACTIONS)('%s の後の読み直し', (action) => {
    it.each([
      ['成功', null],
      ['結果不明', new Error('Failed to fetch')],
    ] as const)('操作が%sで読み直しに失敗したら、古い行から操作できない', async (_name, failure) => {
      state[action].mockImplementation(async () => {
        state.list.mockRejectedValue(new Error('Failed to fetch'))
        if (failure) throw failure
        return event(3001, 'WORKFLOW_START', doneStatus[action])
      })
      const wrapper = await mountPage()
      await openAndConfirm(wrapper, action)
      expectLoadErrorScreen(wrapper)
      if (failure) expect(notified()).toEqual([`${KEY}.latestStateUnknown`])
      await reloadFromErrorScreen(wrapper)
    })
  })

  it('409 の後の読み直しに失敗したら、古い行から操作できない', async () => {
    state.retry.mockImplementation(async () => {
      state.list.mockRejectedValue(new Error('Failed to fetch'))
      throw { status: 409, data: { error: { code: 'SHIFT_BUDGET_031' } } }
    })
    const wrapper = await mountPage()
    await openAndConfirm(wrapper, 'retry')
    expectLoadErrorScreen(wrapper)
    expect(notified()).toEqual([`${KEY}.latestStateUnknown`])
  })
})

describe('CMP-260909-2152 読み直した一覧に対象の行が無いとき', () => {
  beforeEach(resetScreen)

  const cases = [
    ['retry', '409', { status: 409, data: { error: { code: 'SHIFT_BUDGET_031' } } }, 'retryConflict'],
    ['retry', '結果不明', new Error('Failed to fetch'), 'resultUnknown'],
    ['resolve', '結果不明', new Error('Failed to fetch'), 'resultUnknown'],
  ] as const
  const remaining = [
    ['空の一覧', []],
    ['他の行だけ', [event(3002, 'NOTIFICATION_SEND')]],
  ] as const

  describe.each(cases)('%s の%s', (action, _name, failure, unfilteredKey) => {
    it.each(remaining)('絞り込み中(%s)は、絞り込みを戻して確認するよう案内する', async (_label, reloaded) => {
      state[action].mockImplementation(async () => {
        state.events = [...reloaded]
        throw failure
      })
      const wrapper = await mountPage()
      await changeFilter(wrapper, 'PENDING')
      await openAndConfirm(wrapper, action)
      expect(state.warn).toHaveBeenCalledWith(`${KEY}.rowFilteredOut`)
      expect(notified()).toEqual([`${KEY}.rowFilteredOut`])
    })

    it('絞り込みなしで行が無ければ、今までの案内のまま', async () => {
      state[action].mockImplementation(async () => {
        state.events = []
        throw failure
      })
      const wrapper = await mountPage()
      await openAndConfirm(wrapper, action)
      expect(notified()).toEqual([`${KEY}.${unfilteredKey}`])
    })
  })

  it.each([
    ['ja', 'すべて'], ['en', 'All'], ['zh', '全部'], ['ko', '전체'], ['es', 'Todos'], ['de', 'Alle'],
  ] as const)('%s: 絞り込みを戻す案内は、選択肢「%s」の名前を含む', (locale, label) => {
    const messages = failedEventMessages(locale) as unknown as { rowFilteredOut: string, filterAll: string }
    expect(messages.filterAll).toBe(label)
    expect(messages.rowFilteredOut).toContain(label)
  })
})
