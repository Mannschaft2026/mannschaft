// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { defineComponent, h, ref, Suspense, type Component } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import dayjs from 'dayjs'
import timezone from 'dayjs/plugin/timezone'
import utc from 'dayjs/plugin/utc'
import { createI18n } from 'vue-i18n'
import OrgAnnualPlan from '~/pages/organizations/[slug]/annual-plan.vue'
import TeamAnnualPlan from '~/pages/teams/[slug]/annual-plan.vue'
import OrgBudget from '~/pages/organizations/[slug]/budget.vue'
import OrgChat from '~/pages/organizations/[slug]/chat.vue'
import OrgFiles from '~/pages/organizations/[slug]/files.vue'
import OrgTimeline from '~/pages/organizations/[slug]/timeline.vue'
import TeamTimeline from '~/pages/teams/[slug]/timeline.vue'
import TeamTimetable from '~/pages/teams/[slug]/timetable.vue'
import OrgTeamSearch from '~/pages/organizations/[slug]/teams/search.vue'
import Statistics from '~/pages/teams/[slug]/school-attendance/statistics.vue'
import { annualPlanShiftNote } from '~/utils/annualPlanShiftNote'
import MonthlyAttendanceStatsChart from '~/components/school/MonthlyAttendanceStatsChart.vue'

/**
 * CMP-260905-2214: チームと組織の小さな画面を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・欄の並び・値の埋め込みを見る。
 */
dayjs.extend(utc)
dayjs.extend(timezone)

const api = vi.hoisted(() => new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
  get: (target, name: string) => (target[name] ??= vi.fn()),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), showError: vi.fn() }))
const pick = vi.hoisted(() => (names: string[]) => Object.fromEntries(names.map(n => [n, (...a: unknown[]) => api[n]!(...a)])))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useRouter', () => () => ({ push: vi.fn(), replace: vi.fn() }))
mockNuxtImport('useChatApi', () => () => pick(['getChannel']))
mockNuxtImport('useHead', () => () => undefined)
mockNuxtImport('useAsyncData', () => async (_key: string, fn: () => Promise<unknown>) => ({ data: ref(await fn()), pending: ref(false) }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdmin: ref(true), isAdminOrDeputy: ref(true), can: () => true, loadPermissions: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useAuthStore', () => () => ({ isAuthenticated: true }))
mockNuxtImport('useScopeStore', () => () => ({ current: { type: 'organization', id: '1' } }))
mockNuxtImport('useOrganizationStore', () => () => ({ myOrganizations: [] }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => unknown) => { void fn() } }))
mockNuxtImport('useOrgShellContext', () => () => ({ org: ref({ id: 's', numericId: 1 }) }))
mockNuxtImport('useTeamShellContext', () => () => ({ team: ref({ numericId: 1, slug: 's' }) }))
mockNuxtImport('useTimelineScopeCapabilities', () => () => ({ canPost: ref(true), canModerate: ref(true), canInteract: ref(true), reload: vi.fn() }))
mockNuxtImport('useAnnualPlanApi', () => () => pick(['getAnnualView', 'getCopyPreview', 'executeCopy']))
mockNuxtImport('useBudgetApi', () => () => pick(['getSummary', 'getFiscalYears']))
mockNuxtImport('useTimetableApi', () => () => pick(['list', 'getWeekly', 'listChanges', 'listTerms']))
mockNuxtImport('useTeamApi', () => () => pick(['searchWithinOrg', 'searchTeamsWithinOrg', 'searchTeams']))
mockNuxtImport('useOrganizationApi', () => () => pick(['getOrganization']))
mockNuxtImport('useMatchingApi', () => () => pick(['getPrefectures', 'getCities']))
mockNuxtImport('useAttendancePermissions', () => () => ({ loadFailed: ref(false), ready: ref(true), forbidden: ref(false), canView: ref(true), loadPermissions: vi.fn() }))
mockNuxtImport('useAttendanceStatistics', () => () => ({
  monthlyStats: ref(null),
  termStats: ref({ totalSchoolDays: 1, presentCount: 1, absentCount: 0, lateCount: 0, earlyLeaveCount: 0, attendanceRate: 100, subjectBreakdown: [{ subjectName: 'X1', presentPeriods: 8, totalPeriods: 10, attendanceRate: 80 }] }),
  loadingMonthly: ref(false), loadingTerm: ref(false), exporting: ref(false),
  loadMonthlyStatistics: vi.fn(), loadTermStatistics: vi.fn(), downloadCsv: vi.fn(),
}))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
const FILES = ['common', 'scope_pages', 'org_sidebar', 'file_sharing', 'timetable', 'school']
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, Object.assign({}, ...FILES.map(f => read(l, f)))])) as Record<Locale, Tree>

/** 辞書の原文を引き、{名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, path: string, values: Record<string, string | number> = {}): string {
  const found = path.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  return Object.entries(values).reduce((s, [name, value]) => s.replaceAll(`{${name}}`, String(value)), found)
}

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'title', 'message', 'value'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])),
    'data-stub': name,
    'onClick': attrs.onClick,
  }, [slots.default?.(), slots.footer?.()]),
})
const NAMES = ['PageHeader', 'Button', 'Badge', 'Dialog', 'Select', 'InputText', 'InputIcon', 'IconField', 'Paginator', 'Skeleton', 'PageLoading', 'LoadingBounce', 'SectionCard', 'BackButton', 'Tabs', 'TabList', 'Tab', 'TabPanels', 'TabPanel',
  'DashboardEmptyState', 'DashboardErrorState', 'ScopeDeniedEntry', 'SchoolAttendanceForbidden', 'ChatChannelList', 'ChatMessagePanel', 'ChatCreateDialog', 'FileBrowser', 'TimelinePostForm', 'TimelineFeed', 'TeamSearchCard',
  'TimetableWeeklyView', 'TimetableList', 'TimetableChangeList', 'TimetableTermManager', 'TimetableCreateDialog', 'TimetableChangeDialog', 'Chart']

async function render(component: Component, locale: Locale, props: Record<string, unknown> = {}) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(defineComponent({ setup: () => () => h(Suspense, null, { default: () => h(component, props) }) }), {
    global: { plugins: [i18n], stubs: Object.fromEntries(NAMES.map(n => [n, passthrough(n)])) },
  })
  await flushPromises()
  assertClean(wrapper, locale)
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']
/** 未解決のキーが残らず、日本語以外では仮名（中国語以外は漢字も）が出ないこと。 */
function assertClean(wrapper: ReturnType<typeof mount>, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:scope_pages|annual_plan|budget_accounting|orgSidebar|teamChat|file_sharing|timetable|school|organizationTeamSearch|common|button)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(locale === 'zh' ? /[ぁ-んァ-ヶ]/ : /[ぁ-んァ-ヶ一-龠]/)
}
const attr = (w: Wrapper, name: string) => w.findAll(`[data-${name}]`).map(e => e.attributes(`data-${name}`))
const squash = (s: string) => s.replace(/\s+/g, ' ').trim()
const button = async (w: Wrapper, label: string, index = 0) => {
  await w.findAll(`[data-stub="Button"][data-label="${label}"]`)[index]!.trigger('click')
  await flushPromises()
}

const previewItem = (over: Record<string, unknown> = {}) => ({
  sourceScheduleId: 1, title: 'A', sourceStartAt: '2025-05-12T00:00:00+09:00', sourceEndAt: null, suggestedStartAt: '2026-05-11T00:00:00+09:00', suggestedEndAt: null,
  dateShiftNote: '第2月曜日', eventCategory: null, allDay: false, conflict: null, ...over,
})

beforeEach(() => {
  vi.clearAllMocks()
  api.getAnnualView!.mockResolvedValue({ months: [{ month: '2026-05', events: [{ id: 1, title: 'A', startAt: '2026-05-11T09:00:00', endAt: null, eventCategory: null, sourceScheduleId: 9 }] }], categories: [] })
  api.getCopyPreview!.mockResolvedValue({
    dateShiftMode: 'SAME_WEEKDAY',
    items: [
      previewItem(),
      previewItem({ sourceScheduleId: 2, title: 'B', sourceStartAt: '2025-06-30T09:00:00', suggestedStartAt: '2026-06-29T09:00:00', dateShiftNote: '第5月曜日', conflict: { type: 'X', existingScheduleId: 3, existingTitle: 'Old' } }),
      previewItem({ sourceScheduleId: 3, title: 'C', sourceStartAt: '2025-03-31T09:00:00', suggestedStartAt: '2026-03-30T09:00:00', dateShiftNote: '第5月曜日' }),
      previewItem({ sourceScheduleId: 4, title: 'D', sourceStartAt: '2025-12-29T09:00:00', suggestedStartAt: '2026-12-28T09:00:00', dateShiftNote: '第5月曜日（最終月曜日にフォールバック）' }),
      // 東京以外の利用者には、日付が1日ずれた日時が届く（東京では 2025-04-08 → 2026-04-14 の第2火曜日）。
      previewItem({ sourceScheduleId: 5, title: 'E', sourceStartAt: '2025-04-07T11:00:00-04:00', suggestedStartAt: '2026-04-13T11:00:00-04:00', dateShiftNote: '第2火曜日' }),
    ],
  })
  api.getFiscalYears!.mockResolvedValue({ data: [{ id: 1 }] })
  api.getSummary!.mockResolvedValue({ data: { totalIncome: 1000, totalExpense: 200, balance: 800 } })
  api.list!.mockResolvedValue([])
  api.getOrganization!.mockResolvedValue({ data: { id: 's', numericId: 7, basicInfo: { name: 'Club' } } })
  api.getPrefectures!.mockResolvedValue({ data: [] })
})

describe.each(locales)('チームと組織の小さな画面（%s）', (locale) => {
  const mon = { ja: '月', en: 'Mon', zh: '周一', ko: '월', es: 'lun', de: 'Mo' }[locale]
  const tue = { ja: '火', en: 'Tue', zh: '周二', ko: '화', es: 'mar', de: 'Di' }[locale]

  it.each([['組織', OrgAnnualPlan], ['チーム', TeamAnnualPlan]] as const)('%sの年間計画: コピー済みの札と、コピー前の注記・重複が表示言語で出る', async (_, page) => {
    const { wrapper } = await render(page, locale)
    expect(attr(wrapper, 'value')).toEqual([text(locale, 'scope_pages.annual_plan.copied_badge')])
    await button(wrapper, text(locale, 'annual_plan.copy_preview'))
    assertClean(wrapper, locale)
    const nth = (n: number, weekday = mon) => text(locale, `scope_pages.annual_plan.nth_weekday.${n}`, { weekday })
    const wrap = (note: string) => text(locale, 'scope_pages.annual_plan.shift_note', { note })
    const moved = text(locale, 'scope_pages.annual_plan.moved_to_last', { note: nth(5), weekday: mon })
    expect(wrapper.findAll('span.ml-1').map(e => squash(e.text()))).toEqual([wrap(nth(2)), wrap(nth(5)), wrap(nth(5)), wrap(moved), wrap(nth(2, tue))])
    expect(wrapper.findAll('p.text-red-500').map(e => squash(e.text()))).toEqual([text(locale, 'annual_plan.conflict_with', { title: 'Old' })])
  })

  it('組織の予算: 集計・空・失敗', async () => {
    const { wrapper } = await render(OrgBudget, locale)
    expect(attr(wrapper, 'title')).toEqual([text(locale, 'budget_accounting.title')])
    expect(wrapper.findAll('p.text-sm').map(e => e.text())).toEqual(['scope_pages.budget.total_income', 'scope_pages.budget.total_expense', 'budget_accounting.balance'].map(k => text(locale, k)))
    api.getFiscalYears!.mockResolvedValueOnce({ data: [] })
    const empty = await render(OrgBudget, locale)
    expect(attr(empty.wrapper, 'message')).toEqual([text(locale, 'scope_pages.budget.empty')])
    api.getFiscalYears!.mockRejectedValueOnce(new Error('x'))
    await render(OrgBudget, locale)
    expect(notify.showError.mock.calls).toEqual([[text(locale, 'scope_pages.budget.load_error')]])
  })

  it('チャット・ファイル・タイムラインの見出し', async () => {
    const chat = await render(OrgChat, locale)
    expect(attr(chat.wrapper, 'title')).toEqual([text(locale, 'orgSidebar.chat')])
    expect(attr(chat.wrapper, 'message')).toEqual([text(locale, 'teamChat.selectChannel')])
    for (const [page, key] of [[OrgFiles, 'file_sharing.teamPageTitle'], [OrgTimeline, 'orgSidebar.timeline'], [TeamTimeline, 'orgSidebar.timeline']] as const) {
      const { wrapper } = await render(page, locale)
      expect(attr(wrapper, 'title')).toEqual([text(locale, key)])
    }
  })

  it('時間割の曜日と、言語の切替', async () => {
    const { wrapper, i18n } = await render(TeamTimetable, locale)
    const labels = () => wrapper.findComponent({ name: 'TimetableWeeklyView' }).vm.$attrs['day-labels'] ?? wrapper.findComponent({ name: 'TimetableWeeklyView' }).vm.$attrs.dayLabels
    const expected = (l: Locale) => Object.fromEntries(['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN'].map(d => [d, text(l, `personalTimetable.day_${d.toLowerCase()}`)]))
    expect(labels()).toEqual(expected(locale))
    const other: Locale = locale === 'de' ? 'ja' : 'de'
    i18n.global.locale.value = other
    await flushPromises()
    expect(labels()).toEqual(expected(other))
  })

  it('チーム検索の業種の選択肢', async () => {
    const { wrapper } = await render(OrgTeamSearch, locale)
    const list = wrapper.findAllComponents({ name: 'Select' }).at(-1)!.vm.$attrs.options as { label: string, value: string }[]
    const codes = ['CLUB', 'CLINIC', 'CLASS', 'COMMUNITY', 'COMPANY', 'FAMILY', 'RESTAURANT', 'BEAUTY', 'STORE', 'VOLUNTEER', 'NEIGHBORHOOD', 'CONDO', 'OTHER']
    expect(list.map(o => [o.label, o.value])).toEqual([[text(locale, 'organizationTeamSearch.anyTemplate'), ''], ...codes.map(c => [text(locale, `scopeLabels.template.${c}`), c])])
  })

  it('出欠統計の表の見出しと、グラフの人数', async () => {
    const { wrapper } = await render(Statistics, locale)
    await wrapper.find('[data-testid="statistics-tab-term"]').trigger('click')
    assertClean(wrapper, locale)
    expect(wrapper.findAll('th').slice(0, 4).map(e => e.text())).toEqual(['subject', 'presentCount', 'totalPeriods', 'attendanceRate'].map(k => text(locale, `school.statistics.${k}`)))
    const chart = await render(MonthlyAttendanceStatsChart, locale, { stats: { totalStudents: 3, presentCount: 2, absentCount: 1, undecidedCount: 0, attendanceRate: 66.7, studentBreakdown: [] } })
    const vm = chart.wrapper.findComponent(MonthlyAttendanceStatsChart).vm as unknown as { chartOptions: { plugins: { tooltip: { callbacks: { label: (c: unknown) => string } } } } }
    expect(vm.chartOptions.plugins.tooltip.callbacks.label({ label: 'A', raw: 2 })).toBe(text(locale, 'school.statistics.peopleCount', { label: 'A', count: 2 }))
  })
})

it('組織のファイル共有は、公開 ID ではなく数値 ID でフォルダを開く', async () => {
  const { wrapper } = await render(OrgFiles, 'ja')
  expect(wrapper.findComponent({ name: 'FileBrowser' }).vm.$attrs['scope-id']).toBe('7')
})

it('コピーの注記: 日本語は BE の文と同じになり、読み取れない文はそのまま出す', () => {
  const t = (key: string, named: Record<string, unknown> = {}) => text('ja', key, named as Record<string, string>)
  for (const note of ['第1月曜日', '第2火曜日', '第3水曜日', '第4木曜日', '第5金曜日', '第1土曜日', '第5日曜日（最終日曜日にフォールバック）', '+365日シフト'])
    expect(annualPlanShiftNote(note, 'ja', t)).toBe(note)
})

it('新しい辞書は6言語とも nuxt.config.ts に登録されている', () => {
  const config = readFileSync(resolve(process.cwd(), 'nuxt.config.ts'), 'utf8')
  expect(locales.filter(l => !config.includes(`'${l}/scope_pages.json'`))).toEqual([])
})

it('日本語の表示は、これまでの文言のまま', () => {
  expect(['scope_pages.budget.load_error', 'budget_accounting.title', 'scope_pages.budget.total_income', 'scope_pages.budget.total_expense', 'budget_accounting.balance', 'scope_pages.budget.empty', 'orgSidebar.chat', 'teamChat.selectChannel',
    'file_sharing.teamPageTitle', 'orgSidebar.timeline', 'school.statistics.subject', 'school.statistics.totalPeriods', 'personalTimetable.day_mon', 'personalTimetable.day_sun', 'scopeLabels.template.CLUB', 'scopeLabels.template.CONDO', 'scopeLabels.template.OTHER'].map(k => text('ja', k))).toEqual([
    '予算情報の取得に失敗しました', '予算・会計', '収入合計', '支出合計', '残高', '予算データがありません', 'チャット', 'チャンネルを選択してください', 'ファイル共有', 'タイムライン', '教科', '合計時限', '月', '日', 'クラブ・サークル', 'マンション管理組合', 'その他'])
  const note = text('ja', 'scope_pages.annual_plan.nth_weekday.5', { weekday: '月' })
  expect(text('ja', 'scope_pages.annual_plan.moved_to_last', { note, weekday: '月' })).toBe('第5月曜日（最終月曜日にフォールバック）')
})
