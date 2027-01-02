// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import type { Slot } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import { createPinia } from 'pinia'
import dayjs from 'dayjs'
import timezone from 'dayjs/plugin/timezone'
import utc from 'dayjs/plugin/utc'
import Dashboard from '~/pages/organizations/[slug]/residence-status/dashboard.vue'
import CommitteeManagement from '~/pages/organizations/[slug]/residence-status/committee-management.vue'
import VisitForm from '~/pages/organizations/[slug]/residence-status/monitoring-visit-form.vue'
import VisitsReview from '~/pages/organizations/[slug]/residence-status/monitoring-visits-review.vue'
import ja from '~/locales/ja/residence_status.json'
import en from '~/locales/en/residence_status.json'
import zh from '~/locales/zh/residence_status.json'
import ko from '~/locales/ko/residence_status.json'
import es from '~/locales/es/residence_status.json'
import de from '~/locales/de/residence_status.json'
import commonJa from '~/locales/ja/common.json'
import commonEn from '~/locales/en/common.json'
import commonZh from '~/locales/zh/common.json'
import commonKo from '~/locales/ko/common.json'
import commonEs from '~/locales/es/common.json'
import commonDe from '~/locales/de/common.json'

dayjs.extend(utc)
dayjs.extend(timezone)

/**
 * CMP-260905-2214: 居住実態4画面の文言を、本番の辞書（6言語）で実際に描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・状態やコードの訳・
 * 値の埋め込み・表示中の言語切替を見る。
 */
const api = vi.hoisted(() => ({
  getDashboard: vi.fn(),
  listReviews: vi.fn(),
  listVisitsByCommittee: vi.fn(),
  createVisit: vi.fn(),
  getUnits: vi.fn(),
  getResidents: vi.fn(),
  listCommittees: vi.fn(),
  success: vi.fn(),
  access: { canManage: true },
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' }, query: {} }))
mockNuxtImport('useActivitySnapshotApi', () => () => ({ getDashboard: api.getDashboard }))
mockNuxtImport('useAnnualReviewApi', () => () => ({ listReviews: api.listReviews, createReview: vi.fn(), closeReview: vi.fn() }))
mockNuxtImport('useMonitoringVisitApi', () => () => ({ listVisitsByCommittee: api.listVisitsByCommittee, listVisitsByResident: vi.fn(), createVisit: api.createVisit }))
mockNuxtImport('useResidentApi', () => () => ({ getUnits: api.getUnits, getResidents: api.getResidents }))
mockNuxtImport('useCommitteeApi', () => () => ({ listCommittees: api.listCommittees }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: api.success }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: vi.fn(), markDenied: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => {
  const roleResolved = ref(false)
  return {
    roleName: ref(api.access.canManage ? 'ADMIN' : 'MEMBER'),
    roleResolved,
    roleLoadFailed: ref(false),
    loading: ref(false),
    canManageScope: ref(api.access.canManage),
    loadPermissions: async () => {
      roleResolved.value = true
      return { ok: true }
    },
  }
})
mockNuxtImport('navigateTo', () => vi.fn())
mockNuxtImport('useOrgWideSafetyCheckApi', () => () => ({ triggerSafetyCheck: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))

const messages = {
  ja: { ...commonJa, ...ja }, en: { ...commonEn, ...en }, zh: { ...commonZh, ...zh },
  ko: { ...commonKo, ...ko }, es: { ...commonEs, ...es }, de: { ...commonDe, ...de },
}
type Locale = keyof typeof messages
const locales = Object.keys(messages) as Locale[]
// import した辞書はビルド時にコンパイル済みの形になるため、期待値は JSON の原文から取る。
const raw = (locale: Locale) => (JSON.parse(
  readFileSync(resolve(process.cwd(), `app/locales/${locale}/residence_status.json`), 'utf8'),
) as { residence_status: typeof ja['residence_status'] }).residence_status

// 渡された文言（label・header・placeholder・value）を属性として、本文をスロットとして DOM に出す代用品。
const passthrough = defineComponent({
  inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => {
    const texts = ['label', 'header', 'placeholder', 'value'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])
    return h('div', { ...Object.fromEntries(texts), onClick: attrs.onClick }, [slots.default?.(), slots.footer?.()])
  },
})
// 列ごとに見出しと全行の #body を描く表（0件なら #empty）
const table = defineComponent({
  inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => {
    const rows = attrs.value as unknown[]
    const columns = (slots.default?.() ?? []).filter(v => v.props?.header)
    return h('div', [
      ...columns.map(c => h('div', [String(c.props!.header), ...rows.map(data => (c.children as { body?: Slot } | null)?.body?.({ data }))])),
      rows.length ? null : slots.empty?.(),
    ])
  },
})

// 選択肢の表示名をすべて出し、クリックで先頭を選ぶ一覧
const select = defineComponent({
  props: { options: { type: Array as () => { label: string, value: number }[], default: () => [] }, placeholder: { type: String, default: '' } },
  emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('div', { onClick: () => emit('update:modelValue', props.options[0]?.value) }, [props.placeholder, ...props.options.map(o => o.label)]),
})

function render(component: Parameters<typeof mount>[0], locale: Locale) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages })
  const stubs = Object.fromEntries(
    ['Button', 'Tag', 'TabView', 'TabPanel', 'Dialog', 'Textarea', 'DatePicker', 'RadioButton', 'Message', 'LoadingBounce', 'DashboardErrorState'].map(n => [n, passthrough]),
  )
  // 入力値で検索できるよう、InputText だけは本物の input にする。
  const InputText = defineComponent({
    props: { modelValue: { type: String, default: '' } },
    emits: ['update:modelValue'],
    setup: (props, { emit }) => () => h('input', { value: props.modelValue, onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).value) }),
  })
  const wrapper = mount(component, { global: { plugins: [i18n, createPinia()], stubs: { ...stubs, InputText, Select: select, DataTable: table } } })
  return { wrapper, i18n }
}

/** 未解決のキーが残らず、日本語以外では仮名が出ないこと。 */
function expectTranslated(source: string, locale: Locale) {
  const html = source.replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/residence_status\.|(button|label|common)\.[a-zA-Z]+/)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
}

const contactResults = ['MET', 'NO_RESPONSE', 'MAILBOX_ABNORMAL', 'METER_ABNORMAL', 'NEIGHBOR_INFO', 'REFUSED', 'OTHER'] as const
// 末尾に辞書に無いコードを足し、生の値がそのまま出る（キー名が出ない）ことも見る
const visits = [...contactResults, 'UNKNOWN_CODE'].map((contactResult, id) => ({
  id, contactResult, visitedAt: '2026-12-01T00:00:00Z', considerationMemo: null, nextVisitRecommendedAt: null, committeeId: 1, residentRegistryId: 1,
}))

beforeEach(() => {
  vi.resetAllMocks()
  api.access.canManage = true
  api.getDashboard.mockResolvedValue({ data: {
    highRiskCount: 1, midRiskCount: 2, lowRiskCount: 3, unresponsiveCount: 4, totalResidents: 10, openAnnualReviewCount: 1, generatedAt: '2026-12-01T00:00:00Z',
  } })
  api.listReviews.mockResolvedValue({ data: [
    { id: 'a', reviewYear: 2026, deadlineAt: '2026-12-31T23:59:59+09:00', responseCount: 0, closedAt: null },
    { id: 'b', reviewYear: 2025, deadlineAt: '2025-12-31T23:59:59+09:00', responseCount: 5, closedAt: '2026-01-01T00:00:00Z' },
  ] })
  api.listVisitsByCommittee.mockResolvedValue({ data: visits })
  const meta = { page: 0, size: 100, total: 1, totalPages: 1 }
  api.getUnits.mockResolvedValue({ data: [{ id: 201, unitNumber: '101' }], meta })
  api.getResidents.mockResolvedValue({ data: [{ id: 1001, lastName: 'Yamada', firstName: 'Taro', moveOutDate: '2026-01-31' }] })
  api.listCommittees.mockResolvedValue({ data: [{ id: 5, name: 'Committee A', viewLevel: 'LIMITED' }], meta })
})

async function search(wrapper: ReturnType<typeof render>['wrapper'], label: string, nth = 0) {
  await wrapper.findAll('input')[nth]!.setValue('1')
  await wrapper.find(`[data-label="${label}"]`).trigger('click')
  await flushPromises()
}
const searchLabel: Record<Locale, string> = { ja: '検索', en: 'Search', zh: '搜索', ko: '검색', es: 'Buscar', de: 'Suchen' }

describe.each(locales)('居住実態の画面（%s）', (locale) => {
  const text = raw(locale)

  it('ダッシュボード: 集計・年次更新の状態・接触結果', async () => {
    const { wrapper } = render(Dashboard, locale)
    await flushPromises()
    // 委員会ID の入力は、年次更新ダイアログの2つの入力の次
    await search(wrapper, searchLabel[locale], 2)
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(text.dashboard.unresponsive)
    // 表の行順（受付中 → クローズ）で、状態と訳の取り違えを見る
    const values = wrapper.findAll('[data-value]:not([data-header])').map(v => v.attributes('data-value'))
    expect(values.slice(0, 2)).toEqual([text.annual_review.status_open, text.annual_review.status_closed])
    expect(wrapper.find(`[data-label="${text.annual_review.close}"]`).exists()).toBe(true)
    expect(values.slice(2)).toEqual([...contactResults.map(code => text.contact_results[code]), 'UNKNOWN_CODE'])
  })

  it('ダッシュボード: 取得できないときと0件', async () => {
    api.getDashboard.mockResolvedValue({ data: null })
    api.listReviews.mockResolvedValue({ data: [] })
    const { wrapper } = render(Dashboard, locale)
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(text.visits.empty)
    expect(wrapper.text().split(text.common.no_data).length).toBeGreaterThan(2)
  })

  it('見守り委員会管理: 集計とスコアカード', async () => {
    const { wrapper } = render(CommitteeManagement, locale)
    await flushPromises()
    expectTranslated(wrapper.html(), locale)
    for (const risk of [text.risk.high, text.risk.mid, text.risk.low]) expect(wrapper.text()).toContain(risk)
    expect(wrapper.text()).toMatch(new RegExp(`${text.score_card.last_seen.replace('{date}', '\\S*2026\\S*')}`))
    expect(wrapper.text()).toContain(text.committee.sample_name_1)
  })

  it('訪問記録の登録: 接触結果・一覧の選択・登録の成功と失敗', async () => {
    const form = text.visit_form
    const { wrapper } = render(VisitForm, locale)
    await flushPromises()
    for (const code of contactResults) expect(wrapper.text()).toContain(text.contact_results[code])
    expect(wrapper.html()).toContain(form.memo_placeholder)
    for (const key of ['unit', 'resident', 'committee', 'unit_placeholder', 'resident_placeholder_no_unit', 'committee_placeholder'] as const) {
      expect(wrapper.text()).toContain(form[key])
    }
    for (const name of ['unit', 'resident', 'committee']) {
      await wrapper.get(`[data-testid="visit-${name}-select"]`).trigger('click')
      await flushPromises()
    }
    expect(wrapper.text()).toContain(form.resident_placeholder)
    expect(wrapper.text()).toContain(form.resident_moved_out.replace('{name}', 'Yamada Taro'))
    expectTranslated(wrapper.html(), locale)

    const submit = async () => {
      await wrapper.get(`[data-label="${form.submit}"]`).trigger('click')
      await flushPromises()
    }
    for (const [status, code, message] of [
      [400, 'COMMON_001', form.error_invalid],
      [403, 'COMMON_002', form.error_forbidden],
      [404, 'RESIDENCE_STATUS_018', form.error_resident_not_found],
      [404, 'RESIDENCE_STATUS_016', form.error_committee_not_found],
      [409, 'RESIDENCE_STATUS_011', form.error_consent_revoked],
      [409, 'RESIDENCE_STATUS_019', form.error_duplicate],
      [500, 'COMMON_999', form.error_failed],
    ] as const) {
      expect(wrapper.text()).not.toContain(message)
      api.createVisit.mockRejectedValueOnce({ status, data: { error: { code } } })
      await submit()
      expect(wrapper.text()).toContain(message)
    }
    api.createVisit.mockResolvedValueOnce({ data: {} })
    await submit()
    expect(api.success).toHaveBeenCalledExactlyOnceWith(form.submitted)
  })

  it('訪問記録の登録: 登録の権限が無い', async () => {
    api.access.canManage = false
    const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages })
    const wrapper = mount(VisitForm, { global: { plugins: [i18n, createPinia()], stubs: { Button: passthrough } } })
    await flushPromises()
    expect(wrapper.text()).toContain(text.visit_form.error_forbidden)
    expect(api.getUnits).not.toHaveBeenCalled()
    expectTranslated(wrapper.html(), locale)
  })

  it('訪問記録の登録: 住戸・居住者・委員会が0件', async () => {
    const empty = { data: [], meta: { page: 0, size: 100, total: 0, totalPages: 0 } }
    api.getResidents.mockResolvedValue({ data: [] })
    api.listCommittees.mockResolvedValue(empty)
    const { wrapper } = render(VisitForm, locale)
    await flushPromises()
    await wrapper.get('[data-testid="visit-unit-select"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain(text.visit_form.resident_empty)
    expect(wrapper.text()).toContain(text.visit_form.committee_empty)
    api.getUnits.mockResolvedValue(empty)
    const none = render(VisitForm, locale).wrapper
    await flushPromises()
    expect(none.text()).toContain(text.visit_form.unit_empty)
    expectTranslated(wrapper.html() + none.html(), locale)
  })

  it('訪問履歴レビュー: 検索前・検索結果・0件', async () => {
    const { wrapper } = render(VisitsReview, locale)
    expect(wrapper.text()).toContain(text.visits_review.prompt)
    await search(wrapper, searchLabel[locale])
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.findAll('[data-value]:not([data-header])').map(v => v.attributes('data-value'))).toEqual([...contactResults.map(code => text.contact_results[code]), 'UNKNOWN_CODE'])
    api.listVisitsByCommittee.mockResolvedValue({ data: [] })
    await search(wrapper, searchLabel[locale])
    expect(wrapper.text()).toContain(text.visits_review.no_match)
    await wrapper.find(`[data-label="${text.visits_review.mode_resident}"]`).trigger('click')
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(text.common.resident_registry_id)
  })
})

it('訪問記録の登録: 表示中に言語を切り替えると選択肢も追従する', async () => {
  const { wrapper, i18n } = render(VisitForm, 'ja')
  await flushPromises()
  expect(wrapper.text()).toContain('対面確認')
  i18n.global.locale.value = 'en'
  await flushPromises()
  expect(wrapper.text()).toContain('Met in person')
  expect(wrapper.text()).not.toContain('対面確認')
})
