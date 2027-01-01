import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import PerformancePage from '~/pages/my/performance.vue'
import ServiceRecordsPage from '~/pages/my/service-records.vue'
import { serviceRecordWire } from '../teams/teamBusinessWire'
import { attachmentWire, customFieldWire, myMetricWire, myPerformanceWire } from './myRecordsWire'

/**
 * マイサービス履歴・マイパフォーマンス（CMP-261224-1451）。
 * 通信（useApi）だけを BE の応答の形でモックし、画面・API 層・表示部品は実物を使う。
 */
const { api, notify } = vi.hoisted(() => ({
  api: vi.fn<(url: string) => Promise<unknown>>(),
  notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn(), showSuccess: vi.fn(), showError: vi.fn() },
}))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
// 起動プラグイン（extended-scope-closure）が実 API を呼ばないようにする
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: () => Promise.resolve([]), getAnonymousFlags: () => Promise.resolve([]),
}))

const EMPTY_RECORDS = 'サービス履歴がありません'
const EMPTY_PERFORMANCE = 'パフォーマンスデータがありません'
const RETRY = '[data-testid="load-error-state-retry"]'
const MORE = '[data-testid="service-records-more"]'
const MORE_RETRY = '[data-testid="service-records-more-error-retry"]'
const fail = (statusCode: number) => Object.assign(new Error('x'), { statusCode, response: { status: statusCode } })

type RecordWire = { [K in keyof typeof serviceRecordWire]: unknown }
const record = (id: number, over: Partial<RecordWire> = {}) => ({ ...serviceRecordWire, id, title: `記録${id}`, ...over })
const recordsPage = (data: unknown[], page = 0, totalPages = 1) =>
  ({ data, meta: { total: 0, page, size: 20, totalPages } })
const range = (from: number, to: number) => Array.from({ length: to - from + 1 }, (_, i) => record(from + i))

let wrapper: VueWrapper | undefined
async function open(page: Parameters<typeof mountSuspended>[0]) {
  wrapper = await mountSuspended(page)
  await flushPromises()
  return wrapper
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const titles = () => wrapper!.findAll('[data-testid="my-service-record"] h2').map(h => h.text())
const click = async (selector: string) => {
  await wrapper!.get(selector).trigger('click')
  await flushPromises()
}
const calls = (path: string) => api.mock.calls.map(([url]) => url).filter(url => url.split('?')[0] === path)
const recordCalls = () => calls('/api/v1/service-records/me')

beforeEach(async () => {
  vi.resetAllMocks()
  await useNuxtApp().$i18n.setLocale('ja')
})
afterEach(() => wrapper?.unmount())

describe('マイサービス履歴', () => {
  it('記録ごとにチーム名・施術日・題名・メモ・カスタム項目・添付を出す', async () => {
    api.mockResolvedValue(recordsPage([record(1, {
      customFields: [
        customFieldWire,
        { ...customFieldWire, fieldId: 2, fieldName: 'メニュー', fieldType: 'MULTISELECT', value: '["カット","カラー"]' },
        { ...customFieldWire, fieldId: 3, fieldName: '同意', fieldType: 'CHECKBOX', value: 'true' },
        { ...customFieldWire, fieldId: 4, fieldName: '次回', fieldType: 'DATE', value: '2026-05-01' },
        { ...customFieldWire, fieldId: 5, fieldName: '未入力', fieldType: 'TEXT', value: null },
      ],
      attachments: [attachmentWire],
    }), record(2, { teamName: '別のチーム', note: null })]))
    await open(ServiceRecordsPage)
    const [first, second] = wrapper!.findAll('[data-testid="my-service-record"]')
    const body = first!.text().replace(/\s+/g, ' ')
    for (const shown of ['テストチーム', '2026/04/10', '記録1', '初回来店', '施術内容', 'カラー', '次回', '2026/05/01', '添付ファイル']) {
      expect(body).toContain(shown)
    }
    expect(first!.findAll('dd').map(d => d.text())).toEqual(['カラー', 'カット, カラー', 'はい', '2026/05/01'])
    const links = first!.findAll('a')
    expect(links.map(a => [a.text(), a.attributes('href'), a.attributes('target'), a.attributes('rel')]))
      .toEqual([['before.jpg', 'https://files.example.test/before.jpg', '_blank', 'noopener noreferrer']])
    expect(links[0]!.classes()).toContain('min-h-11')
    expect(second!.text()).toContain('別のチーム')
    expect(second!.text()).not.toContain('添付ファイル')
    // リアクションは出さない
    expect(first!.findAll('button')).toHaveLength(0)
    expect(wrapper!.find(MORE).exists()).toBe(false)
  })

  it('カスタム項目の値が想定の形でなければ、そのまま出す', async () => {
    api.mockResolvedValue(recordsPage([record(1, {
      customFields: [
        { ...customFieldWire, fieldType: 'MULTISELECT', value: 'カット' },
        { ...customFieldWire, fieldId: 2, fieldType: 'CHECKBOX', value: 'false' },
        { ...customFieldWire, fieldId: 3, fieldType: 'DATE', value: '来月' },
      ],
    })]))
    await open(ServiceRecordsPage)
    expect(wrapper!.findAll('dd').map(d => d.text())).toEqual(['カット', 'いいえ', '来月'])
  })

  it('21件目以降は「もっと見る」で続きを足す。連打しても 1 回だけ送り、重なった記録は 1 つにする', async () => {
    api.mockResolvedValueOnce(recordsPage(range(1, 20), 0, 2))
    await open(ServiceRecordsPage)
    expect(titles()).toHaveLength(20)
    let deliver = (_: unknown) => {}
    api.mockImplementationOnce(() => new Promise((resolve) => { deliver = resolve }))
    const more = wrapper!.get(MORE)
    expect(more.text()).toBe('もっと見る')
    expect(more.classes()).toContain('min-h-11')
    ;(more.element as HTMLButtonElement).click()
    ;(more.element as HTMLButtonElement).click()
    await flushPromises()
    expect(recordCalls().map(url => new URLSearchParams(url.split('?')[1]).get('page'))).toEqual(['0', '1'])
    deliver(recordsPage(range(20, 22), 1, 2))
    await flushPromises()
    expect(titles()).toEqual(range(1, 22).map(r => r.title))
    expect(wrapper!.find(MORE).exists()).toBe(false)
  })

  it('続きの取得に失敗しても今の一覧を残し、同じページを再試行できる', async () => {
    api.mockResolvedValueOnce(recordsPage(range(1, 20), 0, 2)).mockRejectedValueOnce(fail(503))
    await open(ServiceRecordsPage)
    await click(MORE)
    expect(titles()).toHaveLength(20)
    expect(text()).toContain('続きの取得に失敗しました')
    expect(notify.error, '5xx の通知は useApi が出す').not.toHaveBeenCalled()
    api.mockResolvedValueOnce(recordsPage(range(21, 21), 1, 2))
    await click(MORE_RETRY)
    expect(titles()).toHaveLength(21)
    expect(text()).not.toContain('続きの取得に失敗しました')
    expect(recordCalls().map(url => new URLSearchParams(url.split('?')[1]).get('page'))).toEqual(['0', '1', '1'])
  })

  it('0件なら、共有されていない記録は出ないことを添える', async () => {
    api.mockResolvedValue(recordsPage([], 0, 0))
    await open(ServiceRecordsPage)
    expect(text()).toContain(EMPTY_RECORDS)
    expect(text()).toContain('チームが共有していない記録は表示されません')
    expect(wrapper!.find(MORE).exists()).toBe(false)
  })

  it('最初の取得に失敗したら空とは表示せず、再試行で表示できる', async () => {
    api.mockRejectedValueOnce(fail(500)).mockResolvedValueOnce(recordsPage([record(1)]))
    await open(ServiceRecordsPage)
    expect(text()).not.toContain(EMPTY_RECORDS)
    expect(notify.error).not.toHaveBeenCalled()
    await click(RETRY)
    expect(titles()).toEqual(['記録1'])
  })
})

describe('マイパフォーマンス', () => {
  const metric = (index: number) => wrapper!.findAll('[data-testid="my-metric"]')[index]!

  it('チームごとに見出しを出し、指標の集計済みの値と単位・最新の記録・達成率を出す', async () => {
    api.mockResolvedValue({
      data: [
        { ...myPerformanceWire, metrics: [
          myMetricWire,
          { ...myMetricWire, metricId: 2, name: 'シュート数', unit: null, aggregatedValue: 5, targetValue: null, achievementRate: null,
            latestRecord: { ...myMetricWire.latestRecord, value: 2, note: null } },
        ] },
        { ...myPerformanceWire, teamId: 43, teamName: '別のチーム' },
      ],
    })
    await open(PerformancePage)
    expect(wrapper!.findAll('h2').map(h => h.text())).toEqual(['テストチーム', '別のチーム'])
    expect(wrapper!.findAll('[data-testid="my-metric"]')).toHaveLength(3)

    expect(metric(0).get('[data-testid="aggregated-value"]').text().replace(/\s+/g, ' ')).toBe('8.7 km')
    const first = metric(0).text().replace(/\s+/g, ' ')
    for (const shown of ['走行距離', '最新の記録', '2026/04/01', '9.25 km', '向かい風', '達成率 87%']) expect(first).toContain(shown)

    expect(metric(1).get('[data-testid="aggregated-value"]').text()).toBe('5')
    expect(metric(1).text()).not.toContain('達成率')
    expect(metric(1).text()).not.toContain('km')
    expect(calls('/api/v1/performance/me')).toHaveLength(1)
  })

  // 言語の切り替えは言語ファイルの初回読み込みで数秒かかるので、時間の上限を延ばす
  it.each([
    ['ja', '11.42 秒', '11.38 秒', '達成率 87.5%', '1,234.5 秒', '11.4167 秒'],
    ['en', '11.42 秒', '11.38 秒', '87.5%', '1,234.5 秒', '11.4167 秒'],
    ['de', '11,42 秒', '11,38 秒', '87,5 %', '1.234,5 秒', '11,4167 秒'],
    ['es', '11,42 秒', '11,38 秒', '87,5 %', '1234,5 秒', '11,4167 秒'],
  ] as const)('値は表示言語の書式で元の桁のまま、平均だけ小数 2 桁まで出す: %s', async (lang, average, latest, rate, total, max) => {
    await useNuxtApp().$i18n.setLocale(lang)
    const latestRecord = { ...myMetricWire.latestRecord, value: 11.38 }
    const base = { ...myMetricWire, unit: '秒', achievementRate: 0.875, latestRecord }
    api.mockResolvedValue({ data: [{ ...myPerformanceWire, metrics: [
      { ...base, aggregatedValue: 11.4167 },
      { ...base, metricId: 2, aggregationType: 'SUM', aggregatedValue: 1234.5 },
      { ...base, metricId: 3, aggregationType: 'MAX', aggregatedValue: 11.4167 },
    ] }] })
    await open(PerformancePage)
    expect(wrapper!.findAll('[data-testid="aggregated-value"]').map(v => v.text())).toEqual([average, total, max])
    const first = metric(0).text().replace(/\s+/g, ' ')
    expect(first).toContain(latest)
    expect(first).toContain(rate)
  }, 60_000)

  it('小さいほど良い指標（最小）は、目標があっても達成率を出さない', async () => {
    const seconds = { ...myMetricWire, unit: '秒', aggregationType: 'MIN', aggregatedValue: 50.9, targetValue: 50, achievementRate: 1.018 }
    api.mockResolvedValue({ data: [{ ...myPerformanceWire, metrics: [
      seconds, ...['SUM', 'AVG', 'MAX', 'LATEST'].map((aggregationType, i) => ({ ...seconds, metricId: i + 2, aggregationType })),
    ] }] })
    await open(PerformancePage)
    expect(metric(0).text()).toContain('50.9 秒')
    expect(wrapper!.findAll('[data-testid="my-metric"]').map(m => m.text().includes('達成率 101.8%')))
      .toEqual([false, true, true, true, true])
    expect(metric(0).text()).not.toContain('達成率')
  })

  it('指標名・集計方法・値・目標・達成率の順に出し、集計方法は 5 種とも言葉で示す', async () => {
    const base = { ...myMetricWire, unit: '秒', aggregatedValue: 50.9, targetValue: 50.25, achievementRate: 1.013, latestRecord: null }
    api.mockResolvedValue({ data: [{ ...myPerformanceWire, metrics:
      ['SUM', 'AVG', 'MAX', 'MIN', 'LATEST'].map((aggregationType, i) => ({ ...base, metricId: i + 1, aggregationType })),
    }] })
    await open(PerformancePage)
    const lines = wrapper!.findAll('[data-testid="my-metric"]').map(m => m.findAll('h3, p').map(p => p.text()))
    expect(lines).toEqual([
      ['走行距離', '合計', '50.9 秒', '目標 50.25 秒', '達成率 101.3%'],
      ['走行距離', '平均', '50.9 秒', '目標 50.25 秒', '達成率 101.3%'],
      ['走行距離', '最大', '50.9 秒', '目標 50.25 秒', '達成率 101.3%'],
      ['走行距離', '最小', '50.9 秒', '目標 50.25 秒'],
      ['走行距離', '最新', '50.9 秒', '目標 50.25 秒', '達成率 101.3%'],
    ])
  })

  it('目標が無ければ目標を出さず、目標は表示言語の書式で出す', async () => {
    await useNuxtApp().$i18n.setLocale('de')
    api.mockResolvedValue({ data: [{ ...myPerformanceWire, metrics: [
      { ...myMetricWire, targetValue: 1234.5 },
      { ...myMetricWire, metricId: 2, targetValue: null, achievementRate: null },
    ] }] })
    await open(PerformancePage)
    expect(metric(0).text()).toContain('Ziel: 1.234,5 km')
    expect(metric(0).text()).toContain('Durchschnitt')
    expect(metric(1).text()).not.toContain('Ziel')
  }, 60_000)

  it('0件なら「データがありません」を出す', async () => {
    api.mockResolvedValue({ data: [] })
    await open(PerformancePage)
    expect(text()).toContain(EMPTY_PERFORMANCE)
  })

  it.each([
    ['500（通知は useApi が出す）', fail(500), 0],
    ['通信断', new TypeError('Failed to fetch'), 1],
  ])('取得に失敗したら空とは表示せず、再試行で表示できる: %s', async (_name, error, toasts) => {
    api.mockRejectedValueOnce(error).mockResolvedValueOnce({ data: [myPerformanceWire] })
    await open(PerformancePage)
    expect(text()).not.toContain(EMPTY_PERFORMANCE)
    expect(notify.error).toHaveBeenCalledTimes(toasts)
    await click(RETRY)
    expect(text()).toContain('走行距離')
  })
})
