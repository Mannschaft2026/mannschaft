import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { Chart } from 'chart.js'
import AnalyticsPage from '~/pages/system-admin/analytics.vue'

/**
 * 分析画面のグラフ（収益トレンド・ユーザー増減）が、データの届いた後に描かれることを確かめる。
 *
 * 以前は、データが届いた時点では読み込み中の表示のままで canvas がまだ無く、グラフが一度も描かれなかった。
 * chart.js はモックせず（BaseChart.spec.ts と同じ理由）、画面の canvas に結び付いた Chart の中身を見る。
 */
const { api } = vi.hoisted(() => ({
  api: {
    getRevenueSummary: vi.fn(),
    getRevenueTrend: vi.fn(),
    getUsersTrend: vi.fn(),
    getChurnAnalysis: vi.fn(),
    getModuleRanking: vi.fn(),
  },
}))
mockNuxtImport('useSystemAdminAnalyticsApi', () => () => api)
mockNuxtImport('useAuthStore', () => () => ({ isSystemAdmin: true, loadFromStorage: () => {} }))

const revenue = (...points: Array<[string, number]>) => ({
  data: { points: points.map(([period, netRevenue]) => ({ period, netRevenue })) },
})
const users = (...points: Array<[string, number, number]>) => ({
  data: { points: points.map(([period, newUsers, churnedUsers]) => ({ period, newUsers, churnedUsers })) },
})

let wrapper: VueWrapper
/** 画面にあるグラフの種類・横軸・系列の値。描かれていない canvas は null になる。 */
const charts = () =>
  wrapper.findAll('canvas').map((canvas) => {
    const chart = Chart.getChart(canvas.element as HTMLCanvasElement)
    if (!chart) return null
    const { type } = chart.config as { type: string }
    return { type, labels: chart.data.labels, values: chart.data.datasets.map((d) => d.data) }
  })
async function mount() {
  wrapper = await mountSuspended(AnalyticsPage, { attachTo: document.body })
  await flushPromises()
}

describe('システム管理の分析: グラフの描画', () => {
  beforeEach(async () => {
    // happy-dom には canvas の 2D コンテキストが無い
    vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation(function (this: HTMLCanvasElement) {
      return new Proxy({}, {
        get: (_target, prop) => {
          if (prop === 'canvas') return this
          if (prop === 'measureText') return () => ({ width: 0 })
          return () => {}
        },
        set: () => true,
      }) as never
    })
    vi.spyOn(console, 'error').mockImplementation(() => {})
    for (const fn of Object.values(api)) fn.mockReset().mockResolvedValue({ data: {} })
    await useNuxtApp().$i18n.setLocale('ja')
  })
  afterEach(() => {
    wrapper.unmount()
    vi.restoreAllMocks()
  })

  it('データが届いたら、2つのグラフを描く（離脱は負の値で描く）', async () => {
    api.getRevenueTrend.mockResolvedValue(revenue(['2026-11', 100], ['2026-12', 250]))
    api.getUsersTrend.mockResolvedValue(users(['2026-11', 5, 0], ['2026-12', 8, 2]))
    await mount()
    expect(charts()).toEqual([
      { type: 'line', labels: ['2026-11', '2026-12'], values: [[100, 250]] },
      { type: 'bar', labels: ['2026-11', '2026-12'], values: [[5, 8], [0, -2]] },
    ])
  })

  it('期間を変えたら、新しい期間のデータで描き直す', async () => {
    api.getRevenueTrend.mockResolvedValue(revenue(['2026-12', 250]))
    api.getUsersTrend.mockResolvedValue(users(['2026-12', 8, 2]))
    await mount()
    api.getRevenueTrend.mockResolvedValue(revenue(['2026-11', 100]))
    api.getUsersTrend.mockResolvedValue(users(['2026-11', 5, 1]))
    wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', 'last_month')
    await flushPromises()
    expect(api.getRevenueTrend).toHaveBeenCalledTimes(2)
    expect(charts()).toEqual([
      { type: 'line', labels: ['2026-11'], values: [[100]] },
      { type: 'bar', labels: ['2026-11'], values: [[5], [-1]] },
    ])
  })

  it('期間を続けて変えたとき、遅れて届いた前の期間の応答で上書きしない', async () => {
    await mount()
    const select = (period: string) => wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', period)
    let finishOld: (value: unknown) => void = () => {}
    api.getRevenueTrend.mockReturnValueOnce(new Promise((resolve) => (finishOld = resolve)))
    select('this_year')
    await flushPromises()
    api.getRevenueTrend.mockResolvedValue(revenue(['2026-12-01', 250]))
    api.getUsersTrend.mockResolvedValue(users(['2026-12-01', 8, 2]))
    select('last_month')
    await flushPromises()
    finishOld(revenue(['2026-01', 1]))
    await flushPromises()
    expect(charts().map((c) => c?.labels)).toEqual([['2026-12-01'], ['2026-12-01']])
  })

  // BE は集計の粒度ごとに期間の上限を持ち（日次は90日）、超えると 400 を返す
  it.each([
    { period: 'this_month', granularity: 'DAILY', maxDays: 90 },
    { period: 'last_month', granularity: 'DAILY', maxDays: 90 },
    { period: 'last_3_months', granularity: 'WEEKLY', maxDays: 364 },
    { period: 'this_year', granularity: 'MONTHLY', maxDays: 366 },
  ] as const)('$period は、期間の上限に収まる粒度（$granularity）で取得する', async ({ period, granularity, maxDays }) => {
    await mount()
    wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', period)
    await flushPromises()
    for (const fn of [api.getRevenueTrend, api.getUsersTrend]) {
      const params = fn.mock.lastCall![0] as { from: string; to: string; granularity: string }
      expect(params.granularity).toBe(granularity)
      expect((Date.parse(params.to) - Date.parse(params.from)) / 86_400_000 + 1).toBeLessThanOrEqual(maxDays)
    }
  })

  it('データが空のときは描かず「データなし」を、取得に失敗したときは失敗を出す', async () => {
    api.getRevenueTrend.mockRejectedValue(new Error('x'))
    api.getUsersTrend.mockResolvedValue(users())
    await mount()
    expect(charts().filter(Boolean)).toEqual([])
    const { t } = useNuxtApp().$i18n
    expect(wrapper.findAll('[role="alert"]').map((e) => e.text())).toEqual([t('error.section_load_failed')])
    expect(wrapper.text().split(t('admin_system.analytics.no_data'))).toHaveLength(3)
  })
})
