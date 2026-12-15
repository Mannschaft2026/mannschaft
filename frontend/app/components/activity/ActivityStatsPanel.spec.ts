// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { periodLabelWidthPx } from '~/utils/activityStats'
import ActivityStatsPanel from './ActivityStatsPanel.vue'
import type { ActivityStats } from '~/types/activity'

/**
 * 活動統計画面の本体（CMP-261124-0159 PR-A2 / AC-0159-85・F06.4 §15.6）。
 * useActivityApi は本物を使い、useApi に渡る URL（ネットワーク記録に相当）を観測する。
 */
const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  showError: vi.fn(),
  showSuccess: vi.fn(),
  download: vi.fn(),
}))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.showError, showSuccess: mocks.showSuccess }))
vi.mock('~/utils/downloadBlob', () => ({ downloadBlob: mocks.download }))

const DatePickerStub = defineComponent({
  name: 'DatePicker',
  props: { modelValue: { type: Date, default: null } },
  emits: ['update:modelValue'],
  setup: (props) => () => h('input', { value: props.modelValue ? String(props.modelValue.getTime()) : '' }),
})
const SelectStub = defineComponent({
  name: 'Select',
  props: { modelValue: { type: String, default: null }, options: { type: Array, default: () => [] } },
  emits: ['update:modelValue'],
  setup: (props) => () => h('select', { 'data-value': props.modelValue }),
})
const ToggleSwitchStub = defineComponent({
  name: 'ToggleSwitch',
  props: { modelValue: { type: Boolean, default: false } },
  emits: ['update:modelValue'],
  setup: (props) => () => h('input', { type: 'checkbox', checked: props.modelValue }),
})
const ButtonStub = defineComponent({
  name: 'Button',
  props: { label: { type: String, default: '' }, disabled: { type: Boolean, default: false } },
  setup: (props) => () => h('button', { disabled: props.disabled }, props.label),
})
const BaseChartStub = defineComponent({
  name: 'BaseChart',
  props: { type: String, data: Object, options: Object },
  setup: () => () => h('div', { 'data-testid': 'base-chart-stub' }),
})

function stats(overrides: Partial<ActivityStats> = {}): ActivityStats {
  return {
    scopeType: 'TEAM',
    scopeId: 42,
    dateFrom: '2025-12-01',
    dateTo: '2026-11-25',
    granularity: 'MONTH',
    totalActivities: 3,
    totalParticipations: 6,
    uniqueParticipants: 3,
    averageParticipants: 2.0,
    byTemplate: [
      { templateId: 1, templateName: '試合結果', count: 2 },
      { templateId: null, templateName: null, count: 1 },
    ],
    byPeriod: [
      { periodStart: '2025-12-01', periodLabel: '2025-12', count: 1, participations: 3 },
      { periodStart: '2026-01-01', periodLabel: '2026-01', count: 0, participations: 0 },
    ],
    topParticipantsVisible: true,
    topParticipants: [
      { userId: 10, displayName: '田中太郎', participationCount: 3 },
      { userId: null, displayName: null, participationCount: 1 },
    ],
    ...overrides,
  }
}

const errors: unknown[] = []
let statsResponse: () => Promise<unknown>
let settingsResponse: () => Promise<unknown>

function urls(prefix: string) {
  return mocks.api.mock.calls
    .map(c => ({ url: String(c[0]), opts: c[1] as Record<string, unknown> | undefined }))
    .filter(c => c.url.split('?')[0] === prefix)
}
function query(url: string) {
  return new URLSearchParams(url.split('?')[1] ?? '')
}

function mountPanel(canManage = false) {
  errors.length = 0
  return mount(ActivityStatsPanel, {
    props: { scopeType: 'TEAM', scopeId: 42, canManage },
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        DatePicker: DatePickerStub,
        Select: SelectStub,
        ToggleSwitch: ToggleSwitchStub,
        Button: ButtonStub,
        BaseChart: BaseChartStub,
        PageLoading: true,
      },
      config: { errorHandler: (e: unknown) => { errors.push(e) } },
    },
  })
}

beforeEach(() => {
  vi.clearAllMocks()
  statsResponse = async () => ({ data: stats() })
  settingsResponse = async () => ({ data: { scopeType: 'TEAM', scopeId: 42, topParticipantsVisibleToMembers: false, version: null } })
  mocks.api.mockImplementation(async (url: string, opts?: { method?: string }) => {
    const path = url.split('?')[0]
    if (path === '/api/v1/activities/stats') return statsResponse()
    if (path === '/api/v1/activities/stats/settings') {
      if (opts?.method === 'PUT') return { data: { scopeType: 'TEAM', scopeId: 42, topParticipantsVisibleToMembers: true, version: 0 } }
      return settingsResponse()
    }
    if (path === '/api/v1/activities/export') return new Blob(['a,b'])
    throw new Error('想定外の API: ' + url)
  })
})

describe('ActivityStatsPanel（AC-0159-85）', () => {
  it('初回は scope_id に数値 ID を送り、date_from / date_to / granularity を送らない', async () => {
    mountPanel()
    await flushPromises()
    const calls = urls('/api/v1/activities/stats')
    expect(calls).toHaveLength(1)
    const q = query(calls[0]!.url)
    expect(q.get('scope_type')).toBe('TEAM')
    expect(q.get('scope_id')).toBe('42')
    expect(q.has('date_from')).toBe(false)
    expect(q.has('date_to')).toBe(false)
    expect(q.has('granularity')).toBe(false)
  })

  it('応答の dateFrom / dateTo / granularity を入力欄の初期値にする（ローカル日付）', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    const [from, to] = wrapper.findAllComponents(DatePickerStub)
    expect(from!.props('modelValue')).toEqual(new Date(2025, 11, 1))
    expect(to!.props('modelValue')).toEqual(new Date(2026, 10, 25))
    expect(wrapper.findComponent(SelectStub).props('modelValue')).toBe('MONTH')
  })

  it('利用者が変えた後は date_from / date_to / granularity を送る（JST 0:30 でも日付がずれない）', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    const [from, to] = wrapper.findAllComponents(DatePickerStub)
    await from!.vm.$emit('update:modelValue', new Date(2026, 0, 1, 0, 30))
    await to!.vm.$emit('update:modelValue', new Date(2026, 2, 31, 0, 30))
    await wrapper.findComponent(SelectStub).vm.$emit('update:modelValue', 'WEEK')
    await wrapper.find('[data-testid="activity-stats-aggregate"]').trigger('click')
    await flushPromises()
    const calls = urls('/api/v1/activities/stats')
    expect(calls).toHaveLength(2)
    const q = query(calls[1]!.url)
    expect(q.get('scope_id')).toBe('42')
    expect(q.get('date_from')).toBe('2026-01-01')
    expect(q.get('date_to')).toBe('2026-03-31')
    expect(q.get('granularity')).toBe('WEEK')
  })

  it('集計単位だけを変えても期間（応答の初期値）と単位を送る', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.findComponent(SelectStub).vm.$emit('update:modelValue', 'YEAR')
    await wrapper.find('[data-testid="activity-stats-aggregate"]').trigger('click')
    await flushPromises()
    const q = query(urls('/api/v1/activities/stats')[1]!.url)
    expect(q.get('date_from')).toBe('2025-12-01')
    expect(q.get('date_to')).toBe('2026-11-25')
    expect(q.get('granularity')).toBe('YEAR')
  })

  it('終了日が開始日より前なら送らずに案内する', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    const [from, to] = wrapper.findAllComponents(DatePickerStub)
    await from!.vm.$emit('update:modelValue', new Date(2026, 5, 2))
    await to!.vm.$emit('update:modelValue', new Date(2026, 5, 1))
    await wrapper.find('[data-testid="activity-stats-aggregate"]').trigger('click')
    await flushPromises()
    expect(urls('/api/v1/activities/stats')).toHaveLength(1)
    expect(wrapper.text()).toContain('activity.stats.invalidRange')
  })

  it('3 年（1,096 日）を超える期間は送らずに案内する', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    const [from, to] = wrapper.findAllComponents(DatePickerStub)
    await from!.vm.$emit('update:modelValue', new Date(2023, 0, 1))
    await to!.vm.$emit('update:modelValue', new Date(2026, 0, 1))
    await wrapper.find('[data-testid="activity-stats-aggregate"]').trigger('click')
    await flushPromises()
    expect(urls('/api/v1/activities/stats')).toHaveLength(1)
    expect(wrapper.text()).toContain('activity.stats.rangeTooLong')
  })

  it('応答を表示しても例外が出ない（総数・テンプレート別・推移・上位参加者）', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    expect(errors).toEqual([])
    const total = wrapper.find('[data-testid="activity-stats-total"]')
    expect(total.exists()).toBe(true)
    expect(total.text()).toContain('3')
    expect(total.text()).toContain('6')
    expect(total.text()).toContain('2.0')
    expect(wrapper.text()).toContain('試合結果')
    expect(wrapper.text()).toContain('activity.stats.noTemplate')
    expect(wrapper.find('[data-testid="activity-stats-by-period"]').exists()).toBe(true)
    const top = wrapper.find('[data-testid="activity-stats-top-participants"]')
    expect(top.text()).toContain('田中太郎')
    expect(top.text()).toContain('activity.stats.withdrawnUser')
  })

  it('averageParticipants=null（0 件）でも落ちない', async () => {
    statsResponse = async () => ({ data: stats({
      totalActivities: 0, totalParticipations: 0, uniqueParticipants: 0, averageParticipants: null,
      byTemplate: [], byPeriod: [], topParticipants: [],
    }) })
    const wrapper = mountPanel()
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.find('[data-testid="activity-stats-total"]').exists()).toBe(true)
  })

  it('topParticipantsVisible=false なら上位参加者の欄を出さない', async () => {
    statsResponse = async () => ({ data: stats({ topParticipantsVisible: false, topParticipants: null }) })
    const wrapper = mountPanel()
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.find('[data-testid="activity-stats-top-participants"]').exists()).toBe(false)
  })

  it('統計 API が 403 なら membersOnly を表示し、例外・トーストを出さない', async () => {
    statsResponse = async () => { throw Object.assign(new Error('403'), { response: { status: 403 }, statusCode: 403 }) }
    const wrapper = mountPanel()
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.text()).toContain('activity.stats.membersOnly')
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="activity-stats-total"]').exists()).toBe(false)
  })

  it('統計 API がその他の失敗なら fetchError を表示する（握りつぶさない）', async () => {
    statsResponse = async () => { throw Object.assign(new Error('500'), { response: { status: 500 }, statusCode: 500 }) }
    const wrapper = mountPanel()
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.text()).toContain('activity.stats.fetchError')
  })

  it('WEEK × 3 年（157 本）で推移は横スクロールでき、ラベルは 4 本おきに間引かれる（棒は間引かない）', async () => {
    const byPeriod = Array.from({ length: 157 }, (_, i) => ({ periodStart: `2024-01-${String((i % 28) + 1).padStart(2, '0')}`, periodLabel: `L${i}`, count: i, participations: i }))
    statsResponse = async () => ({ data: stats({ granularity: 'WEEK', byPeriod }) })
    const wrapper = mountPanel()
    await flushPromises()
    const scroller = wrapper.find('[data-testid="activity-stats-by-period"] [data-testid="activity-stats-by-period-scroll"]')
    expect(scroller.exists()).toBe(true)
    expect(scroller.classes()).toContain('overflow-x-auto')
    const inner = scroller.find('div')
    expect(inner.attributes('style')).toMatch(/min-width:\s*\d+px/)
    const chart = wrapper.findComponent(BaseChartStub)
    const data = chart.props('data') as { labels: string[]; datasets: Array<{ data: number[] }> }
    expect(data.labels).toHaveLength(157)
    expect(data.datasets[0]!.data).toHaveLength(157)
    const options = chart.props('options') as { scales: { x: { ticks: { autoSkip: boolean; callback: (v: number, i: number) => string } } } }
    expect(options.scales.x.ticks.autoSkip).toBe(false)
    expect(options.scales.x.ticks.callback(0, 0)).toBe('L0')
    expect(options.scales.x.ticks.callback(1, 1)).toBe('')
    expect(options.scales.x.ticks.callback(4, 4)).toBe('L4')
  })
})

describe('管理者 UI（canManage）', () => {
  it('canManage=false では CSV ボタン・設定スイッチを出さず、設定 GET も呼ばない', async () => {
    const wrapper = mountPanel(false)
    await flushPromises()
    expect(wrapper.find('[data-testid="activity-stats-export-csv"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="activity-stats-top-visible-switch"]').exists()).toBe(false)
    expect(urls('/api/v1/activities/stats/settings')).toHaveLength(0)
  })

  it('canManage=true では設定を取得してスイッチと CSV ボタンを出す', async () => {
    const wrapper = mountPanel(true)
    await flushPromises()
    const gets = urls('/api/v1/activities/stats/settings')
    expect(gets).toHaveLength(1)
    expect(query(gets[0]!.url).get('scope_id')).toBe('42')
    expect(wrapper.find('[data-testid="activity-stats-export-csv"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="activity-stats-top-visible-switch"]').exists()).toBe(true)
  })

  it('canManage が後から true になったら設定を取得する（権限の取得待ち）', async () => {
    const wrapper = mountPanel(false)
    await flushPromises()
    expect(urls('/api/v1/activities/stats/settings')).toHaveLength(0)
    await wrapper.setProps({ canManage: true })
    await flushPromises()
    expect(urls('/api/v1/activities/stats/settings')).toHaveLength(1)
  })

  it('スイッチ変更で設定を PUT（version 付き）し、成功したら統計を取り直す', async () => {
    const wrapper = mountPanel(true)
    await flushPromises()
    expect(urls('/api/v1/activities/stats')).toHaveLength(1)
    await wrapper.findComponent(ToggleSwitchStub).vm.$emit('update:modelValue', true)
    await flushPromises()
    const puts = urls('/api/v1/activities/stats/settings').filter(c => c.opts?.method === 'PUT')
    expect(puts).toHaveLength(1)
    expect(puts[0]!.opts!.body).toEqual({ topParticipantsVisibleToMembers: true, version: null })
    expect(urls('/api/v1/activities/stats')).toHaveLength(2)
  })

  it('CSV ボタンで数値 ID の export を blob で取得して保存する', async () => {
    const wrapper = mountPanel(true)
    await flushPromises()
    await wrapper.find('[data-testid="activity-stats-export-csv"]').trigger('click')
    await flushPromises()
    const ex = urls('/api/v1/activities/export')
    expect(ex).toHaveLength(1)
    expect(query(ex[0]!.url).get('scope_id')).toBe('42')
    expect(ex[0]!.opts).toMatchObject({ responseType: 'blob' })
    expect(mocks.download).toHaveBeenCalledTimes(1)
  })
})

/** 検分（Codex）指摘の固定: 表示値と確定値・CSV の期間・入力の上書き・再取得の条件・ラベル幅・a11y・5xx のトースト */
describe('検分指摘の固定', () => {
  function httpError(status: number) {
    return Object.assign(new Error(String(status)), { response: { status }, statusCode: status })
  }
  function deferred<T>() {
    let resolve: (v: T) => void = () => {}
    const promise = new Promise<T>((res) => { resolve = res })
    return { promise, resolve }
  }

  it.each([400, 500])('公開設定の PUT が失敗（%i）したらスイッチを確定値へ戻す', async (status) => {
    const base = mocks.api.getMockImplementation()!
    mocks.api.mockImplementation(async (url: string, opts?: { method?: string }) => {
      if (url.split('?')[0] === '/api/v1/activities/stats/settings' && opts?.method === 'PUT') throw httpError(status)
      return base(url, opts)
    })
    const wrapper = mountPanel(true)
    await flushPromises()
    const sw = wrapper.findComponent(ToggleSwitchStub)
    await sw.vm.$emit('update:modelValue', true)
    await flushPromises()
    expect(sw.props('modelValue')).toBe(false)
    expect(urls('/api/v1/activities/stats')).toHaveLength(1)
    // 5xx は useApi の共通トーストに任せ、個別のトーストは出さない
    if (status >= 500) expect(mocks.showError).not.toHaveBeenCalled()
    else expect(mocks.showError).toHaveBeenCalledWith('activity.stats.settingsSaveError')
  })

  it('集計結果が無い間は CSV ボタンを無効にし、押しても出力しない', async () => {
    const pending = deferred<unknown>()
    statsResponse = () => pending.promise
    const wrapper = mountPanel(true)
    await flushPromises()
    const btn = wrapper.findAllComponents(ButtonStub).find(b => b.attributes('data-testid') === 'activity-stats-export-csv')!
    expect(btn.props('disabled')).toBe(true)
    await btn.trigger('click')
    await flushPromises()
    expect(urls('/api/v1/activities/export')).toHaveLength(0)
    pending.resolve({ data: stats() })
    await flushPromises()
    expect(btn.props('disabled')).toBe(false)
  })

  it('CSV はクリック時点の表示中の期間をリクエストとファイル名の両方に使う（未適用の入力は使わない）', async () => {
    const wrapper = mountPanel(true)
    await flushPromises()
    const [from] = wrapper.findAllComponents(DatePickerStub)
    await from!.vm.$emit('update:modelValue', new Date(2026, 5, 1))
    await wrapper.find('[data-testid="activity-stats-export-csv"]').trigger('click')
    await flushPromises()
    const q = query(urls('/api/v1/activities/export')[0]!.url)
    expect(q.get('date_from')).toBe('2025-12-01')
    expect(q.get('date_to')).toBe('2026-11-25')
    expect(mocks.download).toHaveBeenCalledWith(expect.any(Blob), 'activities_42_2025-12-01_2026-11-25.csv')
  })

  it.each([[400, true], [500, false]])('CSV の失敗（%i）で個別のトーストを出すか: %s', async (status, toast) => {
    const base = mocks.api.getMockImplementation()!
    mocks.api.mockImplementation(async (url: string, opts?: { method?: string }) => {
      if (url.split('?')[0] === '/api/v1/activities/export') throw httpError(status)
      return base(url, opts)
    })
    const wrapper = mountPanel(true)
    await flushPromises()
    await wrapper.find('[data-testid="activity-stats-export-csv"]').trigger('click')
    await flushPromises()
    expect(errors).toEqual([])
    expect(mocks.showError.mock.calls.some(c => c[0] === 'activity.stats.exportError')).toBe(toast)
  })

  it('統計の 5xx は個別のトーストを出さない（画面には fetchError を出す）', async () => {
    statsResponse = async () => { throw httpError(503) }
    const wrapper = mountPanel()
    await flushPromises()
    expect(wrapper.text()).toContain('activity.stats.fetchError')
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('統計の 5xx 以外の失敗は個別のトーストを出す', async () => {
    statsResponse = async () => { throw httpError(400) }
    mountPanel()
    await flushPromises()
    expect(mocks.showError).toHaveBeenCalledWith('activity.stats.fetchError')
  })

  it('送信した後に入力が変わっていたら、応答で入力欄を上書きしない', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    const pending = deferred<unknown>()
    statsResponse = () => pending.promise
    const [from] = wrapper.findAllComponents(DatePickerStub)
    await from!.vm.$emit('update:modelValue', new Date(2026, 0, 1))
    await wrapper.find('[data-testid="activity-stats-aggregate"]').trigger('click')
    // 応答待ちの間に利用者が入力を変える
    await from!.vm.$emit('update:modelValue', new Date(2026, 1, 1))
    await wrapper.findComponent(SelectStub).vm.$emit('update:modelValue', 'QUARTER')
    pending.resolve({ data: stats({ dateFrom: '2026-01-01', granularity: 'MONTH' }) })
    await flushPromises()
    expect(from!.props('modelValue')).toEqual(new Date(2026, 1, 1))
    expect(wrapper.findComponent(SelectStub).props('modelValue')).toBe('QUARTER')
  })

  it('設定を保存した後の再取得は、直近に適用した条件で行う（集計フォームの未適用の入力は使わない）', async () => {
    const wrapper = mountPanel(true)
    await flushPromises()
    await wrapper.findComponent(SelectStub).vm.$emit('update:modelValue', 'WEEK')
    await wrapper.find('[data-testid="activity-stats-aggregate"]').trigger('click')
    await flushPromises()
    // 適用せずにフォームだけ変える
    await wrapper.findComponent(SelectStub).vm.$emit('update:modelValue', 'YEAR')
    const [from] = wrapper.findAllComponents(DatePickerStub)
    await from!.vm.$emit('update:modelValue', new Date(2026, 5, 1))
    await wrapper.findComponent(ToggleSwitchStub).vm.$emit('update:modelValue', true)
    await flushPromises()
    const calls = urls('/api/v1/activities/stats')
    expect(calls).toHaveLength(3)
    const q = query(calls[2]!.url)
    expect(q.get('granularity')).toBe('WEEK')
    expect(q.get('date_from')).toBe('2025-12-01')
  })

  it('狭い画面でも日付ラベルが重ならない描画幅を確保する（棒は残す）', async () => {
    const byPeriod = Array.from({ length: 12 }, (_, i) => ({ periodStart: '2026-01-05', periodLabel: `2026-01-${String(i + 1).padStart(2, '0')}`, count: 1, participations: 1 }))
    statsResponse = async () => ({ data: stats({ granularity: 'WEEK', byPeriod }) })
    const wrapper = mountPanel()
    await flushPromises()
    const style = wrapper.find('[data-testid="activity-stats-by-period-scroll"] div').attributes('style')!
    const px = Number(/min-width:\s*(\d+)px/.exec(style)![1])
    // 12 本はすべてラベルを出すので、1 本あたりの幅が 10 文字のラベル幅以上
    expect(px / 12).toBeGreaterThanOrEqual(periodLabelWidthPx(10))
    const data = wrapper.findComponent(BaseChartStub).props('data') as { datasets: Array<{ data: number[] }> }
    expect(data.datasets[0]!.data).toHaveLength(12)
  })

  it('集計単位のラベルを Select の aria-labelledby に関連付ける', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    const id = wrapper.findComponent(SelectStub).attributes('aria-labelledby')
    expect(id).toBeTruthy()
    const label = wrapper.find(`#${id}`)
    expect(label.exists()).toBe(true)
    expect(label.text()).toBe('activity.stats.granularityLabel')
  })
})
