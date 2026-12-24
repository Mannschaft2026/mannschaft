import { defineComponent } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { components, paths } from '~/types/generated'
import ServiceRecordsPage from '~/pages/teams/[slug]/service-records.vue'
import PerformancePage from '~/pages/teams/[slug]/performance.vue'
import GamificationPage from '~/pages/teams/[slug]/gamification.vue'
import MyServiceRecordsPage from '~/pages/my/service-records.vue'
import EquipmentTrending from '~/components/equipment/EquipmentTrending.vue'
import { earnedBadgeWire, metricWire, pointSummaryWire, rankingWire, serviceRecordWire, teamStatsWire, trendingWire } from './teamBusinessWire'

/**
 * チーム業務画面と BE の契約テスト。composable は差し替えず、通信の入口（useApi）だけを偽物にして、
 * 送るパス・クエリ・本文と、実際の応答の形（teamBusinessWire.ts）を受けたときの表示を確かめる。
 */
type Options = { method?: string, body?: unknown }
type CreateBody = components['schemas']['CreateServiceRecordRequest']
type RankingQuery = NonNullable<paths['/api/v1/teams/{teamId}/gamification/rankings']['get']['parameters']['query']>

const { api, notify } = vi.hoisted(() => ({
  api: vi.fn<(url: string, options?: { method?: string, body?: unknown }) => Promise<unknown>>(),
  notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn(), showSuccess: vi.fn(), showError: vi.fn() },
}))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/teams/s/x' }))

/** 経路（メソッド + パス）ごとの応答。Error 相当（statusCode 付き）は reject する。 */
let routes: Record<string, unknown>
const fail = (statusCode: number, code?: string) => ({ statusCode, response: { status: statusCode }, ...(code && { data: { error: { code } } }) })
const isFailure = (v: unknown): v is { statusCode: number } => typeof v === 'object' && v !== null && 'statusCode' in v

const calls = (method: string, path: string) => api.mock.calls
  .filter(([url, options]) => (options?.method ?? 'GET') === method && url.split('?')[0] === `/api/v1${path}`)
const queryOf = (call: [string, Options?]) => Object.fromEntries(new URLSearchParams(call[0].split('?')[1] ?? ''))

const members = [
  { userId: 10, displayName: '田中太郎', roleName: 'MEMBER' },
  { userId: 11, displayName: '管理 花子', roleName: 'ADMIN' },
  { userId: 12, displayName: '副管理 次郎', roleName: 'DEPUTY_ADMIN' },
  { userId: 13, displayName: '応援 三郎', roleName: 'SUPPORTER' },
  { userId: 14, displayName: '来客 四郎', roleName: 'GUEST' },
].map(m => ({ ...m, avatarUrl: null, joinedAt: '2026-01-01T00:00:00' }))
const permissions = (admin: boolean) => ({ data: { roleName: admin ? 'ADMIN' : 'MEMBER', permissions: [], scopeAdminOrDeputy: admin } })
const page = (data: unknown[]) => ({ data, meta: { page: 0, size: 20, total: data.length, totalPages: 1 } })

const DialogStub = defineComponent({
  name: 'DialogStub',
  props: { visible: { type: Boolean, default: false }, header: { type: String, default: '' } },
  emits: ['update:visible'],
  template: '<div v-if="visible" data-testid="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
})

async function open(component: Parameters<typeof mountSuspended>[0], props: Record<string, unknown> = {}) {
  const wrapper = await mountSuspended(component, { props, global: { stubs: { Dialog: DialogStub } } })
  await flushPromises()
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof open>>
const button = (w: Wrapper, label: string) => w.findAll('button').find(b => b.text() === label)
const press = async (w: Wrapper, label: string) => {
  await button(w, label)!.trigger('click')
  await flushPromises()
}

beforeAll(async () => {
  // 初回のページ変換は 1 件目の制限時間に収まらないことがあるため、先に済ませる
  routes = {}
  api.mockRejectedValue(fail(500))
  await useNuxtApp().$i18n.setLocale('ja')
  ;(await mountSuspended(ServiceRecordsPage)).unmount()
})

beforeEach(() => {
  vi.resetAllMocks()
  routes = {
    'GET /teams/s': { data: { id: 'x', numericId: 42, slug: 's', name: 'T' } },
    'GET /teams/s/me/permissions': permissions(true),
    'GET /teams/s/members/all': { data: members },
    'GET /teams/s/service-records': page([serviceRecordWire]),
    'POST /teams/s/service-records': { data: serviceRecordWire },
    'GET /service-records/me': page([serviceRecordWire]),
    'GET /teams/s/performance/stats': { data: teamStatsWire },
    'GET /teams/s/gamification/points/me': { data: pointSummaryWire },
    'GET /teams/s/gamification/badges/me': { data: [earnedBadgeWire] },
    'GET /teams/s/gamification/rankings': { data: [rankingWire] },
    'GET /teams/s/equipment/trending': { data: trendingWire },
    'POST /teams/s/equipment/trending/opt-out': { data: { teamId: 42, optOut: true } },
    'DELETE /teams/s/equipment/trending/opt-out': { data: { teamId: 42, optOut: false } },
  }
  api.mockImplementation(async (url, options) => {
    const key = `${options?.method ?? 'GET'} ${url.split('?')[0]!.replace('/api/v1', '')}`
    if (!(key in routes)) throw fail(500)
    const response = routes[key]
    if (isFailure(response)) throw response
    return response
  })
})

afterEach(() => { useScopeNotFound().reset() })

describe('サービス履歴', () => {
  const openForm = async () => {
    const wrapper = await open(ServiceRecordsPage)
    await press(wrapper, '記録を追加')
    return wrapper
  }
  const memberSelect = (w: Wrapper) => w.findComponent({ name: 'Select' })
  const pickMember = async (w: Wrapper, userId: number) => {
    memberSelect(w).vm.$emit('update:modelValue', userId)
    await flushPromises()
  }

  it('一覧に memberName と頭文字を出す', async () => {
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.text()).toContain('田中太郎')
    expect(wrapper.findComponent({ name: 'Avatar' }).text()).toBe('田')
  })

  it('memberName が null なら代わりの文言を出す', async () => {
    routes['GET /teams/s/service-records'] = page([{ ...serviceRecordWire, memberName: null }])
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.text()).toContain('不明なメンバー')
    expect(wrapper.findComponent({ name: 'Avatar' }).text()).toBe('?')
  })

  it('対象者の候補は全員を一括取得し、サポーターとゲストを除く。初期値は無く、検索できる', async () => {
    const wrapper = await openForm()
    expect(calls('GET', '/teams/s/members/all')).toHaveLength(1)
    const select = memberSelect(wrapper)
    expect((select.props('options') as { userId: number }[]).map(m => m.userId)).toEqual([10, 11, 12])
    expect(select.props('modelValue')).toBeNull()
    expect(select.props('filter')).toBe(true)
  })

  it('選んだ対象者を memberUserId、メモを note、状態は下書きを初期値として送り、一覧を取り直す', async () => {
    const wrapper = await openForm()
    await pickMember(wrapper, 12)
    await wrapper.find('input[type="date"]').setValue('2026-05-02')
    await wrapper.find('#service-record-title').setValue(' カット ')
    await wrapper.find('textarea').setValue('短め')
    await press(wrapper, '登録')
    const posts = calls('POST', '/teams/s/service-records')
    expect(posts).toHaveLength(1)
    expect(posts[0]![1]!.body).toEqual({
      memberUserId: 12, serviceDate: '2026-05-02', title: 'カット', note: '短め', status: 'DRAFT',
    } satisfies CreateBody)
    expect(notify.success).toHaveBeenCalledWith('サービス履歴を登録しました')
    expect(calls('GET', '/teams/s/service-records')).toHaveLength(2)
    expect(wrapper.find('[data-testid="dialog"]').exists()).toBe(false)
  })

  it('確定を選ぶと status=CONFIRMED で送り、空のメモは送らない', async () => {
    const wrapper = await openForm()
    await pickMember(wrapper, 10)
    await wrapper.find('#service-record-title').setValue('カット')
    const status = wrapper.findComponent({ name: 'SelectButton' })
    expect(status.props('modelValue')).toBe('DRAFT')
    status.vm.$emit('update:modelValue', 'CONFIRMED')
    await press(wrapper, '登録')
    const body = calls('POST', '/teams/s/service-records')[0]![1]!.body as CreateBody
    expect(body.status).toBe('CONFIRMED')
    expect(body.note).toBeUndefined()
  })

  it('対象者・タイトル・日付が欠けていれば送らず、欄ごとに必須の表示を出す', async () => {
    const wrapper = await openForm()
    await wrapper.find('input[type="date"]').setValue('')
    const alerts = () => wrapper.findAll('[role="alert"]').map(e => e.text())
    expect(alerts()).toEqual([])
    await press(wrapper, '登録')
    expect(alerts()).toEqual(['対象者を選択してください', 'タイトルを入力してください', '施術日を入力してください'])
    expect(calls('POST', '/teams/s/service-records')).toHaveLength(0)
    await wrapper.find('#service-record-title').setValue('カット')
    expect(alerts()).toEqual(['対象者を選択してください', '施術日を入力してください'])
  })

  it('登録が 422 なら失敗を知らせ、入力したまま残す', async () => {
    routes['POST /teams/s/service-records'] = fail(422)
    const wrapper = await openForm()
    await pickMember(wrapper, 10)
    await wrapper.find('#service-record-title').setValue('カット')
    await press(wrapper, '登録')
    expect(notify.error).toHaveBeenCalledWith('サービス履歴の登録に失敗しました')
    expect(wrapper.find('[data-testid="dialog"]').exists()).toBe(true)
  })

  it('対象者がチームの正式メンバーでない（SERVICE_RECORD_024）なら、対象者の欄に理由を出し、選び直すと消える', async () => {
    routes['POST /teams/s/service-records'] = fail(422, 'SERVICE_RECORD_024')
    const wrapper = await openForm()
    await pickMember(wrapper, 10)
    await wrapper.find('#service-record-title').setValue('カット')
    await press(wrapper, '登録')
    const reason = 'この人はチームの正式メンバーではないため、対象者にできません'
    expect(wrapper.text()).toContain(reason)
    expect(notify.error).not.toHaveBeenCalled()
    await pickMember(wrapper, 11)
    expect(wrapper.text()).not.toContain(reason)
  })

  it('一覧の取得が 500 なら「サービス履歴がありません」は出さず、再試行で表示できる', async () => {
    routes['GET /teams/s/service-records'] = fail(500)
    const wrapper = await open(ServiceRecordsPage)
    expect(notify.error).toHaveBeenCalledWith('サービス履歴の取得に失敗しました')
    expect(wrapper.text()).not.toContain('サービス履歴がありません')
    routes['GET /teams/s/service-records'] = page([serviceRecordWire])
    await wrapper.find('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('カット・カラー')
  })

  it('メンバー一覧の取得に失敗したら、その旨と再試行を出す', async () => {
    routes['GET /teams/s/members/all'] = fail(500)
    const wrapper = await openForm()
    expect(wrapper.find('[data-testid="service-record-members-error"]').text()).toContain('メンバー一覧を取得できませんでした')
    expect(memberSelect(wrapper).exists()).toBe(false)
    routes['GET /teams/s/members/all'] = { data: members }
    await wrapper.find('[data-testid="service-record-members-error-retry"]').trigger('click')
    await flushPromises()
    expect(memberSelect(wrapper).props('options')).toHaveLength(3)
  })

  it('一般メンバーには登録ボタンを出さず、一覧は見せる', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.text()).toContain('カット・カラー')
    expect(button(wrapper, '記録を追加')).toBeUndefined()
  })

  it('権限の取得に失敗したら登録ボタンを出さず、失敗を知らせる', async () => {
    routes['GET /teams/s/me/permissions'] = fail(500)
    const wrapper = await open(ServiceRecordsPage)
    expect(button(wrapper, '記録を追加')).toBeUndefined()
    expect(notify.error).toHaveBeenCalledWith('権限を確認できませんでした。時間をおいて読み込み直してください')
    expect(wrapper.text()).toContain('カット・カラー')
  })

  it('マイサービス履歴は note を出す', async () => {
    const wrapper = await open(MyServiceRecordsPage)
    expect(wrapper.text()).toContain('初回来店')
  })
})

describe('パフォーマンス', () => {
  const values = (w: Wrapper) => w.findAll('[data-testid="team-avg"], [data-testid="team-best"]').map(e => e.text())

  it('data.metrics の平均・最高記録・件数を出す', async () => {
    const wrapper = await open(PerformancePage)
    expect(wrapper.text()).toContain('走行距離')
    expect(values(wrapper)).toEqual(['8.5', '12.3'])
    expect(wrapper.text()).toContain('4件のデータ')
  })

  it('記録が無く teamBest が null なら「—」を出す', async () => {
    routes['GET /teams/s/performance/stats'] = { data: { ...teamStatsWire, metrics: [{ ...metricWire, teamTotal: 0, teamAvg: 0, teamBest: null, recordCount: 0, ranking: [] }] } }
    const wrapper = await open(PerformancePage)
    expect(values(wrapper)).toEqual(['0.0', '—'])
    expect(wrapper.text()).toContain('0件のデータ')
  })

  it('metrics が空なら「データがありません」を出す', async () => {
    routes['GET /teams/s/performance/stats'] = { data: { ...teamStatsWire, metrics: [] } }
    expect((await open(PerformancePage)).text()).toContain('パフォーマンスデータがありません')
    expect(notify.showError).not.toHaveBeenCalled()
  })

  it.each([403, 404])('%i なら共通の「見つかりません」へ渡し、通知も「データがありません」も出さない', async (status) => {
    routes['GET /teams/s/performance/stats'] = fail(status)
    const wrapper = await open(PerformancePage)
    expect(useScopeNotFound().notFound.value).toBe(true)
    expect(notify.showError).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('パフォーマンスデータがありません')
  })

  it('500 なら失敗を知らせて「データがありません」は出さず、再試行で表示できる', async () => {
    routes['GET /teams/s/performance/stats'] = fail(500)
    const wrapper = await open(PerformancePage)
    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(notify.showError).toHaveBeenCalledWith('パフォーマンスデータの取得に失敗しました')
    expect(wrapper.text()).not.toContain('パフォーマンスデータがありません')
    routes['GET /teams/s/performance/stats'] = { data: teamStatsWire }
    await wrapper.find('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('走行距離')
  })
})

describe('ポイント・バッジ', () => {
  it('獲得バッジの数を出す', async () => {
    const wrapper = await open(GamificationPage)
    expect(wrapper.findAll('p.text-3xl').map(p => p.text())).toEqual(['1,250', '180', '3'])
  })

  it('獲得バッジの絵文字・名前・獲得日を出す', async () => {
    const wrapper = await open(GamificationPage)
    const card = wrapper.find('[data-testid="earned-badge"]')
    expect(card.text()).toContain('🏅')
    expect(card.text()).toContain('皆勤賞')
    expect(card.text()).toMatch(/2026\D+0?3\D+0?1/)
    expect(card.find('.pi-star-fill').exists()).toBe(false)
  })

  it('絵文字の無いバッジは星を出す', async () => {
    routes['GET /teams/s/gamification/badges/me'] = { data: [{ ...earnedBadgeWire, iconEmoji: null }] }
    const wrapper = await open(GamificationPage)
    expect(wrapper.find('[data-testid="earned-badge"] .pi-star-fill').exists()).toBe(true)
  })

  it('ランキングは rankPosition・displayName・totalPoints を出し、期間を periodType で送る', async () => {
    const wrapper = await open(GamificationPage)
    const sent = () => calls('GET', '/teams/s/gamification/rankings').map(queryOf)
    expect(sent()).toEqual([{ periodType: 'MONTHLY' } satisfies RankingQuery])
    const tab = wrapper.findAll('[role="tab"]').at(1)!
    await tab.trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="ranking-entry"]').text()).toMatch(/^1\s*佐藤花子\s*1,320 pt$/)
    wrapper.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'YEARLY')
    await flushPromises()
    expect(sent()[1]).toEqual({ periodType: 'YEARLY' } satisfies RankingQuery)
  })

  const openRanking = async () => {
    const wrapper = await open(GamificationPage)
    await wrapper.findAll('[role="tab"]').at(1)!.trigger('click')
    await flushPromises()
    return wrapper
  }
  const entries = (w: Wrapper) => w.findAll('[data-testid="ranking-entry"]').map(e => e.text())

  it('選択中の期間をもう一度押しても選択は外れず、取り直さない', async () => {
    const wrapper = await openRanking()
    await press(wrapper, '月間')
    expect(calls('GET', '/teams/s/gamification/rankings')).toHaveLength(1)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('期間を続けて切り替え、前の期間の応答が後から届いても、選択中の期間の順位を出す', async () => {
    const wrapper = await openRanking()
    let finishWeekly = (_: unknown) => {}
    routes['GET /teams/s/gamification/rankings'] = new Promise((resolve) => { finishWeekly = resolve })
    await press(wrapper, '週間')
    routes['GET /teams/s/gamification/rankings'] = { data: [{ ...rankingWire, displayName: '年間一位' }] }
    await press(wrapper, '年間')
    finishWeekly({ data: [{ ...rankingWire, displayName: '週間一位' }] })
    await flushPromises()
    expect(entries(wrapper)).toHaveLength(1)
    expect(entries(wrapper)[0]).toContain('年間一位')
  })

  it('期間の切り替えに失敗したら、前の期間の順位を残さず、再試行で表示できる', async () => {
    const wrapper = await openRanking()
    routes['GET /teams/s/gamification/rankings'] = fail(500)
    await press(wrapper, '年間')
    expect(entries(wrapper)).toEqual([])
    expect(wrapper.text()).not.toContain('ランキングデータがありません')
    routes['GET /teams/s/gamification/rankings'] = { data: [rankingWire] }
    await wrapper.find('[data-testid="ranking-error-retry"]').trigger('click')
    await flushPromises()
    expect(entries(wrapper)).toHaveLength(1)
  })
})

describe('同類チームの備品ランキング', () => {
  const openSettings = async (w: Wrapper) => {
    await w.find('button[title="データ提供設定"]').trigger('click')
    await flushPromises()
  }

  it('テンプレート未設定・機能無効（calculatedAt=null）でも、停止中なら歯車から再開できる', async () => {
    const empty = { ...trendingWire, teamTemplate: null, ranking: [], totalTemplatesTeams: 0, calculatedAt: null }
    routes['GET /teams/s/equipment/trending'] = { data: { ...empty, optOut: true } }
    const wrapper = await open(EquipmentTrending, { teamId: 's' })
    expect(wrapper.text()).toContain('ランキングを表示できません')
    await openSettings(wrapper)
    expect(wrapper.find('[data-testid="dialog"] h2').text()).toBe('データ提供を再開する')
    routes['GET /teams/s/equipment/trending'] = { data: empty }
    await press(wrapper, 'データ提供を再開する')
    expect(calls('DELETE', '/teams/s/equipment/trending/opt-out')).toHaveLength(1)
    expect(calls('POST', '/teams/s/equipment/trending/opt-out')).toHaveLength(0)
  })

  it('停止すると取り直し、次に歯車を押すと「再開」になる', async () => {
    const wrapper = await open(EquipmentTrending, { teamId: 's' })
    await openSettings(wrapper)
    expect(wrapper.find('[data-testid="dialog"] h2').text()).toBe('データ提供を停止する')
    routes['GET /teams/s/equipment/trending'] = { data: { ...trendingWire, optOut: true } }
    await press(wrapper, 'データ提供を停止する')
    expect(calls('POST', '/teams/s/equipment/trending/opt-out')).toHaveLength(1)
    expect(calls('GET', '/teams/s/equipment/trending')).toHaveLength(2)
    await openSettings(wrapper)
    expect(wrapper.find('[data-testid="dialog"] h2').text()).toBe('データ提供を再開する')
  })

  it('テンプレートがあり calculatedAt=null なら「準備中」を出す', async () => {
    routes['GET /teams/s/equipment/trending'] = { data: { ...trendingWire, ranking: [], calculatedAt: null } }
    const wrapper = await open(EquipmentTrending, { teamId: 's' })
    expect(wrapper.text()).toContain('ランキングは現在準備中です')
    expect(wrapper.find('button[title="データ提供設定"]').exists()).toBe(true)
  })

  it('集計済みで 0 件なら「準備中」ではなく、少ないため表示できない旨を出す', async () => {
    routes['GET /teams/s/equipment/trending'] = { data: { ...trendingWire, ranking: [] } }
    const wrapper = await open(EquipmentTrending, { teamId: 's' })
    expect(wrapper.text()).toContain('ランキングを表示できません')
    expect(wrapper.text()).not.toContain('準備中')
  })
})
