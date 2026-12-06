import { mountSuspended } from '@nuxt/test-utils/runtime'
import { afterEach, beforeAll, describe, expect, it } from 'vitest'
import { defineComponent, h } from 'vue'
import CampaignDataTables from './CampaignDataTables.vue'
import CampaignMetricsCards from './CampaignMetricsCards.vue'
import type {
  BreakdownResponse,
  CampaignPerformanceResponse,
  CreativeComparisonResponse,
} from '~/types/advertiser'

const PERFORMANCE: CampaignPerformanceResponse = {
  campaignId: 12,
  campaignName: 'QA campaign',
  status: 'ACTIVE',
  pricingModel: 'CPM',
  summary: {
    totalImpressions: 1234,
    totalClicks: 0,
    avgCtr: 0,
    totalCost: 0,
    avgCpm: 0,
    avgCpc: null,
    conversions: 0,
    conversionRate: null,
    costPerConversion: null,
  },
  benchmark: {
    platformAvgCtr: 0,
    yourCtrPercentile: null,
    sameTemplateAvgCtr: 0,
    sameTemplateAvgCpc: null,
  },
  points: [{ period: '2026-10-22', impressions: 1234, clicks: 0, ctr: 0, cost: 0, conversions: null }],
}
const CREATIVES: CreativeComparisonResponse = {
  campaignId: 12,
  creatives: [{ adId: 81, title: 'QA creative', impressions: 0, clicks: 0, ctr: 0, cost: 0, conversionRank: null }],
  winner: { adId: 81, reason: 'CTR が 24.0% 高い' },
}
const BREAKDOWN: BreakdownResponse = {
  campaignId: 12,
  breakdownBy: 'REGION',
  items: [
    { prefecture: '東京都', template: 'QA template', impressions: 0, clicks: 0, ctr: 0, cost: 0, unitPrice: null },
    { prefecture: null, template: 'QA template', impressions: 0, clicks: 0, ctr: 0, cost: 0, unitPrice: null },
    { prefecture: null, template: null, impressions: 0, clicks: 0, ctr: 0, cost: 0, unitPrice: null },
  ],
}

function setLocale(locale: 'ja' | 'en' | 'zh' | 'ko' | 'es' | 'de') {
  return useNuxtApp().$i18n.setLocale(locale)
}

beforeAll(async () => {
  // 実辞書を事前に読み、各試験ではマウント後の切替と DOM 更新を検証する。
  for (const locale of ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const) {
    await useNuxtApp().$i18n.loadLocaleMessages(locale)
  }
})
afterEach(async () => { await setLocale('ja') })

describe('広告キャンペーンの共有指標・表', () => {
  it.each([
    ['ja', 'インプレッション', '日次推移', '費用'],
    ['en', 'Impressions', 'Daily trends', 'Cost'],
    ['zh', '展示次数', '每日趋势', '费用'],
    ['ko', '노출수', '일별 추이', '비용'],
    ['es', 'Impresiones', 'Evolución diaria', 'Coste'],
    ['de', 'Impressionen', 'Tagesverlauf', 'Kosten'],
  ] as const)('マウント済みの両部品が %s への言語切替に追従する', async (locale, impressions, daily, cost) => {
    await setLocale(locale === 'ja' ? 'en' : 'ja')
    const wrapper = await mountSuspended(defineComponent({
      setup: () => () => h('div', [
        h(CampaignMetricsCards, { performance: PERFORMANCE }),
        h(CampaignDataTables, { points: PERFORMANCE.points, creatives: CREATIVES, breakdown: BREAKDOWN }),
      ]),
    }))

    try {
      await setLocale(locale)
      expect(wrapper.getComponent(CampaignMetricsCards).findAll('p').map(label => label.text())).toContain(impressions)
      expect(wrapper.getComponent(CampaignDataTables).get('h2').text()).toBe(daily)
      expect(wrapper.get('thead').findAll('th').at(-1)?.text()).toBe(cost)
    } finally {
      wrapper.unmount()
    }
  })

  it('CPM/CPC・0件とnull・コンバージョンと比較の有無を区別し、数値と円表記を保持する', async () => {
    await setLocale('en')
    const wrapper = await mountSuspended(CampaignMetricsCards, { props: { performance: PERFORMANCE } })
    const paragraphs = () => wrapper.findAll('p').map(item => item.text())
    const value = (label: string) => {
      const items = paragraphs()
      expect(items).toContain(label)
      return items[items.indexOf(label) + 1]
    }

    try {
      expect(value('Impressions')).toBe((1234).toLocaleString())
      expect(value('Clicks')).toBe('0')
      expect(value('CTR')).toBe('0%')
      expect(value('Ad spend')).toBe('¥0')
      expect(value('Average CPM')).toBe('¥0')
      expect(value('Conversions')).toBe('0')
      expect(value('CVR')).toBe('-%')
      expect(value('CPA')).toBe('¥-')
      expect(wrapper.get('h2').text()).toBe('Benchmark comparison')
      expect(value('Platform average CTR')).toBe('0%')
      expect(value('Your CTR percentile')).toBe('-%')
      expect(value('Average CPC for the same template')).toBe('¥-')

      await wrapper.setProps({ performance: {
        ...PERFORMANCE,
        pricingModel: 'CPC',
        summary: { ...PERFORMANCE.summary, conversions: null },
        benchmark: null,
      } })
      expect(value('Average CPC')).toBe('¥-')
      expect(paragraphs()).not.toContain('Average CPM')
      expect(paragraphs()).not.toContain('Conversions')
      expect(wrapper.find('h2').exists()).toBe(false)

      await wrapper.setProps({ performance: {
        ...PERFORMANCE,
        pricingModel: 'CPC',
        summary: { ...PERFORMANCE.summary, avgCpc: 2500, conversions: 2, conversionRate: 3, costPerConversion: 400 },
      } })
      expect(value('Average CPC')).toBe(`¥${(2500).toLocaleString()}`)
      expect(value('Conversions')).toBe('2')
      expect(value('CVR')).toBe('3%')
      expect(value('CPA')).toBe('¥400')
    } finally {
      wrapper.unmount()
    }
  })

  it('実テーブルが列・空配列・勝者の有無を維持し、APIからの動的データを改変しない', async () => {
    await setLocale('en')
    const wrapper = await mountSuspended(CampaignDataTables, {
      props: { points: PERFORMANCE.points, creatives: CREATIVES, breakdown: BREAKDOWN },
    })
    const headings = () => wrapper.findAll('h2').map(item => item.text())
    const cells = (tableIndex: number) => wrapper.findAll('tbody')[tableIndex]?.findAll('td').map(item => item.text())

    try {
      expect(headings()).toEqual(['Daily trends', 'Creative comparison', 'Breakdown (REGION)'])
      const columns = wrapper.findAll('thead').map(header => header.findAll('th').map(cell => cell.text()))
      expect(columns).toEqual([
        ['Period', 'Impressions', 'Clicks', 'CTR', 'Cost'],
        ['Creative', 'Impressions', 'Clicks', 'CTR', 'Cost'],
        ['Segment', 'Impressions', 'Clicks', 'CTR', 'Cost'],
      ])
      expect(cells(0)).toEqual(['2026-10-22', (1234).toLocaleString(), '0', '0%', '¥0'])
      expect(cells(1)).toEqual(['QA creative', '0', '0', '0%', '¥0'])
      expect(cells(2)?.filter((_, index) => index % 5 === 0)).toEqual(['東京都', 'QA template', '-'])
      expect(wrapper.text()).toContain('Winner: Ad #81 — CTR が 24.0% 高い')

      await wrapper.setProps({ creatives: { ...CREATIVES, winner: null } })
      expect(headings()).toContain('Creative comparison')
      expect(wrapper.text()).not.toContain('Winner:')

      await wrapper.setProps({ points: [], creatives: { ...CREATIVES, creatives: [] }, breakdown: { ...BREAKDOWN, items: [] } })
      expect(headings()).toEqual([])
      expect(wrapper.findAll('table')).toHaveLength(0)

      await wrapper.setProps({ creatives: null, breakdown: null })
      expect(wrapper.findAll('table')).toHaveLength(0)
    } finally {
      wrapper.unmount()
    }
  })
})
