// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createPinia } from 'pinia'
import { createI18n } from 'vue-i18n'
import Dashboard from '~/pages/organizations/[slug]/advertiser/index.vue'
import Invoices from '~/pages/organizations/[slug]/advertiser/invoices.vue'
import CreditLimitRequests from '~/pages/organizations/[slug]/advertiser/credit-limit-requests.vue'
import ReportSchedules from '~/pages/organizations/[slug]/advertiser/report-schedules.vue'
import RateSimulator from '~/pages/organizations/[slug]/advertiser/rate-simulator.vue'
import ja from '~/locales/ja/advertising.json'
import en from '~/locales/en/advertising.json'
import zh from '~/locales/zh/advertising.json'
import ko from '~/locales/ko/advertising.json'
import es from '~/locales/es/advertising.json'
import de from '~/locales/de/advertising.json'

/**
 * CMP-260905-2214: 組織の広告5画面の文言を、本番の辞書（6言語）で実際に描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・値の埋め込み・
 * 表示中の言語切替（選択肢の追従）を見る。
 */
const api = vi.hoisted(() => ({
  getAccount: vi.fn(),
  getOverview: vi.fn(),
  getInvoices: vi.fn(),
  getInvoiceDetail: vi.fn(),
  getCreditLimitRequests: vi.fn(),
  getReportSchedules: vi.fn(),
  deleteReportSchedule: vi.fn(),
  simulateRate: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))
vi.mock('~/composables/useAdvertiserApi', () => ({ useAdvertiserApi: () => api }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' } }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useOrganizationNumericId', () => () => ({ resolveOrganizationNumericId: async () => '632' }))

const messages = { ja, en, zh, ko, es, de }
type Locale = keyof typeof messages
const locales = Object.keys(messages) as Locale[]
// import した辞書はビルド時にコンパイル済みの形になるため、期待値は JSON の原文から取る。
type AdvertiserPages = Record<'dashboard' | 'invoices' | 'credit_limit_requests' | 'report_schedules' | 'rate_simulator', Record<string, string>>
const rawPages = (locale: Locale) => (JSON.parse(
  readFileSync(resolve(process.cwd(), `app/locales/${locale}/advertising.json`), 'utf8').replace(/^\uFEFF/, ''),
) as { advertising: { teams_page: AdvertiserPages } }).advertising.teams_page

// 渡された文言（label・header・placeholder・選択肢）を属性として、本文をスロットとして DOM に出す代用品。
const passthrough = defineComponent({
  inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => {
    const texts = ['label', 'header', 'title', 'placeholder'].filter(k => attrs[k]).map(k => [`data-${k}`, attrs[k]])
    const options = Array.isArray(attrs.options) ? { 'data-options': JSON.stringify(attrs.options) } : {}
    return h('div', { ...Object.fromEntries(texts), ...options, onClick: attrs.onClick }, [slots.header?.(), slots.default?.(), slots.footer?.()])
  },
})
// 1行目を #row-click で選べる表
const table = defineComponent({
  inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => h('div', {
    'data-testid': 'table',
    'onClick': () => (attrs.onRowClick as ((e: { data: unknown }) => void) | undefined)?.({ data: (attrs.value as unknown[])[0] }),
  }, slots.default?.()),
})

function render(component: Parameters<typeof mount>[0], locale: Locale) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages })
  const stubs = Object.fromEntries(
    ['PageHeader', 'SectionCard', 'Button', 'Select', 'Column', 'Dialog', 'Message', 'InputText', 'InputNumber', 'Textarea', 'Tag', 'ProgressBar', 'LoadingBounce', 'DashboardErrorState', 'NuxtLink'].map(n => [n, passthrough]),
  )
  const wrapper = mount(component, { global: { plugins: [i18n, createPinia()], stubs: { ...stubs, DataTable: table } } })
  return { wrapper, i18n }
}

const fill = (text: string | undefined, name: string, value: string) => (text ?? '').replace(`{${name}}`, value)

/** 未解決のキーが残らず、日本語以外では仮名が出ないこと。 */
function expectTranslated(source: string, locale: Locale) {
  const html = source.replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/advertising\.[a-z_]+\./)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
}

const account = { status: 'PENDING', companyName: 'ACME', contactEmail: 'a@example.com' }
const overview = {
  activeCampaigns: 1, totalCampaigns: 2, totalImpressions: 10, totalClicks: 1, avgCtr: 1, totalCost: 5, monthlyBudgetUsedPct: 42,
  campaigns: [{ campaignId: 1, campaignName: 'C', status: 'ACTIVE', impressions: 1, clicks: 1, ctr: 1, cost: 1 }],
}
const invoice = { id: 1, invoiceNumber: 'INV-1', invoiceMonth: '2026-12', totalWithTax: 1100, status: 'ISSUED', dueDate: null }

beforeEach(() => {
  vi.resetAllMocks()
  api.getAccount.mockResolvedValue({ data: account })
  api.getOverview.mockResolvedValue({ data: overview })
  api.getInvoices.mockResolvedValue({ data: [invoice] })
  api.getInvoiceDetail.mockResolvedValue({ data: { ...invoice, totalAmount: 1000, taxRate: 10, taxAmount: 100, items: [] } })
  api.getCreditLimitRequests.mockResolvedValue({ data: [] })
  api.getReportSchedules.mockResolvedValue({ data: [{ id: 1, frequency: 'WEEKLY', recipients: ['x@example.com'], lastSentAt: '2026-12-01' }] })
  api.simulateRate.mockResolvedValue({ data: {
    rateCard: { unitPrice: 1, unitLabel: 'CPM', minDailyBudget: 1 },
    estimate: { totalCost: 1, totalWithTax: 1, taxAmount: 1, dailyCost: 1 },
    comparison: [{ label: 'x', unitPrice: 1, totalCost: 1 }],
  } })
})

describe.each(locales)('組織の広告画面（%s）', (locale) => {
  const page = rawPages(locale)

  it('ダッシュボード: 登録済みの表示と予算消化の値', async () => {
    const { wrapper } = render(Dashboard, locale)
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.html()).toContain(page.dashboard.pending_notice)
    expect(wrapper.text()).toContain(fill(page.dashboard.budget_used_label, 'pct', '42'))
    expect(wrapper.html()).toContain(page.dashboard.nav_credit_limit_requests)
  })

  it('ダッシュボード: 未登録の案内', async () => {
    api.getAccount.mockRejectedValue(Object.assign(new Error('x'), { response: { status: 404 } }))
    const { wrapper } = render(Dashboard, locale)
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(page.dashboard.not_registered_description)
  })

  it('ダッシュボード: 停止中の案内', async () => {
    api.getAccount.mockResolvedValue({ data: { ...account, status: 'SUSPENDED' } })
    const { wrapper } = render(Dashboard, locale)
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(page.dashboard.suspended_notice)
  })

  it('請求書: 一覧と詳細（税率の値）', async () => {
    const { wrapper } = render(Invoices, locale)
    await flushPromises()
    await wrapper.find('[data-testid="table"]').trigger('click')
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(`${fill(page.invoices.tax_label, 'rate', '10')} ¥100`)
    expect(wrapper.text()).toContain(`${page.invoices.subtotal_label} ¥1,000`)
    expect(wrapper.text()).toContain(`${page.invoices.total_label} ¥1,100`)
    expect(wrapper.html()).toContain(page.invoices.status_overdue)
  })

  it('与信枠の増額申請: 一覧・入力欄', async () => {
    const { wrapper } = render(CreditLimitRequests, locale)
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.html()).toContain(page.credit_limit_requests.form_reason_placeholder)
  })

  it('定期レポート: 最終配信日・宛先の例・削除の通知', async () => {
    const { wrapper } = render(ReportSchedules, locale)
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(fill(page.report_schedules.last_sent_label, 'date', '2026-12-01'))
    expect(wrapper.html()).toContain('ads@example.com, manager@example.com')
    await wrapper.findAll('div').find(d => d.element.parentElement?.className.includes('rounded-xl') && !d.text())!.trigger('click')
    await flushPromises()
    expect(notify.success).toHaveBeenCalledWith(page.report_schedules.deleted_toast)
  })

  it('定期レポート: 0件の案内', async () => {
    api.getReportSchedules.mockResolvedValue({ data: [] })
    const { wrapper } = render(ReportSchedules, locale)
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(page.report_schedules.empty)
  })

  it('料金シミュレーター: 入力欄と見積もり結果', async () => {
    const { wrapper } = render(RateSimulator, locale)
    await wrapper.find(`[data-label="${page.rate_simulator.run_button}"]`).trigger('click')
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(page.rate_simulator.min_daily_budget_label)
    expect(wrapper.html()).toContain(page.rate_simulator.comparison_title)
  })
})

it.each([
  { name: '請求書', component: Invoices, key: 'invoices', option: 'status_overdue' },
  { name: '定期レポート', component: ReportSchedules, key: 'report_schedules', option: 'frequency_monthly' },
  { name: '料金シミュレーター', component: RateSimulator, key: 'rate_simulator', option: 'pricing_model_cpm' },
] as const)('$name: 表示中に言語を切り替えると選択肢も追従する', async ({ component, key, option }) => {
  const { wrapper, i18n } = render(component, 'ja')
  await flushPromises()
  expect(wrapper.html()).toContain(rawPages('ja')[key][option])
  i18n.global.locale.value = 'en'
  await flushPromises()
  expect(wrapper.html()).toContain(rawPages('en')[key][option])
  expect(wrapper.html()).not.toContain(rawPages('ja')[key][option])
})
