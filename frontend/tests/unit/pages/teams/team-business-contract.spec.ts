import { readFileSync } from 'node:fs'
import { resolve as resolvePath } from 'node:path'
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
import { earnedBadgeWire, metricWire, pointSummaryWire, rankingWire, serviceRecordSettingsWire, serviceRecordWire, teamStatsWire, trendingWire } from './teamBusinessWire'

/**
 * チーム業務画面と BE の契約テスト。composable は差し替えず、通信の入口（useApi）だけを偽物にして、
 * 送るパス・クエリ・本文と、実際の応答の形（teamBusinessWire.ts）を受けたときの表示を確かめる。
 */
type Options = { method?: string, body?: unknown, signal?: AbortSignal }
type CreateBody = components['schemas']['CreateServiceRecordRequest']
type RankingQuery = NonNullable<paths['/api/v1/teams/{teamId}/gamification/rankings']['get']['parameters']['query']>

const { api, notify } = vi.hoisted(() => ({
  api: vi.fn<(url: string, options?: { method?: string, body?: unknown, signal?: AbortSignal }) => Promise<unknown>>(),
  notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn(), showSuccess: vi.fn(), showError: vi.fn() },
}))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/teams/s/x' }))

/** 経路（メソッド + パス）ごとの応答。Error 相当（statusCode 付き）は reject する。関数なら呼ばれるたびに応答を作る。 */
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

/** 共有設定の文言を辞書の原文から引く。無ければ undefined。 */
function lookupShareText(locale: string, key: string): string | undefined {
  const raw = readFileSync(resolvePath(process.cwd(), `app/locales/${locale}/team_business.json`), 'utf8').replace(/^\uFEFF/, '')
  const dictionary = JSON.parse(raw) as { teamBusiness: { service_record: { share?: Record<string, string> } } }
  return dictionary.teamBusiness.service_record.share?.[key]
}
/** 辞書に無いキーは、キー名のまま画面に出ても一致しないようテストを落とす。 */
function shareText(locale: string, key: string): string {
  const found = lookupShareText(locale, key)
  if (!found) throw new Error(`辞書に無いキー: ${locale} teamBusiness.service_record.share.${key}`)
  return found
}

async function open(
  component: Parameters<typeof mountSuspended>[0],
  props: Record<string, unknown> = {},
  attachTo?: HTMLElement,
  stubs: Record<string, typeof DialogStub | boolean> = { Dialog: DialogStub },
) {
  const wrapper = await mountSuspended(component, { props, attachTo, global: { stubs } })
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
    'GET /teams/s/service-records/settings': { data: serviceRecordSettingsWire },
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
    const route = routes[key]
    const response: unknown = typeof route === 'function' ? route(options) : route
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
    routes['GET /teams/s/service-records/settings'] = { data: { ...serviceRecordSettingsWire, isDashboardEnabled: true } }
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

/**
 * CMP-261226-1955: サービス履歴の共有設定（本人に記録を見せるか）。
 * 共有が無効のチームで BE が一般メンバーへ返す一覧は 0 件なので、その形で応答を置く。
 */
describe('サービス履歴の共有設定', () => {
  type Settings = components['schemas']['SettingsResponse']
  type SettingsBody = components['schemas']['UpdateSettingsRequest']
  const LIST = 'GET /teams/s/service-records'
  const GET_SETTINGS = 'GET /teams/s/service-records/settings'
  const PUT_SETTINGS = 'PUT /teams/s/service-records/settings'
  const SHARE = '[data-testid="service-record-share"]'
  const TOGGLE = '[data-testid="service-record-share-toggle"]'
  const CONFIRM = '[data-testid="service-record-share-confirm"]'
  const ACCEPT = '[data-testid="service-record-share-confirm-accept"]'
  const NOT_SHARED = '[data-testid="service-record-not-shared"]'
  const deputy = { data: { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdminOrDeputy: true } }

  /** BE と同じく、PUT で受けた項目だけを変えて保存し、保存後の設定を返す。 */
  const serveSettings = (isDashboardEnabled: boolean) => {
    let saved: Settings = { ...serviceRecordSettingsWire, isDashboardEnabled }
    routes[GET_SETTINGS] = () => ({ data: saved })
    routes[PUT_SETTINGS] = (options?: Options) => {
      saved = { ...saved, ...(options?.body as SettingsBody) }
      return { data: saved }
    }
  }
  const puts = () => calls('PUT', '/teams/s/service-records/settings').map(call => call[1]!.body)
  const switchInput = (w: Wrapper) => {
    const root = w.get(TOGGLE)
    return root.element.tagName === 'INPUT' ? root : root.get('input')
  }
  /** 画面に出ているスイッチの状態（親が持つ値ではなく、利用者に見える値） */
  const isOn = (w: Wrapper) => switchInput(w).attributes('aria-checked') === 'true'
  const flip = async (w: Wrapper) => {
    await switchInput(w).trigger('change')
    await flushPromises()
  }
  const accept = async (w: Wrapper) => {
    await w.get(ACCEPT).trigger('click')
    await flushPromises()
  }

  it.each([
    ['ADMIN', permissions(true), true],
    ['ADMIN', permissions(true), false],
    ['DEPUTY_ADMIN', deputy, true],
    ['DEPUTY_ADMIN', deputy, false],
  ])('AC-5: %s には一覧の上に共有設定の区画を出し、スイッチは今の値を示す（%#）', async (_role, permission, enabled) => {
    routes['GET /teams/s/me/permissions'] = permission
    serveSettings(enabled)
    const wrapper = await open(ServiceRecordsPage)
    const share = wrapper.find(SHARE)
    expect(share.exists()).toBe(true)
    expect(isOn(wrapper)).toBe(enabled)
    for (const key of ['title', 'toggle', 'description']) expect(share.text()).toContain(shareText('ja', key))
    expect(wrapper.html().indexOf('service-record-share')).toBeLessThan(wrapper.html().indexOf('カット・カラー'))
    // 共有が無効でも、管理者には記録を見せ、「共有されていません」は出さない
    expect(wrapper.text()).toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(false)
  })

  it.each([true, false])('AC-5: 一般メンバーには共有設定の区画もスイッチも出さない（共有=%s）', async (enabled) => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    serveSettings(enabled)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(false)
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
  })

  it('AC-6: 無効→有効は確認を出し、確定するまで送らない。確定すると isDashboardEnabled だけを送って有効になる', async () => {
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(true)
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    await flip(wrapper)
    expect(wrapper.find(CONFIRM).exists()).toBe(true)
    expect(wrapper.text()).toContain(shareText('ja', 'confirm_title'))
    expect(wrapper.text()).toContain(shareText('ja', 'confirm_message'))
    expect(wrapper.get(ACCEPT).text()).toBe(shareText('ja', 'confirm_accept'))
    expect(puts()).toEqual([])
    await accept(wrapper)
    expect(puts()).toEqual([{ isDashboardEnabled: true }])
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    expect(isOn(wrapper)).toBe(true)
    expect(notify.success).toHaveBeenCalledWith(shareText('ja', 'enabled'))
  })

  it.each(['キャンセルのボタン', 'ダイアログを閉じる操作'])('AC-6: 確認を%sで取り消すと、送らず、スイッチは無効のまま', async (how) => {
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(true)
    await flip(wrapper)
    expect(wrapper.find(CONFIRM).exists()).toBe(true)
    if (how === 'キャンセルのボタン') await press(wrapper, 'キャンセル')
    else {
      wrapper.findAllComponents(DialogStub).find(d => d.props('visible'))!.vm.$emit('update:visible', false)
      await flushPromises()
    }
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    expect(puts()).toEqual([])
    expect(isOn(wrapper)).toBe(false)
    // 取り消した後も、もう一度操作すれば確認が出る
    await flip(wrapper)
    expect(wrapper.find(CONFIRM).exists()).toBe(true)
  })

  it('AC-6: 有効→無効は確認を出さず、すぐに isDashboardEnabled だけを送る', async () => {
    serveSettings(true)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(true)
    await flip(wrapper)
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    expect(puts()).toEqual([{ isDashboardEnabled: false }])
    expect(isOn(wrapper)).toBe(false)
    expect(notify.success).toHaveBeenCalledWith(shareText('ja', 'disabled'))
  })

  // 5xx は保存が済んでいるかもしれないので「変更できませんでした」と断定せず、確認できなかったことを知らせる（2026-12-29 仕様変更）
  it.each([true, false])('AC-7: 5xx で切り替えに失敗したら、確認できなかったことを知らせ、スイッチは元の値（%s）に戻る', async (enabled) => {
    serveSettings(enabled)
    routes[PUT_SETTINGS] = fail(500)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(true)
    await flip(wrapper)
    if (!enabled) await accept(wrapper)
    expect(puts()).toHaveLength(1)
    expect(notify.error.mock.calls).toEqual([[shareText('ja', 'update_unconfirmed')]])
    expect(notify.success).not.toHaveBeenCalled()
    expect(isOn(wrapper)).toBe(enabled)
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
  })

  // 拒否されても、別のタブの変更を捨てているかもしれないので取り直す（2026-12-29 仕様変更。以前は取り直さなかった）
  it.each([true, false])('AC-7: 4xx で拒否されたら、元の値（%s）へ戻して確認も閉じ、今の表示のまま設定を取り直す', async (enabled) => {
    serveSettings(enabled)
    routes[PUT_SETTINGS] = fail(403)
    const wrapper = await open(ServiceRecordsPage)
    const input = switchInput(wrapper).element
    const deliver = holdSettings()
    await flip(wrapper)
    if (!enabled) await accept(wrapper)
    expect(notify.error.mock.calls).toEqual([[shareText('ja', 'update_failed')]])
    expect(settingsGets()).toBe(2)
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    expect(isOn(wrapper)).toBe(enabled)
    await deliver(answer(enabled))
    expect(isOn(wrapper)).toBe(enabled)
    expect(switchInput(wrapper).element, 'スイッチを作り直さない').toBe(input)
  })

  it.each([403, 429])('AC-7: 別のタブで有効になった後、取り直しの途中で確定して %i で拒否されても、古い「無効」を残さない', async (status) => {
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    await flip(wrapper)
    const deliver = holdSettings()
    await switchTab('visible')
    serveSettings(true)
    routes[PUT_SETTINGS] = fail(status)
    await accept(wrapper)
    await deliver(answer(true))
    expect(puts()).toHaveLength(1)
    expect(notify.error.mock.calls).toEqual([[shareText('ja', 'update_failed')]])
    expect(isOn(wrapper)).toBe(true)
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
  })

  it('AC-7: 保存の応答が無ければ時間切れで中断し、確認を閉じて設定を取り直す', async () => {
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    await flip(wrapper)
    routes[PUT_SETTINGS] = () => new Promise(() => {})
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      void wrapper.get(ACCEPT).trigger('click')
      await vi.advanceTimersByTimeAsync(14_999)
      const signal = calls('PUT', '/teams/s/service-records/settings')[0]![1]!.signal
      expect(signal?.aborted).toBe(false)
      expect(wrapper.find(CONFIRM).exists()).toBe(true)
      expect(settingsGets()).toBe(1)
      await vi.advanceTimersByTimeAsync(1)
      await vi.advanceTimersByTimeAsync(100)
      expect(signal?.aborted).toBe(true)
    } finally {
      vi.useRealTimers()
    }
    await flushPromises()
    expect(notify.error.mock.calls).toEqual([[shareText('ja', 'update_unconfirmed')]])
    expect(settingsGets()).toBe(2)
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    expect(isOn(wrapper)).toBe(false)
  })

  /** 保存は済んだのに、応答が失敗で届く（5xx・通信断・時間切れ）。 */
  const failAfterSaving = (error: unknown) => {
    const saveSettings = routes[PUT_SETTINGS] as (options?: Options) => unknown
    routes[PUT_SETTINGS] = async (options?: Options) => {
      saveSettings(options)
      throw error
    }
  }
  const lostResponses: [string, unknown][] = [
    ['500', fail(500)],
    ['通信断', new TypeError('Failed to fetch')],
    ['時間切れ', Object.assign(new Error('timeout'), { name: 'TimeoutError' })],
  ]

  it.each(lostResponses)('AC-7: %s で失敗しても保存が済んでいたら、設定を取り直して実際の値を出す', async (_label, error) => {
    serveSettings(false)
    failAfterSaving(error)
    const wrapper = await open(ServiceRecordsPage)
    await flip(wrapper)
    await accept(wrapper)
    expect(puts()).toEqual([{ isDashboardEnabled: true }])
    expect(calls('GET', '/teams/s/service-records/settings')).toHaveLength(2)
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    expect(isOn(wrapper)).toBe(true)
    expect(notify.error.mock.calls).toEqual([[shareText('ja', 'update_unconfirmed')]])
  })

  it('AC-7: 失敗の後の取り直しにも失敗したら、スイッチを出さず、失敗と再試行を出す', async () => {
    serveSettings(false)
    const readSettings = routes[GET_SETTINGS]
    failAfterSaving(fail(500))
    const wrapper = await open(ServiceRecordsPage)
    await flip(wrapper)
    routes[GET_SETTINGS] = fail(500)
    await accept(wrapper)
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    expect(wrapper.get(SHARE).text()).toContain(shareText('ja', 'load_failed'))
    routes[GET_SETTINGS] = readSettings
    await wrapper.get(SHARE).get('button').trigger('click')
    await flushPromises()
    expect(isOn(wrapper)).toBe(true)
  })

  it.each([
    ['成功したとき', undefined, false],
    ['拒否されたとき（4xx）', fail(403), true],
    ['5xx で設定を取り直したとき', fail(500), true],
  ])('フォーカス: 有効→無効の保存が%s、送信中も終わった後もスイッチから外れない', async (_label, failure, after) => {
    serveSettings(true)
    const saveSettings = routes[PUT_SETTINGS] as (options?: Options) => unknown
    let finish = () => {}
    routes[PUT_SETTINGS] = (options?: Options) => new Promise((resolve, reject) => {
      finish = () => (failure ? reject(failure) : resolve(saveSettings(options)))
    })
    const wrapper = await open(ServiceRecordsPage, {}, document.body)
    const input = () => switchInput(wrapper).element as HTMLInputElement
    input().focus()
    input().click()
    await flushPromises()
    // 送信中: disabled にするとブラウザはフォーカスを外すので、使えないことは aria と表示で伝える
    expect(input().disabled).toBe(false)
    expect(input().getAttribute('aria-disabled')).toBe('true')
    expect(wrapper.find('[data-testid="service-record-share-saving"]').exists()).toBe(true)
    expect(document.activeElement).toBe(input())
    input().click()
    await flushPromises()
    expect(puts()).toHaveLength(1)
    expect(isOn(wrapper)).toBe(false)
    expect(input().checked).toBe(false)
    finish()
    await flushPromises()
    expect(isOn(wrapper)).toBe(after)
    expect(input().checked).toBe(after)
    expect(input().getAttribute('aria-disabled')).not.toBe('true')
    expect(wrapper.find('[data-testid="service-record-share-saving"]').exists()).toBe(false)
    expect(document.activeElement).toBe(input())
    wrapper.unmount()
  })

  it('フォーカス: 設定を取り直す間に利用者が別の場所へ移っていたら、スイッチへ引き戻さない', async () => {
    serveSettings(true)
    const readSettings = routes[GET_SETTINGS] as () => unknown
    routes[PUT_SETTINGS] = fail(500)
    const wrapper = await open(ServiceRecordsPage, {}, document.body)
    let release = () => {}
    routes[GET_SETTINGS] = () => new Promise((resolve) => { release = () => resolve(readSettings()) })
    ;(switchInput(wrapper).element as HTMLInputElement).focus()
    await flip(wrapper)
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    const elsewhere = button(wrapper, '記録を追加')!.element as HTMLButtonElement
    elsewhere.focus()
    release()
    await flushPromises()
    expect(isOn(wrapper)).toBe(true)
    expect(document.activeElement).toBe(elsewhere)
    wrapper.unmount()
  })

  /** タブの表示・非表示の切り替え。 */
  const switchTab = async (state: 'visible' | 'hidden') => {
    const spy = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue(state)
    document.dispatchEvent(new Event('visibilitychange'))
    spy.mockRestore()
    await flushPromises()
  }
  const settingsGets = () => calls('GET', '/teams/s/service-records/settings').length
  const listGets = () => calls('GET', '/teams/s/service-records').length
  const answer = (isDashboardEnabled: boolean) => ({ data: { ...serviceRecordSettingsWire, isDashboardEnabled } })
  /** 次の設定の取得を保留する。返した関数で応答（または失敗）を届ける。 */
  const holdSettings = () => {
    let settle = (_: unknown) => {}
    routes[GET_SETTINGS] = () => new Promise((resolve, reject) => {
      settle = value => (isFailure(value) ? reject(value) : resolve(value))
    })
    return async (value: unknown) => {
      settle(value)
      await flushPromises()
    }
  }

  it('別のタブ: 戻ってきたら設定を取り直して今の値を出す。隠れるときは取り直さない', async () => {
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    serveSettings(true)
    await switchTab('hidden')
    expect(settingsGets()).toBe(1)
    await switchTab('visible')
    expect(settingsGets()).toBe(2)
    expect(isOn(wrapper)).toBe(true)
    // 管理者の一覧は共有設定で変わらない
    expect(listGets()).toBe(1)
  })

  it('別のタブ: 取り直す間は今の表示とフォーカスを保ち、失敗しても今の表示を残す', async () => {
    serveSettings(true)
    const wrapper = await open(ServiceRecordsPage, {}, document.body)
    const input = switchInput(wrapper).element as HTMLInputElement
    input.focus()
    const deliver = holdSettings()
    await switchTab('visible')
    expect(settingsGets()).toBe(2)
    expect(isOn(wrapper)).toBe(true)
    expect(document.activeElement).toBe(input)
    await deliver(fail(500))
    expect(switchInput(wrapper).element).toBe(input)
    expect(isOn(wrapper)).toBe(true)
    expect(document.activeElement).toBe(input)
    expect(wrapper.get(SHARE).text()).not.toContain(shareText('ja', 'load_failed'))
    wrapper.unmount()
  })

  it.each([403, 404])('別のタブ: 取り直しが %i なら共通の「見つかりません」へ渡す', async (status) => {
    await open(ServiceRecordsPage)
    routes[GET_SETTINGS] = fail(status)
    await switchTab('visible')
    expect(useScopeNotFound().notFound.value).toBe(true)
  })

  it('別のタブ: 設定を取れていなかった画面は、戻ってきたときに取れたら失敗の表示をやめる', async () => {
    routes[GET_SETTINGS] = fail(500)
    const wrapper = await open(ServiceRecordsPage)
    serveSettings(true)
    await switchTab('visible')
    expect(isOn(wrapper)).toBe(true)
    expect(wrapper.get(SHARE).text()).not.toContain(shareText('ja', 'load_failed'))
  })

  it('別のタブ: 確認を開いている間に有効だと分かったら、確認を閉じて有効を示す', async () => {
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    await flip(wrapper)
    expect(wrapper.find(CONFIRM).exists()).toBe(true)
    await switchTab('visible')
    expect(wrapper.find(CONFIRM).exists(), '無効のままなら確認は閉じない').toBe(true)
    serveSettings(true)
    await switchTab('visible')
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    expect(isOn(wrapper)).toBe(true)
    expect(puts()).toEqual([])
  })

  it('別のタブ: 自分の保存中は取り直さない', async () => {
    serveSettings(true)
    let finish = (_: unknown) => {}
    routes[PUT_SETTINGS] = () => new Promise((resolve) => { finish = resolve })
    const wrapper = await open(ServiceRecordsPage)
    await flip(wrapper)
    await switchTab('visible')
    finish(answer(false))
    await flushPromises()
    expect(settingsGets()).toBe(1)
    expect(isOn(wrapper)).toBe(false)
  })

  it.each(['保存中', '保存の後'])('別のタブ: 取り直しの応答が、後から始めた保存より遅れて%sに届いても、古い値で上書きしない', async (when) => {
    serveSettings(true)
    const wrapper = await open(ServiceRecordsPage)
    const deliver = holdSettings()
    await switchTab('visible')
    let finish = (_: unknown) => {}
    routes[PUT_SETTINGS] = () => new Promise((resolve) => { finish = resolve })
    await flip(wrapper)
    if (when === '保存中') await deliver(answer(true))
    finish(answer(false))
    await flushPromises()
    if (when === '保存の後') await deliver(answer(true))
    expect(settingsGets()).toBe(2)
    expect(isOn(wrapper)).toBe(false)
  })

  it('別のタブ: 一般メンバーの画面は、無効→有効で記録を出し、有効→無効で記録を残さず「共有されていません」を出す', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    routes[LIST] = page([])
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
    await switchTab('visible')
    expect(listGets(), '変わっていなければ一覧は取り直さない').toBe(1)

    serveSettings(true)
    routes[LIST] = page([serviceRecordWire])
    await switchTab('visible')
    expect(wrapper.text()).toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(false)

    serveSettings(false)
    routes[LIST] = page([])
    await switchTab('visible')
    expect(wrapper.text()).not.toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
  })

  // 無効と分かれば一覧は要らないので取り直さず、一覧の失敗ではなく「共有されていません」を出す（2026-12-29 仕様変更）
  it('別のタブ: 有効→無効なら、一覧を取れなくても前の記録を残さず「共有されていません」を出す', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    serveSettings(true)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.text()).toContain('カット・カラー')
    serveSettings(false)
    routes[LIST] = fail(500)
    await switchTab('visible')
    expect(wrapper.text()).not.toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
  })

  it('別のタブ: 先に始めた一覧の取得が、取り直しより遅れて届いても上書きしない', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    serveSettings(true)
    let deliverOld = (_: unknown) => {}
    routes[LIST] = new Promise((resolve) => { deliverOld = resolve })
    const wrapper = await open(ServiceRecordsPage)
    serveSettings(false)
    routes[LIST] = page([])
    await switchTab('visible')
    deliverOld(page([serviceRecordWire]))
    await flushPromises()
    expect(wrapper.text()).not.toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
  })

  it('別のタブ: 画面を離れたら取り直さず、離れた後に届いた応答で一覧も取り直さない', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    serveSettings(true)
    const wrapper = await open(ServiceRecordsPage)
    const deliver = holdSettings()
    await switchTab('visible')
    expect(settingsGets()).toBe(2)
    wrapper.unmount()
    await deliver(answer(false))
    await switchTab('visible')
    expect(settingsGets()).toBe(2)
    expect(listGets()).toBe(1)
  })

  it('別のタブ: 画面を開いてよいか決まる前は取り直さない', async () => {
    let open_ = (_: unknown) => {}
    const team = routes['GET /teams/s']
    routes['GET /teams/s'] = new Promise((resolve) => { open_ = resolve })
    const wrapper = await open(ServiceRecordsPage)
    await switchTab('visible')
    expect(settingsGets()).toBe(0)
    open_(team)
    await flushPromises()
    await flushPromises()
    expect(settingsGets()).toBe(1)
    expect(wrapper.find(TOGGLE).exists()).toBe(true)
  })

  it.each([['成功', false], ['失敗', true]])('入り直し: 保存中に離れて戻ると、その保存の%sを待ってから設定を取る', async (_label, failed) => {
    serveSettings(true)
    const saveSettings = routes[PUT_SETTINGS] as (options?: Options) => unknown
    let finish = () => {}
    routes[PUT_SETTINGS] = (options?: Options) => new Promise((resolve, reject) => {
      finish = () => (failed ? reject(fail(403)) : resolve(saveSettings(options)))
    })
    const first = await open(ServiceRecordsPage)
    await flip(first)
    first.unmount()
    const second = await open(ServiceRecordsPage)
    expect(settingsGets(), '保存の完了前に取ると、保存前の値が返る').toBe(1)
    expect(second.find(TOGGLE).exists()).toBe(false)
    expect(second.text(), '一覧は待たせない').toContain('カット・カラー')
    finish()
    await flushPromises()
    expect(settingsGets()).toBe(2)
    expect(isOn(second)).toBe(failed)
  })

  it('入り直し: 保存中でも別のチームの設定は待たせず、保存が終われば待ちは残らない', async () => {
    const { getSettings, updateSettings } = useServiceRecordApi()
    let finish = (_: unknown) => {}
    routes[PUT_SETTINGS] = new Promise((resolve) => { finish = resolve })
    routes['GET /teams/other/service-records/settings'] = answer(true)
    const writing = updateSettings('s', { isDashboardEnabled: true })
    const waiting = getSettings('s')
    expect(await getSettings('other')).toEqual(answer(true))
    expect(settingsGets()).toBe(0)
    finish(answer(true))
    await writing
    await waiting
    expect(settingsGets()).toBe(1)
    void getSettings('s')
    expect(settingsGets(), '待たずにすぐ送る').toBe(2)
  })

  describe('保存中のダイアログ（実部品）', () => {
    const escape = async () => {
      document.dispatchEvent(new KeyboardEvent('keydown', { code: 'Escape', key: 'Escape', bubbles: true }))
      await flushPromises()
    }
    const openReal = () => open(ServiceRecordsPage, {}, document.body, { transition: false })
    const dialog = () => document.body.querySelector<HTMLElement>('[role="dialog"]')
    const dialogButton = (label: string) => [...dialog()!.querySelectorAll('button')].find(b => b.textContent?.trim() === label)!
    const closeButton = () => dialog()!.querySelector('.p-dialog-close-button')
    const clickMask = async () => {
      const mask = dialog()!.parentElement!
      mask.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
      mask.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
      await flushPromises()
    }

    it('記録の登録: 保存中は Esc・×・背景で閉じず、入力も残る。失敗して戻れば Esc で閉じられる', async () => {
      let finish = (_: unknown) => {}
      routes['POST /teams/s/service-records'] = () => new Promise((_resolve, reject) => { finish = reject })
      const wrapper = await openReal()
      button(wrapper, '記録を追加')!.element.click()
      await flushPromises()
      expect(closeButton()).not.toBeNull()
      wrapper.findAllComponents({ name: 'Select' }).at(0)!.vm.$emit('update:modelValue', 10)
      const title = dialog()!.querySelector<HTMLInputElement>('#service-record-title')!
      title.value = 'カット'
      title.dispatchEvent(new Event('input', { bubbles: true }))
      await flushPromises()
      dialogButton('登録').click()
      await flushPromises()
      expect(calls('POST', '/teams/s/service-records')).toHaveLength(1)
      await escape()
      expect(dialog(), 'Esc').not.toBeNull()
      expect(closeButton(), '×').toBeNull()
      await clickMask()
      expect(dialog(), '背景').not.toBeNull()
      expect(dialog()!.querySelector<HTMLInputElement>('#service-record-title')!.value).toBe('カット')
      finish(fail(500))
      await flushPromises()
      expect(closeButton()).not.toBeNull()
      await escape()
      await vi.waitFor(() => expect(dialog()).toBeNull())
      wrapper.unmount()
    })

    it('共有設定の確認: 保存中は Esc・×・背景で閉じない', async () => {
      serveSettings(false)
      let finish = (_: unknown) => {}
      routes[PUT_SETTINGS] = () => new Promise((resolve) => { finish = resolve })
      const wrapper = await openReal()
      await flip(wrapper)
      dialogButton(shareText('ja', 'confirm_accept')).click()
      await flushPromises()
      expect(puts()).toHaveLength(1)
      await escape()
      expect(dialog(), 'Esc').not.toBeNull()
      expect(closeButton(), '×').toBeNull()
      await clickMask()
      expect(dialog(), '背景').not.toBeNull()
      finish(answer(true))
      await flushPromises()
      await vi.waitFor(() => expect(dialog()).toBeNull())
      expect(isOn(wrapper)).toBe(true)
      wrapper.unmount()
    })
  })

  it('スイッチの説明を aria-describedby で結ぶ', async () => {
    const wrapper = await open(ServiceRecordsPage)
    const id = switchInput(wrapper).attributes('aria-describedby')
    expect(id).toBeTruthy()
    expect(wrapper.get(`#${id}`).text()).toBe(shareText('ja', 'description'))
  })

  it('AC-7: 無効にする送信中にもう一度操作しても、二重に送らず確認も出さない', async () => {
    serveSettings(true)
    let finish = (_: unknown) => {}
    routes[PUT_SETTINGS] = new Promise((resolve) => { finish = resolve })
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(true)
    await flip(wrapper)
    await flip(wrapper)
    expect(puts()).toHaveLength(1)
    expect(wrapper.find(CONFIRM).exists()).toBe(false)
    routes[GET_SETTINGS] = { data: serviceRecordSettingsWire }
    finish({ data: serviceRecordSettingsWire })
    await flushPromises()
    expect(isOn(wrapper)).toBe(false)
  })

  it('AC-7: 有効にする送信中に確定をもう一度押しても、二重に送らない', async () => {
    serveSettings(false)
    let finish = (_: unknown) => {}
    routes[PUT_SETTINGS] = new Promise((resolve) => { finish = resolve })
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(true)
    await flip(wrapper)
    const button = wrapper.get(ACCEPT)
    // 描画の更新を待たずに続けて押す
    void button.trigger('click')
    void button.trigger('click')
    await flushPromises()
    expect(puts()).toHaveLength(1)
    // 保存中のままだと、次に開く画面が完了を待ち続ける
    finish(answer(true))
    await flushPromises()
  })

  it('AC-7: 設定の取得に失敗したら、区画に失敗と再試行を出してスイッチは出さず、一覧は使える。再試行でスイッチが出る', async () => {
    routes[GET_SETTINGS] = fail(500)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(true)
    expect(wrapper.get(SHARE).text()).toContain(shareText('ja', 'load_failed'))
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    expect(wrapper.text()).toContain('カット・カラー')
    serveSettings(true)
    await wrapper.get(SHARE).get('button').trigger('click')
    await flushPromises()
    expect(isOn(wrapper)).toBe(true)
    expect(wrapper.get(SHARE).text()).not.toContain(shareText('ja', 'load_failed'))
  })

  it('AC-8: 一般メンバーで共有が無効なら、記録の代わりに「共有されていません」を出す', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    routes[LIST] = page([])
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
    expect(wrapper.get(NOT_SHARED).text()).toContain(shareText('ja', 'not_shared'))
    expect(wrapper.text()).not.toContain('サービス履歴がありません')
  })

  it.each([
    ['一般メンバーで共有が有効なら', false, () => serveSettings(true)],
    ['一般メンバーで設定の取得に失敗したら（共有されていないと断定しない）', false, () => { routes[GET_SETTINGS] = fail(500) }],
    ['管理者なら共有が無効でも', true, () => serveSettings(false)],
  ])('AC-8: 記録が 0 件のとき、%s従来の空の表示を出す', async (_label, admin, arrange) => {
    routes['GET /teams/s/me/permissions'] = permissions(admin)
    routes[LIST] = page([])
    arrange()
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.text()).toContain('サービス履歴がありません')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(false)
  })

  it('AC-8: 権限の取得に失敗したら、共有が無効で 0 件でも「共有されていません」と断定せず、従来の空の表示を出す', async () => {
    routes['GET /teams/s/me/permissions'] = fail(500)
    routes[LIST] = page([])
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.text()).toContain('サービス履歴がありません')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(false)
  })

  /** 応答を保留し、呼ぶと返す。 */
  const hold = (key: string) => {
    const response = routes[key]
    let release = (_: unknown) => {}
    routes[key] = new Promise((resolve) => { release = resolve })
    return async () => {
      release(typeof response === 'function' ? response() : response)
      await flushPromises()
    }
  }

  it.each([
    ['一覧', LIST],
    ['権限', 'GET /teams/s/me/permissions'],
    ['設定', GET_SETTINGS],
  ])('読み込み中: 一般メンバーには、%sが届くまで 0 件の表示を出さず、届いたら「共有されていません」を出す', async (_label, key) => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    routes[LIST] = page([])
    serveSettings(false)
    const release = hold(key)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.text()).not.toContain('サービス履歴がありません')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'LoadingBounce' }).exists()).toBe(true)
    await release()
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
    expect(wrapper.findComponent({ name: 'LoadingBounce' }).exists()).toBe(false)
  })

  it('読み込み中: 管理者には、設定が届くまでスイッチを出さず、一覧は待たせない', async () => {
    serveSettings(true)
    const release = hold(GET_SETTINGS)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.find(SHARE).exists()).toBe(true)
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    expect(wrapper.text()).toContain('カット・カラー')
    await release()
    expect(isOn(wrapper)).toBe(true)
  })

  it('並行の取得: 有効時の記録が先に届き、設定が無効で届いたら、一般メンバーに記録を出さない。有効に戻れば取り直して出す', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    serveSettings(false)
    const release = hold(GET_SETTINGS)
    const wrapper = await open(ServiceRecordsPage)
    await release()
    expect(wrapper.text()).not.toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
    await switchTab('visible')
    expect(wrapper.text()).not.toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
    expect(listGets()).toBe(1)

    routes[LIST] = page([{ ...serviceRecordWire, title: '新しい記録' }])
    serveSettings(true)
    await switchTab('visible')
    expect(wrapper.text()).toContain('新しい記録')
    expect(wrapper.text()).not.toContain('カット・カラー')
    expect(listGets()).toBe(2)
  })

  it('並行の取得: 設定が無効で届いた後に、有効時の記録が届いても、一般メンバーに出さない', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    serveSettings(false)
    const release = hold(LIST)
    const wrapper = await open(ServiceRecordsPage)
    await release()
    expect(wrapper.text()).not.toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(true)
  })

  it.each(['一覧', '設定'])('並行の取得: 無効時の 0 件と有効の設定がそろったら（%sが後）、一般メンバーの一覧を 1 回だけ取り直す', async (last) => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    serveSettings(true)
    let first = true
    routes[LIST] = () => {
      const response = first ? page([]) : page([serviceRecordWire])
      first = false
      return response
    }
    const release = hold(last === '一覧' ? LIST : GET_SETTINGS)
    const wrapper = await open(ServiceRecordsPage)
    if (last === '一覧') {
      routes[LIST] = page([serviceRecordWire])
    }
    await release()
    await flushPromises()
    expect(wrapper.text()).toContain('カット・カラー')
    expect(listGets()).toBe(2)
  })

  it('並行の取得: 有効で本当に 0 件なら、取り直しは 1 回で止まる。タブに戻っても増えない', async () => {
    routes['GET /teams/s/me/permissions'] = permissions(false)
    routes[LIST] = page([])
    serveSettings(true)
    const wrapper = await open(ServiceRecordsPage)
    await flushPromises()
    expect(wrapper.text()).toContain('サービス履歴がありません')
    expect(listGets()).toBe(2)
    await switchTab('visible')
    expect(listGets()).toBe(2)
  })

  it('並行の取得: 権限の取得に失敗している人には、設定が無効でも届いた記録を消さない', async () => {
    routes['GET /teams/s/me/permissions'] = fail(500)
    serveSettings(false)
    const wrapper = await open(ServiceRecordsPage)
    await switchTab('visible')
    expect(wrapper.text()).toContain('カット・カラー')
    expect(wrapper.find(NOT_SHARED).exists()).toBe(false)
  })

  it.each([['管理者', true, 1], ['一般メンバー', false, 0]])('AC-8: %sに、リアクションのスイッチを出さない', async (_label, admin, switches) => {
    routes['GET /teams/s/me/permissions'] = permissions(admin)
    serveSettings(true)
    const wrapper = await open(ServiceRecordsPage)
    expect(wrapper.findAll('input[role="switch"]')).toHaveLength(switches)
    expect(wrapper.text()).not.toContain('リアクション')
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('文言: %s の辞書に共有設定の文言がすべてある', (locale) => {
    const keys = ['title', 'toggle', 'description', 'confirm_title', 'confirm_message', 'confirm_accept', 'enabled', 'disabled', 'update_failed', 'update_unconfirmed', 'load_failed', 'not_shared']
    expect(keys.filter(key => !lookupShareText(locale, key))).toEqual([])
    // 有効にすると何が見えるようになるか（過去の確定済みの記録・メモ・添付）を、確認の文に書く
    const words: Record<string, string[]> = {
      ja: ['過去', '確定', 'メモ', '添付'],
      en: ['past', 'confirmed', 'notes', 'attachments'],
      zh: ['过去', '已确认', '备注', '附件'],
      ko: ['과거', '확정', '메모', '첨부'],
      es: ['anteriores', 'confirmados', 'notas', 'adjuntos'],
      de: ['früheren', 'bestätigten', 'Notizen', 'Anhängen'],
    }
    for (const word of words[locale]!) expect(shareText(locale, 'confirm_message')).toContain(word)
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

  it('記録が無い指標は、平均も最高記録も 0 ではなく「—」を出す', async () => {
    routes['GET /teams/s/performance/stats'] = { data: { ...teamStatsWire, metrics: [{ ...metricWire, teamTotal: 0, teamAvg: 0, teamBest: null, recordCount: 0, ranking: [] }] } }
    const wrapper = await open(PerformancePage)
    expect(values(wrapper)).toEqual(['—', '—'])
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
