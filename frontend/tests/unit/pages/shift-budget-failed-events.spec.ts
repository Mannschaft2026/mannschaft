import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { computed, defineComponent } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import FailedEvents from '~/pages/admin/shift-budget/failed-events.vue'
import type { FailedEventResponse, FailedEventStatus } from '~/types/shiftBudget'

const state = vi.hoisted(() => ({
  admin: true,
  events: [] as FailedEventResponse[],
  retry: vi.fn(),
  resolve: vi.fn(),
  success: vi.fn(),
  info: vi.fn(),
  warn: vi.fn(),
  error: vi.fn(),
}))

mockNuxtImport('useScopeStore', () => () => ({ current: { type: 'organization', id: 42 } }))
mockNuxtImport('useShiftBudgetApi', () => () => ({
  listFailedEvents: vi.fn(async () => state.events),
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
    canManageBudget: computed(() => state.admin),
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
    state.admin = true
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
    state.admin = false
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

function notified() {
  return [state.success, state.info, state.warn, state.error].flatMap(fn => fn.mock.calls.map(c => c[0]))
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((r) => { resolve = r })
  return { promise, resolve }
}

describe('CMP-260909-2152 失敗イベントの再実行結果の表示', () => {
  beforeEach(() => {
    state.admin = true
    state.events = [event(3001, 'WORKFLOW_START')]
    vi.resetAllMocks()
  })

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
    state.events = [event(3001, 'WORKFLOW_START'), event(3002, 'NOTIFICATION_SEND')]
    const wrapper = await mountPage()
    await button(wrapper, 'tbody', `${KEY}.${action}`).trigger('click')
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
    // 完了後は別の行を開いて操作できる
    await button(wrapper, 'tbody', `${KEY}.${action}`).trigger('click')
    expect(button(wrapper, '.dialog-stub', `${KEY}.${action}`).attributes('disabled')).toBeUndefined()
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
