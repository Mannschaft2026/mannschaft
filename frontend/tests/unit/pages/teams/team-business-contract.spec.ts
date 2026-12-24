// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import ServiceRecords from '~/pages/teams/[slug]/service-records.vue'
import MyServiceRecords from '~/pages/my/service-records.vue'
import Gamification from '~/pages/teams/[slug]/gamification.vue'
import Performance from '~/pages/teams/[slug]/performance.vue'
import EquipmentTrending from '~/components/equipment/EquipmentTrending.vue'
import EquipmentTrendingEmpty from '~/components/equipment/EquipmentTrendingEmpty.vue'
import EquipmentTrendingHeader from '~/components/equipment/EquipmentTrendingHeader.vue'
import EquipmentTrendingOptOutDialog from '~/components/equipment/EquipmentTrendingOptOutDialog.vue'

/**
 * チームの業務画面（サービス履歴・パフォーマンス・ポイント・備品のデータ提供）と BE の契約（CMP-261216-2253 ほか）。
 *
 * composable ではなく通信（useApi）を差し替え、送る URL・本文と、受け取る応答の両方を BE の DTO の形で固定する。
 * 応答の見本は次の Java と項目を揃えること: ServiceRecordResponse / TeamStatsResponse / PointSummaryResponse /
 * BadgeResponse / RankingResponse / EquipmentTrendingResponse。
 */
dayjs.extend(utc)
dayjs.extend(timezone)

const api = vi.hoisted(() => vi.fn())
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), showError: vi.fn(), showSuccess: vi.fn() }))
const markIfDenied = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 }, user: { timezone: 'Asia/Tokyo' } }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied, markDenied: vi.fn() }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))

type Tree = { [key: string]: string | Tree }
const read = (name: string) => JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/ja/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = { ja: { ...read('common'), ...read('equipment'), ...read('team_business') } }

type Handler = (body: Record<string, unknown> | undefined, url: URL) => unknown
let routes: Record<string, Handler>
/** 送信した要求（`METHOD パス?クエリ`）を順に返す。 */
const calls = (prefix: string) => api.mock.calls
  .map(([url, o]) => ({ key: `${(o as { method?: string })?.method ?? 'GET'} ${url as string}`, body: (o as { body?: unknown })?.body }))
  .filter(c => c.key.startsWith(prefix))

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false, emits: ['update:modelValue'],
  setup: (_, { attrs, slots }) => () => (attrs.visible === false ? null : h('div', { 'data-stub': name, 'data-label': attrs.label, 'data-message': attrs.message, 'data-title': attrs.title, 'onClick': attrs.onClick }, [slots.content?.(), slots.default?.(), slots.footer?.()])),
})
const STUBS = ['PageHeader', 'SectionCard', 'Button', 'Select', 'SelectButton', 'Dialog', 'InputText', 'Textarea', 'Avatar', 'Card', 'Tabs', 'TabList', 'Tab', 'TabPanels', 'TabPanel', 'PageLoading', 'LoadingBounce', 'DashboardEmptyState', 'DashboardErrorState', 'ScopeNotFound', 'EquipmentTrendingCategoryTabs', 'EquipmentTrendingSkeleton', 'EquipmentTrendingItem']

let wrapper: VueWrapper
async function render(component: Parameters<typeof mount>[0], props: Record<string, unknown> = {}) {
  const i18n = createI18n({ legacy: false, locale: 'ja', fallbackLocale: false, missingWarn: false, messages: messages as never })
  wrapper = mount(component, {
    props,
    global: { plugins: [i18n], components: { EquipmentTrendingEmpty, EquipmentTrendingHeader, EquipmentTrendingOptOutDialog }, stubs: Object.fromEntries(STUBS.map(n => [n, passthrough(n)])) },
  })
  await flushPromises()
}
const click = async (label: string) => {
  await wrapper.findAll(`[data-label="${label}"]`).at(-1)!.trigger('click')
  await flushPromises()
}
const input = async (name: string, value: unknown) => {
  wrapper.findComponent({ name }).vm.$emit('update:modelValue', value)
  await flushPromises()
}
const has = (stub: string) => wrapper.find(`[data-stub="${stub}"]`).exists()
const httpError = (status: number, code: string) => Object.assign(new Error('x'), { statusCode: status, data: { error: { code } } })

const record = (over = {}) => ({
  id: 5, teamId: 1, teamName: null, memberUserId: 42, memberDisplayName: '田中太郎', staffUserId: null, serviceDate: '2026-12-01',
  title: 'カット', note: '初回来店', durationMinutes: null, status: 'DRAFT', customFields: [], attachments: [], duplicatedFrom: null,
  myReaction: null, reactionSummary: null, isReactionEnabled: null, createdAt: '2026-12-01T10:00:00', ...over,
})
const member = (userId: number, roleName: string) => ({ userId, displayName: `利用者${userId}`, avatarUrl: null, roleName, joinedAt: '2026-01-01T00:00:00' })
const metric = (over = {}) => ({
  metricId: 1, name: '走行距離', unit: 'km', aggregationType: 'SUM', teamTotal: 45, teamAvg: 2.25, targetValue: 50, achievementRate: 0.9,
  teamBest: 12, recordCount: 20, ranking: [{ rank: 1, userId: 42, displayName: 'User#42', value: 12 }], ...over,
})
const badge = (over = {}) => ({
  id: 9, name: '皆勤賞', badgeType: 'STANDARD', conditionType: 'ATTENDANCE_RATE', conditionValue: 100, conditionPeriod: 'MONTHLY',
  iconEmoji: '🏅', iconKey: null, isSystem: true, isRepeatable: true, isActive: true, version: 0, ...over,
})
const trending = (optOut: boolean) => ({ teamTemplate: null, category: null, optOut, ranking: [], totalTemplatesTeams: 0, calculatedAt: null })

const T = '/api/v1/teams/s'
beforeEach(() => {
  vi.resetAllMocks()
  routes = {}
  api.mockImplementation(async (url: string, options: { method?: string, body?: Record<string, unknown> } = {}) => {
    const parsed = new URL(url, 'http://x')
    const handler = routes[`${options.method ?? 'GET'} ${parsed.pathname}`]
    if (!handler) throw new Error(`見本の無い要求: ${options.method ?? 'GET'} ${url}`)
    return handler(options.body, parsed)
  })
})
afterEach(() => wrapper?.unmount())

describe('サービス履歴', () => {
  const POST = `POST ${T}/service-records`
  beforeEach(() => {
    routes[`GET ${T}/service-records`] = () => ({ data: [record(), record({ id: 6, memberDisplayName: null })], meta: {} })
    routes[`GET ${T}/members/all`] = () => ({ data: [member(1, 'ADMIN'), member(2, 'DEPUTY_ADMIN'), member(42, 'MEMBER'), member(4, 'SUPPORTER'), member(5, 'GUEST')] })
    routes[POST] = () => ({ data: record() })
  })

  it('一覧に対象者の氏名と頭文字が出る。氏名が無いときは代わりの表示', async () => {
    await render(ServiceRecords)
    expect(wrapper.findAll('[data-stub="Avatar"]').map(a => a.attributes('data-label'))).toEqual(['田', '?'])
    expect(wrapper.text()).toContain('田中太郎')
    expect(wrapper.text()).toContain('名前不明')
  })

  it('対象者を正式メンバーから選び、memberUserId と note を送る', async () => {
    await render(ServiceRecords)
    expect(calls(`GET ${T}/members`)).toEqual([])
    await click('記録を追加')
    const select = wrapper.findComponent({ name: 'Select' })
    expect((select.vm.$attrs.options as { userId: number }[]).map(o => o.userId)).toEqual([1, 2, 42])
    expect(select.vm.$attrs['model-value'] ?? select.vm.$attrs.modelValue ?? null).toBeNull()
    await input('Select', 42)
    await input('InputText', 'カット')
    await input('Textarea', 'メモ')
    await click('登録')
    expect(calls(POST)[0]!.body).toEqual({ memberUserId: 42, serviceDate: expect.stringMatching(/^\d{4}-\d{2}-\d{2}$/), title: 'カット', note: 'メモ' })
    expect(notify.success).toHaveBeenCalledWith('サービス履歴を登録しました')
    expect(calls(`GET ${T}/service-records`)).toHaveLength(2)
  })

  it('対象者が未選択なら送らずに知らせ、選ぶと消える', async () => {
    await render(ServiceRecords)
    await click('記録を追加')
    await input('InputText', 'カット')
    await click('登録')
    expect(calls(POST)).toEqual([])
    expect(wrapper.find('[role="alert"]').text()).toBe('対象者を選択してください')
    await input('Select', 42)
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
  })

  it('タイトルが空（空白だけ）なら送らずに知らせ、対象者の未選択と同時に出し、入力すると消える', async () => {
    await render(ServiceRecords)
    const alerts = () => wrapper.findAll('[role="alert"]').map(a => a.text())
    await click('記録を追加')
    await input('InputText', '  ')
    await click('登録')
    expect(calls(POST)).toEqual([])
    expect(alerts()).toEqual(['対象者を選択してください', 'タイトルを入力してください'])
    await input('Select', 42)
    expect(alerts()).toEqual(['タイトルを入力してください'])
    await input('InputText', 'カット')
    expect(alerts()).toEqual([])
  })

  it('対象者がチームに在籍していない（422 SERVICE_RECORD_012）なら選び直しを促し、入力を残す', async () => {
    routes[POST] = () => { throw httpError(422, 'SERVICE_RECORD_012') }
    await render(ServiceRecords)
    await click('記録を追加')
    await input('Select', 42)
    await input('InputText', 'カット')
    await click('登録')
    expect(wrapper.find('[role="alert"]').text()).toBe('この人は対象者にできません。チームの正式メンバーから選び直してください')
    expect(has('Dialog')).toBe(true)
    expect(notify.success).not.toHaveBeenCalled()
  })

  it('候補の取得に失敗したら知らせる', async () => {
    routes[`GET ${T}/members/all`] = () => { throw httpError(500, 'COMMON_999') }
    await render(ServiceRecords)
    await click('記録を追加')
    expect(notify.error).toHaveBeenCalledWith('メンバーの取得に失敗しました')
  })

  it('マイサービス履歴に note が出る', async () => {
    routes['GET /api/v1/service-records/me'] = () => ({ data: [record({ status: 'CONFIRMED' })], meta: {} })
    await render(MyServiceRecords)
    expect(wrapper.text()).toContain('初回来店')
  })
})

describe('パフォーマンス', () => {
  const STATS = `GET ${T}/performance/stats`
  const period = { from: '2026-09-24', to: '2026-12-24' }

  it('平均・最高記録・件数・集計期間が出る', async () => {
    routes[STATS] = () => ({ data: { metrics: [metric()], period } })
    await render(Performance)
    expect(wrapper.find('[data-title="走行距離"]').exists()).toBe(true)
    expect(wrapper.find('p.text-2xl').text()).toBe('2.3')
    expect(wrapper.find('p.text-lg').text()).toBe('12.0')
    expect(wrapper.text()).toContain('20件のデータ')
    expect(wrapper.text()).toContain('集計期間: 2026/09/24〜2026/12/24')
  })

  it('記録が無い指標と、最高記録を持たない指標（LATEST）は「—」', async () => {
    routes[STATS] = () => ({ data: { metrics: [metric({ teamTotal: 0, teamAvg: 0, teamBest: null, recordCount: 0, ranking: [] }), metric({ metricId: 2, aggregationType: 'LATEST', teamBest: null })], period } })
    await render(Performance)
    expect(wrapper.findAll('p.text-2xl').map(p => p.text())).toEqual(['—', '2.3'])
    expect(wrapper.findAll('p.text-lg').map(p => p.text())).toEqual(['—', '—'])
  })

  it('指標が無ければ空の表示', async () => {
    routes[STATS] = () => ({ data: { metrics: [], period } })
    await render(Performance)
    expect(has('DashboardEmptyState')).toBe(true)
  })

  it('403 は共通の「見つかりません」へ渡し、空の表示もトーストも出さない', async () => {
    const denied = httpError(403, 'COMMON_002')
    routes[STATS] = () => { throw denied }
    markIfDenied.mockReturnValue(true)
    await render(Performance)
    expect(markIfDenied).toHaveBeenCalledWith(denied)
    expect(notify.showError).not.toHaveBeenCalled()
    expect(has('DashboardEmptyState')).toBe(false)
  })

  it('500 は取得失敗として出し、空の表示にしない', async () => {
    routes[STATS] = () => { throw httpError(500, 'COMMON_999') }
    await render(Performance)
    expect(has('DashboardErrorState')).toBe(true)
    expect(has('DashboardEmptyState')).toBe(false)
    expect(notify.showError).toHaveBeenCalledWith('パフォーマンスデータの取得に失敗しました')
  })
})

describe('ポイント・バッジ', () => {
  const RANKINGS = `GET ${T}/gamification/rankings`
  beforeEach(() => {
    routes[`GET ${T}/gamification/points/me`] = () => ({ data: { totalPoints: 1250, weeklyPoints: 45, monthlyPoints: 180, yearlyPoints: 900, badgeCount: 2 } })
    routes[`GET ${T}/gamification/badges/me`] = () => ({ data: [badge(), badge({ id: 10, name: 'MVP', iconEmoji: null })] })
    routes[RANKINGS] = () => ({ data: [{ userId: 15, displayName: '佐藤花子', totalPoints: 1320, rankPosition: 1 }, { userId: 16, displayName: null, totalPoints: 5, rankPosition: 2 }] })
  })

  it('獲得バッジの数・バッジ一覧・ランキングが出る', async () => {
    await render(Gamification)
    expect(wrapper.findAll('p.text-3xl').map(p => p.text())).toEqual(['1,250', '180', '2'])
    for (const s of ['皆勤賞', '🏅', 'MVP', '佐藤花子', '1,320 pt', '名前不明']) expect(wrapper.text()).toContain(s)
    expect(wrapper.findAll('.pi-star-fill')).toHaveLength(1)
  })

  it('期間は periodType で送り、切り替えると取り直す', async () => {
    await render(Gamification)
    await input('SelectButton', 'WEEKLY')
    expect(calls(RANKINGS).map(c => c.key)).toEqual([`${RANKINGS}?periodType=MONTHLY`, `${RANKINGS}?periodType=WEEKLY`])
  })
})

describe('備品のデータ提供の停止と再開', () => {
  it.each([
    ['対象チームで一度も集計していないときは準備中', 'SPORTS', 'preparing'],
    ['テンプレート未設定・機能無効のときは表示なしの案内', null, 'no_data'],
  ])('%s', async (_, teamTemplate, key) => {
    routes[`GET ${T}/equipment/trending`] = () => ({ data: { ...trending(true), teamTemplate } })
    await render(EquipmentTrending, { teamId: 's' })
    const texts = (messages.ja.equipment as Tree).trending as Record<string, string>
    expect(wrapper.text()).toContain(texts[key])
  })

  it('テンプレート未設定（ランキングが空）でも、停止したあと画面から再開できる', async () => {
    let optOut = false
    const PATH = `${T}/equipment/trending`
    routes[`GET ${PATH}`] = () => ({ data: trending(optOut) })
    routes[`POST ${PATH}/opt-out`] = () => { optOut = true; return {} }
    routes[`DELETE ${PATH}/opt-out`] = () => { optOut = false; return {} }
    const texts = (messages.ja.equipment as Tree).trending as Record<string, string>
    await render(EquipmentTrending, { teamId: 's' })
    for (const label of [texts.opt_out_confirm!, texts.opt_in_confirm!]) {
      await wrapper.find('button').trigger('click')
      await flushPromises()
      await click(label)
    }
    expect(calls('').map(c => c.key)).toEqual([
      `GET ${PATH}?limit=10`, `POST ${PATH}/opt-out`, `GET ${PATH}?limit=10`, `DELETE ${PATH}/opt-out`, `GET ${PATH}?limit=10`,
    ])
    expect(notify.showSuccess.mock.calls.flat()).toEqual([texts.opt_out_success, texts.opt_in_success])
    expect(notify.showError).not.toHaveBeenCalled()
  })
})
