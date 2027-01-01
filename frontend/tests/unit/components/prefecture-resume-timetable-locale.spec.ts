// @vitest-environment nuxt
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, type Component } from 'vue'
import { createI18n } from 'vue-i18n'
import BroadcastTemplateSelector from '~/components/announcement/BroadcastTemplateSelector.vue'
import WidgetReturnStayPlan from '~/components/dashboard/WidgetReturnStayPlan.vue'
import DisclosureTemplatePicker from '~/components/disclosure/DisclosureTemplatePicker.vue'
import StratifiedTimeline from '~/components/repair-plan/StratifiedTimeline.vue'
import FamilyTimetablePage from '~/pages/families/[teamId]/members/[userId]/personal-timetable/[ptId].vue'
import TimetableEditPage from '~/pages/me/personal-timetable/[id]/edit.vue'
import ResumeEditPage from '~/pages/my/resume/[id]/index.vue'
import ResumeListPage from '~/pages/my/resume/index.vue'
import ReflectionArchivePage from '~/pages/reflections/archive/index.vue'
import { PREFECTURES } from '~/constants/prefectures'

/**
 * CMP-260905-2214: 都道府県名・履歴書・個人時間割・振り返り・修繕計画・一斉連絡を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・値の埋め込み・単複を見る。
 */
const m = vi.hoisted(() => ({
  chart: vi.fn(), registered: [] as unknown[], ok: vi.fn(), ng: vi.fn(), confirm: vi.fn(),
  list: vi.fn(), listTemplates: vi.fn(), getWeekly: vi.fn(),
  get: vi.fn(), listPeriods: vi.fn(), listSlots: vi.fn(), listShareTargets: vi.fn(),
  getResume: vi.fn(), listResumes: vi.fn(),
  listArchiveFolders: vi.fn(), searchArchive: vi.fn(), bulkArchive: vi.fn(), templates: [] as unknown[],
}))
vi.mock('chart.js', () => {
  class Chart {
    static register(...items: unknown[]) { m.registered.push(...items) }
    data = { datasets: [] }
    constructor(_: unknown, config: unknown) { m.chart(config) }
    destroy() {}
    update() {}
  }
  return { Chart, ...Object.fromEntries(['CategoryScale', 'LinearScale', 'BarController', 'LineController', 'BarElement', 'LineElement', 'PointElement', 'Title', 'Tooltip', 'Legend'].map((k) => [k, k])) }
})
mockNuxtImport('useReturnStayPlanApi', () => () => m)
mockNuxtImport('useApi', () => () => () => Promise.resolve({ data: [] }))
mockNuxtImport('useDisclosureApi', () => () => m)
mockNuxtImport('useAnnouncementTemplates', () => () => ({ templates: { value: m.templates, __v_isRef: true }, loading: false, fetchTemplates: vi.fn() }))
mockNuxtImport('useFamilyPersonalTimetableApi', () => () => m)
mockNuxtImport('useMyPersonalTimetableApi', () => () => m)
mockNuxtImport('useResumeApi', () => () => m)
mockNuxtImport('useReflectionApi', () => () => m)
mockNuxtImport('useUndoToast', () => () => ({ showUndoToast: vi.fn() }))
mockNuxtImport('useTeamStore', () => () => ({ myTeams: [{ id: 1, name: 'T', template: 'club' }] }))
mockNuxtImport('useConfirm', () => () => ({ require: m.confirm }))
mockNuxtImport('useRoute', () => () => ({ params: { id: '1', teamId: '1', userId: '2', ptId: '3' }, query: {}, path: '/', fullPath: '/' }))
mockNuxtImport('useNotification', () => () => ({ success: m.ok, error: m.ng, warn: vi.fn(), info: vi.fn() }))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = (typeof locales)[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const FILES = ['common', 'announcement', 'return_stay_plan', 'prefecture', 'disclosure', 'repair_plan', 'timetable', 'resume_page', 'reflection']
const messages = Object.fromEntries(
  locales.map((l) => [l, Object.assign({}, ...FILES.map((f) => read(l, f)))]),
) as Record<Locale, Tree>

/** 辞書の原文を引き、単数・複数を選んで {名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, path: string, values: Record<string, string | number> = {}, count?: number): string {
  const found = path.split('.').reduce<string | Tree | undefined>(
    (node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  const forms = found.split(' | ')
  return Object.entries(values).reduce((s, [k, v]) => s.replaceAll(`{${k}}`, String(v)), forms[count === 1 ? 0 : forms.length - 1]!)
}

const passthrough = (name: string) =>
  defineComponent({
    name,
    inheritAttrs: false,
    setup: (_, { attrs, slots }) => () =>
      h('div', {
        ...Object.fromEntries(['label', 'header', 'title', 'modelValue'].filter((k) => typeof attrs[k] === 'string').map((k) => [`data-${k.toLowerCase()}`, attrs[k]])),
        'data-options': Array.isArray(attrs.options) ? attrs.options.map((o: { label?: string }) => o.label).join('/') : undefined,
        'data-testid': attrs['data-testid'],
        'aria-label': attrs['aria-label'],
        'data-stub': name,
        onClick: attrs.onClick,
      }, Object.values(slots).map((slot) => slot?.({}))),
  })
const NAMES = [
  'Button', 'Dialog', 'InputText', 'InputNumber', 'Textarea', 'Select', 'Dropdown', 'Checkbox', 'RadioButton', 'DatePicker', 'Message', 'Card', 'Tag',
  'SectionCard', 'PageHeader', 'PageLoading', 'LoadingBounce', 'DashboardWidgetCard', 'NuxtLink', 'Skeleton', 'Paginator', 'ConfirmDialog', 'ProgressSpinner',
]

async function render(component: Component, locale: Locale, props: Record<string, unknown> = {}) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(component, {
    props,
    global: { plugins: [i18n], directives: { tooltip: {} }, stubs: Object.fromEntries(NAMES.map((n) => [n, passthrough(n)])) },
  })
  await flushPromises()
  assertClean(wrapper, locale)
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']
/** 未解決のキーが残らず、日本語以外では仮名（中国語以外は漢字も）が出ないこと。 */
function assertClean(wrapper: Wrapper, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:announcement|returnStayPlan|prefecture|disclosure|repair_plan|personalTimetable|resumePage|reflection|common|button)\.[a-zA-Z_0-9]+/)
  if (locale !== 'ja') expect(html).not.toMatch(locale === 'zh' ? /[ぁ-んァ-ヶ]/ : /[ぁ-んァ-ヶ一-龠]/)
}
const labels = (w: Wrapper) => w.findAll('[data-stub="Button"][data-label]').map((e) => e.attributes('data-label'))
const CODES = Array.from({ length: 47 }, (_, i) => String(i + 1).padStart(2, '0'))

beforeEach(() => {
  vi.clearAllMocks()
  m.list.mockResolvedValue({ data: [{
    id: 'p', planType: 'STAYING', isPublished: true, location: { countryCode: 'JP', prefectureCode: '13', regionName: null },
    timezone: 'Asia/Tokyo', startDate: '2099-01-01', endDate: '2099-01-02', teamIds: [], version: 1,
  }] })
  m.listTemplates.mockResolvedValue([])
  m.templates = [{ id: 1, name: 'A', isDefault: true }, { id: 2, name: 'B', isDefault: false }]
  m.getWeekly.mockResolvedValue({
    personal_timetable_name: 'P', week_start: '2026-01-05', week_end: '2026-01-11', week_pattern_enabled: true, current_week_pattern: 'A', periods: [{ id: 1, period_number: 1, label: 'P1', start_time: '09:00', end_time: '10:00' }],
    days: { MON: { slots: [{ id: 1, period_number: 1, subject_name: 'S', credits: 1 }, { id: 2, period_number: 1, subject_name: 'S', credits: 2 }, { id: 3, period_number: 1, subject_name: 'N', credits: 1.5 }, { id: 4, period_number: 1, subject_name: 'N', credits: null }] } },
  })
  m.get.mockResolvedValue({ id: 1, status: 'DRAFT', visibility: 'PRIVATE' })
  m.listPeriods.mockResolvedValue([])
  m.listSlots.mockResolvedValue([])
  m.listShareTargets.mockResolvedValue([])
  m.listResumes.mockResolvedValue({ data: [] })
  m.getResume.mockResolvedValue({ data: { id: '1', title: 'T', eraFormat: 'WESTERN', photoUrl: 'p.png', educations: [], careers: [], qualifications: [], skills: [], version: 1 } })
  m.listArchiveFolders.mockResolvedValue({ data: [{ academicYear: 2026, termLabel: 'T', subjectName: 'S', themeCount: 2 }] })
})

const archived = (total: number) => m.searchArchive.mockResolvedValue({ data: { content: [{ id: '1', title: 'A', sourceType: 'SUBJECT' }], totalElements: total, totalPages: 1 } })

describe.each(locales)('都道府県・履歴書・時間割などの部品（%s）', (locale) => {
  it('帰省・滞在予定: 47都道府県の選択肢と、一覧の県名が表示言語で出る', async () => {
    const { wrapper, i18n } = await render(WidgetReturnStayPlan, locale)
    await wrapper.find('[data-testid="return-stay-plan-add"]').trigger('click')
    const options = () => wrapper.findAll('#return-stay-prefecture option').slice(1).map((o) => [o.attributes('value'), o.text()])
    expect(options()).toEqual(CODES.map((c) => [c, text(locale, `prefecture.${c}`)]))
    expect(wrapper.find('li').text()).toContain(text(locale, 'prefecture.13'))
    // 言語を切り替えると選択肢も変わる
    const other: Locale = locale === 'ko' ? 'ja' : 'ko'
    ;(i18n.global.locale as unknown as { value: string }).value = other
    await flushPromises()
    expect(options()[12]).toEqual(['13', text(other, 'prefecture.13')])
  })

  it('重説書の様式選択: 県名にコードを添えた選択肢が出る', async () => {
    const { wrapper } = await render(DisclosureTemplatePicker, locale, { organizationId: 1, visible: true })
    expect(wrapper.find('[data-stub="Dropdown"]').attributes('data-options')).toBe(
      [text(locale, 'disclosure.templatePicker.allPrefectures'), ...['13', '27', '14', '23', '11', '12', '28', '40'].map((c) => `${text(locale, `prefecture.${c}`)} (${c})`)].join('/'))
  })

  it('一斉連絡: 既定のテンプレートだけに「デフォルト」が付く', async () => {
    const { wrapper } = await render(BroadcastTemplateSelector, locale, { scopeType: 'TEAM', scopeId: '1', modelValue: null })
    expect(wrapper.find('[data-stub="Select"]').attributes('data-options')).toBe(`${text(locale, 'announcement.template_default_name', { name: 'A' })}/B`)
  })

  it('修繕計画の時間軸: 切り替え欄の見出し・準備中・縦軸の単位', async () => {
    const { wrapper } = await render(StratifiedTimeline, locale, {
      data: { labels: [2026], categories: [], amountByYearAndCategory: {}, cpiTrendByYear: {}, chairpersonByYear: {} },
    })
    expect(wrapper.text()).toContain(text(locale, 'repair_plan.timeline.layer_toggle_label'))
    expect(wrapper.find('label[for="layer-minutes"]').text()).toContain(text(locale, 'repair_plan.timeline.coming_soon'))
    const config = m.chart.mock.calls[0]![0] as { options: { scales: { y: { title: { text: string } } } } }
    expect(config.options.scales.y.title.text).toBe(text(locale, 'repair_plan.timeline.amount_axis'))
  })

  it('振り返りのアーカイブ: 件数と、一括アーカイブの完了通知（単数・複数）', async () => {
    for (const n of [1, 3]) {
      m.ok.mockClear()
      archived(n)
      m.listArchiveFolders.mockResolvedValue({ data: [{ academicYear: 2026, termLabel: 'T', subjectName: 'S', themeCount: n }] })
      m.bulkArchive.mockResolvedValue({ data: { archivedCount: n } })
      const { wrapper } = await render(ReflectionArchivePage, locale)
      expect(wrapper.text()).toContain(text(locale, 'reflection.archive.search.total', { count: n }, n))
      expect(wrapper.text()).toContain(text(locale, 'reflection.archive.folder.theme_count', { n }, n))
      await wrapper.find(`.group [aria-label="${text(locale, 'reflection.archive.bulk_archive_button')}"]`).trigger('click')
      await m.confirm.mock.lastCall![0].accept()
      expect(m.ok).toHaveBeenCalledWith(text(locale, 'reflection.archive.bulk_archive_done', { count: n }, n))
    }
  })

  it('履歴書の一覧: タイトルに「省略可」が付く', async () => {
    const { wrapper } = await render(ResumeListPage, locale)
    expect(wrapper.find('[data-stub="Dialog"] label').text()).toBe(`${text(locale, 'common.resume.versionTitle')} ${text(locale, 'resumePage.optional')}`)
  })

  it('履歴書の編集: 出力ボタン・見出し・写真の代替文', async () => {
    const { wrapper } = await render(ResumeEditPage, locale)
    const label = (action: string, type: string) =>
      text(locale, 'resumePage.label_with_type', { label: text(locale, `common.resume.${action}`), type: text(locale, `common.resume.${type}`) })
    const out = ['downloadPdf', 'downloadExcel'].flatMap((a) => ['rirekisho', 'shokumukeirekisho'].map((t) => label(a, t)))
    const all = labels(wrapper)
    expect(all.filter((l) => l && [...out, label('previewPdf', 'rirekisho'), label('previewPdf', 'shokumukeirekisho')].includes(l)))
      .toEqual([label('previewPdf', 'rirekisho'), label('previewPdf', 'shokumukeirekisho'), ...out, ...out])
    expect(wrapper.findAll('h2').map((e) => e.text())).toContain(text(locale, 'resumePage.profile_title'))
    expect(wrapper.find('img').attributes('alt')).toBe(text(locale, 'common.resume.photoUpload'))
  })

  it('個人時間割の編集: 追加した時限の名前が表示言語で入る', async () => {
    const { wrapper } = await render(TimetableEditPage, locale)
    await wrapper.find(`[data-stub="Card"] [data-stub="Button"][data-label="${text(locale, 'personalTimetable.edit_btn_add_slot')}"]`).trigger('click')
    expect(wrapper.findAll('[data-stub="InputText"]').map((e) => e.attributes('data-modelvalue'))).toContain(text(locale, 'personalTimetable.periods_default_label', { n: 1 }))
  })

  it('家族の時間割: 単位数（単数・複数・小数）と週パターン', async () => {
    const { wrapper } = await render(FamilyTimetablePage, locale)
    const shown = [['1', 1], ['2', 2], [new Intl.NumberFormat(locale).format(1.5), 1.5]] as const
    for (const [count, n] of shown) expect(wrapper.text()).toContain(text(locale, 'personalTimetable.familyView.weekly_credits', { count }, n))
    expect(wrapper.text()).toContain(`/ ${text(locale, 'personalTimetable.edit_week_pattern_a')}`)
  })
})

// 登録が漏れると chart.js が「"line" is not a registered controller」で落ち、グラフが出ない
it('修繕計画の時間軸: 棒と折れ線の描画に要る部品を登録する', () => {
  expect(m.registered).toEqual(expect.arrayContaining(['BarController', 'LineController']))
})

describe('日本語の文言は変えない', () => {
  it.each([
    ['prefecture.13', '東京都'],
    ['prefecture.47', '沖縄県'],
    ['announcement.template_default_name', '{name}（デフォルト）'],
    ['repair_plan.timeline.layer_toggle_label', '修繕費表示:'],
    ['repair_plan.timeline.amount_axis', '修繕費（円）'],
    ['repair_plan.timeline.coming_soon', '（準備中）'],
    ['reflection.archive.bulk_archive_done', 'このフォルダを一括アーカイブ ✓ ({count}件)'],
    ['reflection.archive.search.total', '{count} 件'],
    ['resumePage.label_with_type', '{label}（{type}）'],
    ['resumePage.optional', '（省略可）'],
    ['resumePage.profile_title', '氏名・生年月日・性別'],
    ['personalTimetable.periods_default_label', '{n}限'],
    ['personalTimetable.familyView.weekly_credits', '{count} 単位'],
  ])('%s = %s', (key, value) => {
    expect(text('ja', key)).toBe(value)
  })

  it('県名は6言語とも47件そろい、コードと県の対応が正しい', () => {
    expect(CODES.map((c) => text('ja', `prefecture.${c}`))).toEqual([...PREFECTURES])
    // 訳ごとの取り違えを捕まえる目印（隣り合う県・紛らわしい県）
    const marks: Record<string, string[]> = {
      en: ['Akita', 'Yamagata', 'Tokyo', 'Shiga', 'Tokushima', 'Saga', 'Okinawa'],
      zh: ['秋田县', '山形县', '东京都', '滋贺县', '德岛县', '佐贺县', '冲绳县'],
      ko: ['아키타현', '야마가타현', '도쿄도', '시가현', '도쿠시마현', '사가현', '오키나와현'],
      es: ['Akita', 'Yamagata', 'Tokio', 'Shiga', 'Tokushima', 'Saga', 'Okinawa'],
      de: ['Akita', 'Yamagata', 'Tokio', 'Shiga', 'Tokushima', 'Saga', 'Okinawa'],
    }
    for (const [locale, names] of Object.entries(marks)) {
      expect(['05', '06', '13', '25', '36', '41', '47'].map((c) => text(locale as Locale, `prefecture.${c}`))).toEqual(names)
      const all = CODES.map((c) => text(locale as Locale, `prefecture.${c}`))
      expect(Object.keys(messages[locale as Locale].prefecture as Tree).sort()).toEqual(CODES)
      expect(new Set(all).size).toBe(47)
    }
  })

  it.each(locales)('新しい辞書を %s に登録している（漏れるとキー名が画面に出る）', (locale) => {
    const config = readFileSync(resolve(process.cwd(), 'nuxt.config.ts'), 'utf8')
    for (const name of ['prefecture', 'resume_page']) expect(config).toContain(`'${locale}/${name}.json'`)
  })
})
