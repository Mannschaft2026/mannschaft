/**
 * チーム・組織の管理画面が BE の契約どおりに API を呼ぶことを、画面から useApi に渡る値まで通して確かめる。
 *
 * composable をモックすると URL・メソッド・body の食い違いを見逃すため、モックは API 境界（useApi）・通知・
 * 入口ガード（別の番人で検査する）だけにする。
 */
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DashboardPage from '~/pages/admin/dashboard.vue'
import ScheduleSettingsPage from '~/pages/admin/schedule-settings.vue'
import SnsSettingsPage from '~/pages/admin/sns-settings.vue'
import LineSettingsPage from '~/pages/admin/line-settings.vue'
import { useAdminDashboardApi } from '~/composables/useAdminDashboardApi'
import { useScheduleApi } from '~/composables/useScheduleApi'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const { api, notice } = vi.hoisted(() => ({
  api: vi.fn(),
  notice: { success: vi.fn(), error: vi.fn() },
}))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useAdminScopeGuard', () => () => ({ ready: ref(true) }))

type ApiOptions = { method?: string, body?: unknown, query?: unknown }

/** `METHOD URL` ごとの応答。未定義の呼び出しは空の一覧を返す。 */
let routes: Record<string, (options?: ApiOptions) => unknown>
const calls = () => api.mock.calls.map(([url, options]) => ({ url: url as string, ...(options as ApiOptions | undefined) }))
const callsOf = (method: string) => calls().filter((c) => (c.method ?? 'GET') === method)

function setRole(role: 'ADMIN' | 'DEPUTY_ADMIN') {
  useTeamStore().myTeams = [{ id: 7, slug: 'team-7', name: 'チーム', role }] as never
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 60_000)

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
  routes = {}
  api.mockImplementation(async (url: string, options?: ApiOptions) => {
    const handler = routes[`${options?.method ?? 'GET'} ${url}`]
    return handler ? handler(options) : { data: [] }
  })
  useScopeStore().setTeamScope(7, 'チーム')
  setRole('ADMIN')
})

describe('A. スケジュールのカテゴリ', () => {
  const own = { id: 11, name: '練習', color: '#3B82F6', scope: 'TEAM' }
  const parent = { id: 12, name: '組織行事', color: '#10B981', scope: 'ORGANIZATION' }

  it('useScheduleApi の更新・削除はチーム・組織共通の入口を PATCH / DELETE で呼ぶ', async () => {
    const { updateCategory, deleteCategory } = useScheduleApi()
    await updateCategory(11, { name: 'n', color: '#000000' })
    await deleteCategory(11)
    expect(api.mock.calls).toEqual([
      ['/api/v1/event-categories/11', { method: 'PATCH', body: { name: 'n', color: '#000000' } }],
      ['/api/v1/event-categories/11', { method: 'DELETE' }],
    ])
  })

  async function mountPage() {
    routes['GET /api/v1/teams/7/event-categories'] = () => ({ data: [own, parent] })
    const wrapper = await mountSuspended(ScheduleSettingsPage, { attachTo: document.body })
    await flushPromises()
    const row = (name: string) => wrapper.findAll('tbody tr').find((tr) => tr.text().includes(name))!
    const rowButton = (name: string, icon: string) => row(name).find(`.${icon}`).element.closest('button')!
    return { wrapper, row, rowButton }
  }

  it('画面の更新・削除は PATCH / DELETE /api/v1/event-categories/{id}', async () => {
    vi.stubGlobal('confirm', () => true)
    const { wrapper, rowButton } = await mountPage()
    rowButton('練習', 'pi-pencil').click()
    await flushPromises()
    const save = [...document.querySelectorAll<HTMLButtonElement>('.p-dialog button')].find((b) => b.textContent!.trim() === '保存')!
    save.click()
    await flushPromises()
    rowButton('練習', 'pi-trash').click()
    await flushPromises()
    expect(callsOf('PATCH')).toEqual([
      { url: '/api/v1/event-categories/11', method: 'PATCH', body: { name: '練習', color: '#3B82F6' } },
    ])
    expect(callsOf('DELETE')).toEqual([{ url: '/api/v1/event-categories/11', method: 'DELETE' }])
    expect(callsOf('PUT')).toEqual([])
    wrapper.unmount()
    vi.unstubAllGlobals()
  })

  it('画面のスコープと違うカテゴリ（親組織）は編集・削除できず、理由を示す', async () => {
    const { wrapper, row, rowButton } = await mountPage()
    expect(rowButton('組織行事', 'pi-pencil').disabled).toBe(true)
    expect(rowButton('組織行事', 'pi-trash').disabled).toBe(true)
    const reason = '組織のカテゴリです。組織の管理画面で変更できます'
    expect(rowButton('組織行事', 'pi-pencil').getAttribute('aria-label')).toBe(`編集: ${reason}`)
    expect(rowButton('組織行事', 'pi-trash').getAttribute('aria-label')).toBe(`削除: ${reason}`)
    expect(row('組織行事').find('[title*="組織の管理画面で変更できます"]').exists()).toBe(true)
    expect(rowButton('練習', 'pi-pencil').disabled).toBe(false)
    expect(rowButton('練習', 'pi-trash').disabled).toBe(false)
    wrapper.unmount()
  })
})

describe('B. 管理者ダッシュボード', () => {
  const DASHBOARD = 'GET /api/v1/admin/dashboard'
  const MODULES = 'GET /api/v1/teams/7/modules/catalog'
  const summary = { totalMembers: 12, activeMembers: 8, pendingFeedbacks: 3, openReports: 2, upcomingSchedules: 5 }
  const item = (moduleId: number, name: string, slug: string, extra: object = {}) =>
    ({ moduleId, name, slug, isEnabled: true, levelAvailable: true, requiresPaidPlan: false, ...extra })
  const catalog = (modules: object[], extra: object = {}) =>
    ({ data: { modules, planLimit: 10, enabledCount: 1, hasPaidPlan: false, ...extra } })

  beforeEach(() => {
    routes[DASHBOARD] = () => ({ data: summary })
    routes[MODULES] = () => catalog([item(4, '決済', 'payment')])
  })

  it.each([
    ['team', 'TEAM'],
    ['organization', 'ORGANIZATION'],
  ] as const)('getDashboard(%s) は /api/v1/admin/dashboard を scopeType・数値 scopeId 付きで呼ぶ', async (type, scopeType) => {
    await useAdminDashboardApi().getDashboard(type, '7')
    expect(api.mock.calls).toEqual([['/api/v1/admin/dashboard', { query: { scopeType, scopeId: 7 } }]])
  })

  async function mountPage() {
    const wrapper = await mountSuspended(DashboardPage, { attachTo: document.body })
    await flushPromises()
    const openModules = async () => {
      await wrapper.findAll('[role="tab"]')[1]!.trigger('click')
      await flushPromises()
    }
    return { wrapper, openModules }
  }
  const switchOf = (wrapper: Awaited<ReturnType<typeof mountPage>>['wrapper']) => wrapper.find('input[role="switch"]')

  it('5項目に表示名を付けて値を出し、API のキー名は出さない', async () => {
    const { wrapper } = await mountPage()
    const card = (key: string) => wrapper.find(`[data-testid="dashboard-summary-${key}"]`).text()
    expect(card('totalMembers')).toBe('メンバー数12')
    expect(card('activeMembers')).toBe('直近30日に利用したメンバー8')
    expect(card('pendingFeedbacks')).toBe('未対応のフィードバック3')
    expect(card('openReports')).toBe('未対応の通報2')
    expect(card('upcomingSchedules')).toBe('今後の予定5')
    for (const key of Object.keys(summary)) expect(wrapper.text()).not.toContain(key)
  })

  it('openReports が無い応答（閉鎖中）では通報のカードを出さない', async () => {
    const closed = Object.fromEntries(Object.entries(summary).filter(([key]) => key !== 'openReports'))
    routes[DASHBOARD] = () => ({ data: closed })
    const { wrapper } = await mountPage()
    expect(wrapper.find('[data-testid="dashboard-summary-openReports"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="dashboard-summary-totalMembers"]').exists()).toBe(true)
  })

  it('集計の取得に失敗してもモジュール一覧は出し、概要タブに失敗を示して通知する', async () => {
    routes[DASHBOARD] = () => { throw new Error('x') }
    const { wrapper, openModules } = await mountPage()
    expect(wrapper.find('[data-testid="dashboard-summary-error"]').text()).toContain('集計の取得に失敗しました')
    expect(notice.error.mock.calls).toEqual([['集計の取得に失敗しました']])
    await openModules()
    expect(wrapper.text()).toContain('決済')
  })

  it('モジュール一覧の取得に失敗しても集計は出し、モジュールタブに失敗を示して通知する', async () => {
    routes[MODULES] = () => { throw new Error('x') }
    const { wrapper, openModules } = await mountPage()
    expect(wrapper.find('[data-testid="dashboard-summary-totalMembers"]').text()).toContain('12')
    expect(notice.error.mock.calls).toEqual([['モジュール一覧の取得に失敗しました']])
    await openModules()
    expect(wrapper.find('[data-testid="dashboard-modules-error"]').text()).toContain('モジュール一覧の取得に失敗しました')
  })

  it('スコープを切り替えた後に届いた古い応答で上書きしない', async () => {
    let release!: (value: unknown) => void
    routes[DASHBOARD] = (options) => (options!.query as { scopeId: number }).scopeId === 7
      ? new Promise((resolve) => { release = resolve })
      : { data: { ...summary, totalMembers: 99 } }
    routes['GET /api/v1/teams/8/modules/catalog'] = () => catalog([])
    const { wrapper } = await mountPage()
    useScopeStore().setTeamScope(8, '別チーム')
    await flushPromises()
    release({ data: summary })
    await flushPromises()
    expect(wrapper.find('[data-testid="dashboard-summary-totalMembers"]').text()).toBe('メンバー数99')
  })

  it('ADMIN はモジュールを切り替えられる', async () => {
    const { wrapper, openModules } = await mountPage()
    await openModules()
    expect(switchOf(wrapper).attributes('disabled')).toBeUndefined()
    await switchOf(wrapper).trigger('change')
    await flushPromises()
    expect(callsOf('PATCH')).toEqual([
      { url: '/api/v1/teams/7/modules/4/toggle', method: 'PATCH', body: { moduleId: 4, enabled: false } },
    ])
  })

  it('選択式のカタログだけを読み、常時有効を含むモジュール一覧（/modules）は呼ばない', async () => {
    routes['GET /api/v1/teams/7/modules'] = () => ({
      data: [{ moduleId: 1, moduleName: 'ダッシュボード', moduleSlug: 'dashboard', isEnabled: true }],
    })
    const { wrapper, openModules } = await mountPage()
    await openModules()
    expect(calls().map((c) => c.url)).toContain('/api/v1/teams/7/modules/catalog')
    expect(calls().map((c) => c.url)).not.toContain('/api/v1/teams/7/modules')
    expect(wrapper.find('[data-testid="dashboard-module-1"]').exists()).toBe(false)
    expect(wrapper.findAll('input[role="switch"]')).toHaveLength(1)
  })

  it('上限到達・有料プラン限定・レベル対象外のモジュールは切り替えられない', async () => {
    routes[MODULES] = () => catalog([
      item(4, '決済', 'payment'),
      item(5, '上限', 'a', { isEnabled: false }),
      item(6, '有料', 'b', { requiresPaidPlan: true }),
      item(7, '対象外', 'c', { levelAvailable: false }),
    ], { planLimit: 1 })
    const { wrapper, openModules } = await mountPage()
    await openModules()
    expect(wrapper.findAll('input[role="switch"]').map((s) => s.attributes('disabled') !== undefined))
      .toEqual([false, true, true, true])
    // 切り替えられない理由は機能ごとにバッジで示す（切り替えられる機能には出さない）
    expect(wrapper.findAll('[data-testid^="module-disabled-badge-"]').map((b) => [b.attributes('data-testid'), b.text()]))
      .toEqual([
        ['module-disabled-badge-5', '上限（1）に達しています'],
        ['module-disabled-badge-6', '有料プラン'],
        ['module-disabled-badge-7', 'このレベルでは利用できません'],
      ])
  })

  it('理由バッジは機能名の下に置き、行の横並びにしない（スマホ幅で名前を潰さない）', async () => {
    routes[MODULES] = () => catalog([item(6, '有料', 'b', { requiresPaidPlan: true })])
    const { wrapper, openModules } = await mountPage()
    await openModules()
    const row = wrapper.get('[data-testid="module-row-6"]')
    const name = row.get('[data-testid="dashboard-module-6"]')
    const badge = row.get('[data-testid="module-disabled-badge-6"]')
    const column = name.element.parentElement!
    expect(badge.element.parentElement).toBe(column)
    expect(column).not.toBe(row.element)
    expect([...column.classList]).toEqual(expect.arrayContaining(['min-w-0', 'flex-1']))
    expect(name.classes()).toContain('break-words')
    expect(badge.classes()).toEqual(expect.arrayContaining(['mt-1', 'inline-block']))
    expect(row.findAll('input[role="switch"]')).toHaveLength(1)
  })

  it('切り替えに成功すると有効数を数え直し、上限に達したモジュールは操作できなくなる', async () => {
    routes[MODULES] = () => catalog([item(4, '決済', 'payment', { isEnabled: false }), item(5, '上限', 'a', { isEnabled: false })],
      { planLimit: 1, enabledCount: 0 })
    const { wrapper, openModules } = await mountPage()
    await openModules()
    const switches = () => wrapper.findAll('input[role="switch"]')
    await switches()[0]!.trigger('change')
    await flushPromises()
    expect(switches()[1]!.attributes('disabled')).toBeDefined()
    expect(switches()[0]!.attributes('disabled')).toBeUndefined()
  })

  it('切り替えの応答を待つ間はそのスイッチを操作できない', async () => {
    let release!: (value: unknown) => void
    routes['PATCH /api/v1/teams/7/modules/4/toggle'] = () => new Promise((resolve) => { release = resolve })
    const { wrapper, openModules } = await mountPage()
    await openModules()
    await switchOf(wrapper).trigger('change')
    await flushPromises()
    expect(switchOf(wrapper).attributes('disabled')).toBeDefined()
    release({})
    await flushPromises()
    expect(switchOf(wrapper).attributes('disabled')).toBeUndefined()
  })

  it.each([
    ['無効化', true, 1],
    ['有効化', false, 0],
  ] as const)('%sに失敗したらスイッチを元へ戻し、もう一度押すと同じ値を送り直す。有効数は成功したときだけ変わる', async (_name, before, enabledCount) => {
    routes[MODULES] = () => catalog([item(4, '決済', 'payment', { isEnabled: before }), item(5, '別', 'a', { isEnabled: false })],
      { planLimit: 1, enabledCount })
    let settle!: { resolve: (value: unknown) => void, reject: (reason: unknown) => void }
    routes['PATCH /api/v1/teams/7/modules/4/toggle'] = () => new Promise((resolve, reject) => { settle = { resolve, reject } })
    const { wrapper, openModules } = await mountPage()
    await openModules()
    const target = () => wrapper.findAll<HTMLInputElement>('input[role="switch"]')[0]!
    const shown = () => [target().element.checked, target().attributes('aria-checked')]
    // 上限1なので、もう一方を操作できるかどうかが有効数を表す
    const otherLocked = () => wrapper.findAll('input[role="switch"]')[1]!.attributes('disabled') !== undefined

    target().element.click()
    await flushPromises()
    expect(shown()).toEqual([!before, String(!before)])
    expect(wrapper.find('[data-testid="module-disabled-badge-4"]').exists()).toBe(false)
    settle.reject(new Error('x'))
    await flushPromises()
    expect(shown()).toEqual([before, String(before)])
    expect(otherLocked()).toBe(before)
    expect(notice.error).toHaveBeenCalledOnce()

    target().element.click()
    await flushPromises()
    settle.resolve({})
    await flushPromises()
    expect(callsOf('PATCH').map((c) => c.body)).toEqual([
      { moduleId: 4, enabled: !before },
      { moduleId: 4, enabled: !before },
    ])
    expect(shown()).toEqual([!before, String(!before)])
    expect(otherLocked()).toBe(!before)
  })

  it('DEPUTY_ADMIN はスイッチが disabled で、理由を示す', async () => {
    setRole('DEPUTY_ADMIN')
    const { wrapper, openModules } = await mountPage()
    await openModules()
    expect(switchOf(wrapper).attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('モジュールを切り替えられるのは管理者のみです')
  })

  it('モジュール名は表示言語の名前にし、ID の行は出さない', async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('en')
    try {
      const { wrapper, openModules } = await mountPage()
      await openModules()
      expect(wrapper.find('[data-testid="dashboard-module-4"]').text()).toBe('Payments')
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 60_000)
})

describe('C. SNS のプラットフォーム', () => {
  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('%s の SNS 設定の説明は Instagram だけを挙げる', (lang) => {
    // import した JSON は i18n のビルドで AST になるため、ファイルを直接読む
    const path = resolve(process.cwd(), `app/locales/${lang}/common.json`)
    const subtitle: string = JSON.parse(readFileSync(path, 'utf-8')).integrationSettings.snsSubtitle
    expect(subtitle).toContain('Instagram')
    expect(subtitle).not.toMatch(/(?<![A-Za-z])X(?![A-Za-z])/)
  })

  it('選択肢は Instagram だけ', async () => {
    const wrapper = await mountSuspended(SnsSettingsPage, { attachTo: document.body })
    await flushPromises()
    await wrapper.findAll('button').find((b) => b.text() === 'アカウントを追加')!.trigger('click')
    await flushPromises()
    expect(wrapper.findComponent({ name: 'Select' }).props('options')).toEqual([{ label: 'Instagram', value: 'INSTAGRAM' }])
    wrapper.unmount()
  })
})

describe('D. LINE 設定', () => {
  const URL = '/api/v1/teams/7/line/config'
  const WEBHOOK_URL = 'https://app.example.com/api/v1/line/webhook/abc123'
  const config = { id: 1, channelId: '123', webhookUrl: WEBHOOK_URL, botUserId: null, isActive: true, notificationEnabled: true }
  const NOT_YET = 'Webhook URL は、保存すると自動で作られてここに表示されます。'

  async function mountPage(configured: boolean) {
    routes[`GET ${URL}`] = () => {
      if (configured) return { data: config }
      throw new Error('404')
    }
    const wrapper = await mountSuspended(LineSettingsPage)
    await flushPromises()
    const inputs = () => wrapper.findAll('input').filter((i) => i.attributes('role') !== 'switch' && i.attributes('readonly') === undefined)
    const button = (name: string) => wrapper.findAll('button').find((b) => b.text() === name)
    const saveButton = () => button('保存')!
    const label = (name: string) => wrapper.findAll('label').find((l) => l.text().startsWith(name))!.text().replace(/\s+/g, ' ')
    const webhookUrl = () => wrapper.find<HTMLInputElement>('[data-testid="line-webhook-url"]')
    return { wrapper, inputs, button, saveButton, label, webhookUrl }
  }

  it('新規作成は3欄がすべて必須で、そろうまで保存できない', async () => {
    const { inputs, saveButton, label } = await mountPage(false)
    for (const name of ['Channel ID', 'Channel Secret', 'Channel Access Token']) {
      expect(label(name)).toBe(`${name} *`)
    }
    const values = ['123', 'secret', 'token']
    expect(inputs()).toHaveLength(values.length)
    for (let skipped = 0; skipped < values.length; skipped++) {
      for (const [i, input] of inputs().entries()) await input.setValue(i === skipped ? '' : values[i]!)
      expect(saveButton().attributes('disabled'), `欄 ${skipped} が空`).toBeDefined()
    }
    for (const [i, input] of inputs().entries()) await input.setValue(values[i]!)
    expect(saveButton().attributes('disabled')).toBeUndefined()
    routes[`POST ${URL}`] = () => ({ data: config })
    await saveButton().trigger('click')
    await flushPromises()
    expect(callsOf('POST')).toEqual([{
      url: URL,
      method: 'POST',
      body: { channelId: '123', channelSecret: 'secret', channelAccessToken: 'token', notificationEnabled: true },
    }])
  })

  it('未設定では Webhook URL の案内だけを出し、作成に成功したら再取得なしで URL を表示する', async () => {
    const { wrapper, inputs, saveButton, webhookUrl } = await mountPage(false)
    expect(wrapper.text()).toContain(NOT_YET)
    expect(webhookUrl().exists()).toBe(false)

    routes[`POST ${URL}`] = () => ({ data: config })
    for (const input of inputs()) await input.setValue('123')
    await saveButton().trigger('click')
    await flushPromises()

    expect(callsOf('GET').filter((c) => c.url === URL)).toHaveLength(1)
    expect(webhookUrl().element.value).toBe(WEBHOOK_URL)
    expect(wrapper.text()).not.toContain(NOT_YET)
    expect(inputs().map((i) => i.element.value)).toEqual(['123', '', ''])
  })

  it('設定済みなら Webhook URL を読み取り専用で表示し、コピーの成功・失敗を知らせる', async () => {
    const { wrapper, button, webhookUrl } = await mountPage(true)
    expect(webhookUrl().element.value).toBe(WEBHOOK_URL)
    expect(webhookUrl().attributes('readonly')).toBeDefined()
    expect(wrapper.text()).toContain('LINE Developers の Webhook URL に設定してください。')

    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } })
    try {
      await button('コピー')!.trigger('click')
      await flushPromises()
      expect(writeText).toHaveBeenCalledExactlyOnceWith(WEBHOOK_URL)
      expect(notice.success).toHaveBeenCalledExactlyOnceWith('Webhook URL をコピーしました')

      writeText.mockRejectedValue(new Error('denied'))
      await button('コピー')!.trigger('click')
      await flushPromises()
      expect(notice.error).toHaveBeenCalledExactlyOnceWith('コピーできませんでした')
      expect(notice.success).toHaveBeenCalledOnce()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('更新は空欄の秘密情報を送らない', async () => {
    const { inputs, saveButton, label } = await mountPage(true)
    routes[`PUT ${URL}`] = () => ({ data: { ...config, channelId: '456' } })
    for (const name of ['Channel Secret', 'Channel Access Token']) {
      expect(label(name)).toBe(`${name} （変更する場合のみ入力）`)
    }
    await inputs()[0]!.setValue('456')
    await saveButton().trigger('click')
    await flushPromises()
    const [put] = callsOf('PUT')
    // JSON にしたときに残るキー（undefined は送られない）
    expect(JSON.parse(JSON.stringify(put!.body))).toEqual({ channelId: '456', notificationEnabled: true })
  })

  it('設定済みは、保存済みの内容から変わったときだけ保存できる', async () => {
    const { wrapper, inputs, saveButton } = await mountPage(true)
    const canSave = () => saveButton().attributes('disabled') === undefined
    expect(canSave()).toBe(false)
    for (const [i, value] of ['456', 'secret', 'token'].entries()) {
      const saved = inputs()[i]!.element.value
      await inputs()[i]!.setValue(value)
      expect(canSave(), `欄 ${i} を変更`).toBe(true)
      await inputs()[i]!.setValue(` ${saved} `)
      expect(canSave(), `欄 ${i} を戻す`).toBe(false)
    }
    await wrapper.find('input[role="switch"]').trigger('change')
    expect(canSave()).toBe(true)
    await wrapper.find('input[role="switch"]').trigger('change')
    expect(canSave()).toBe(false)
  })

  it.each([
    ['作成', false, 'POST'],
    ['更新', true, 'PUT'],
  ] as const)('%s: 応答をまたいで連打しても1回だけ送り、通知も1回', async (_name, configured, method) => {
    const { inputs, saveButton } = await mountPage(configured)
    let release!: (value: unknown) => void
    routes[`${method} ${URL}`] = () => new Promise((resolve) => { release = resolve })
    for (const input of inputs()) await input.setValue('456')
    const element = saveButton().element as HTMLButtonElement
    for (let i = 0; i < 3; i++) element.click()
    await flushPromises()
    release({ data: { ...config, channelId: '456' } })
    await flushPromises()
    for (let i = 0; i < 3; i++) {
      element.click()
      await flushPromises()
    }
    expect([...callsOf('POST'), ...callsOf('PUT')]).toHaveLength(1)
    expect(notice.success).toHaveBeenCalledExactlyOnceWith('LINE設定を保存しました')
  })

  it.each([
    ['作成', false, 'POST'],
    ['更新', true, 'PUT'],
  ] as const)('%s: 貼り付けた値の前後の空白を落として送る', async (_name, configured, method) => {
    const { inputs, saveButton } = await mountPage(configured)
    routes[`${method} ${URL}`] = () => ({ data: config })
    for (const [i, value] of [' 456 ', '\tsecret ', ' token　'].entries()) await inputs()[i]!.setValue(value)
    await saveButton().trigger('click')
    await flushPromises()
    expect(callsOf(method).map((c) => c.body)).toEqual([
      { channelId: '456', channelSecret: 'secret', channelAccessToken: 'token', notificationEnabled: true },
    ])
  })

  it('空白だけの入力では、作成も更新も保存できない', async () => {
    for (const configured of [false, true]) {
      const { inputs, saveButton } = await mountPage(configured)
      if (configured) {
        await inputs()[1]!.setValue('  ')
        expect(saveButton().attributes('disabled')).toBeDefined()
      }
      for (const input of inputs()) await input.setValue('  ')
      expect(saveButton().attributes('disabled')).toBeDefined()
    }
  })

  it('保存に失敗したら入力と URL が残り、もう一度保存できる', async () => {
    const { inputs, saveButton, webhookUrl } = await mountPage(true)
    routes[`PUT ${URL}`] = () => { throw new Error('x') }
    const values = ['456', 'secret', 'token']
    for (const [i, input] of inputs().entries()) await input.setValue(values[i]!)
    await saveButton().trigger('click')
    await flushPromises()
    expect(notice.error).toHaveBeenCalledExactlyOnceWith('保存に失敗しました')
    expect(inputs().map((i) => i.element.value)).toEqual(values)
    expect(webhookUrl().element.value).toBe(WEBHOOK_URL)
    routes[`PUT ${URL}`] = () => ({ data: { ...config, channelId: '456' } })
    await saveButton().trigger('click')
    await flushPromises()
    expect(callsOf('PUT')).toHaveLength(2)
    expect(notice.success).toHaveBeenCalledOnce()
  })

  it.each([
    ['保存', 'PUT', '削除'],
    ['削除', 'DELETE', '保存'],
  ] as const)('%s中は入力欄と「もう一方のボタン」が無効になり、失敗したら戻る', async (action, method, other) => {
    vi.stubGlobal('confirm', () => true)
    try {
      const { wrapper, inputs, button } = await mountPage(true)
      let fail!: (reason: unknown) => void
      routes[`${method} ${URL}`] = () => new Promise((_resolve, reject) => { fail = reject })
      await inputs()[0]!.setValue('456')
      const fields = () => [...inputs(), wrapper.find('input[role="switch"]')].map((i) => i.attributes('disabled') !== undefined)
      await button(action)!.trigger('click')
      await flushPromises()
      expect(fields()).toEqual([true, true, true, true])
      expect(button(other)!.attributes('disabled')).toBeDefined()
      fail(new Error('x'))
      await flushPromises()
      expect(fields()).toEqual([false, false, false, false])
      expect(button(other)!.attributes('disabled')).toBeUndefined()
      expect(inputs()[0]!.element.value).toBe('456')
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('削除すると Webhook URL と入力が消え、未設定の案内に戻る', async () => {
    vi.stubGlobal('confirm', () => true)
    try {
      const { wrapper, inputs, button, webhookUrl } = await mountPage(true)
      await button('削除')!.trigger('click')
      await flushPromises()
      expect(callsOf('DELETE').map((c) => c.url)).toEqual([URL])
      expect(webhookUrl().exists()).toBe(false)
      expect(wrapper.text()).toContain(NOT_YET)
      expect(inputs().map((i) => i.element.value)).toEqual(['', '', ''])
      expect(button('削除')).toBeUndefined()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('navigator.clipboard が無い環境（HTTP など）ではコピーの失敗を知らせる', async () => {
    const { button } = await mountPage(true)
    vi.stubGlobal('navigator', { ...navigator, clipboard: undefined })
    try {
      await button('コピー')!.trigger('click')
      await flushPromises()
      expect(notice.error).toHaveBeenCalledExactlyOnceWith('コピーできませんでした')
      expect(notice.success).not.toHaveBeenCalled()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('更新で Channel ID を空にすると保存できない', async () => {
    const { inputs, saveButton } = await mountPage(true)
    await inputs()[0]!.setValue('')
    expect(saveButton().attributes('disabled')).toBeDefined()
  })
})

describe('E. 保存ボタンの連打', () => {
  const dialogSave = () => [...document.querySelectorAll<HTMLButtonElement>('.p-dialog button')]
    .find((b) => b.textContent!.trim() === '保存')!
  const openDialog = async (wrapper: Awaited<ReturnType<typeof mountSuspended>>, label: string) => {
    await wrapper.findAll('button').find((b: DOMWrapper<Element>) => b.text() === label)!.trigger('click')
    await flushPromises()
    const input = document.querySelector<HTMLInputElement>('.p-dialog input[type="text"]')!
    input.value = 'name'
    input.dispatchEvent(new Event('input'))
    await flushPromises()
  }

  it.each([
    ['スケジュールのカテゴリ', 'POST /api/v1/teams/7/event-categories', async () => {
      const wrapper = await mountSuspended(ScheduleSettingsPage, { attachTo: document.body })
      await flushPromises()
      await openDialog(wrapper, 'カテゴリを追加')
      return { wrapper, saveButton: dialogSave }
    }],
    ['SNS', 'POST /api/v1/teams/7/sns/feeds', async () => {
      const wrapper = await mountSuspended(SnsSettingsPage, { attachTo: document.body })
      await flushPromises()
      await openDialog(wrapper, 'アカウントを追加')
      return { wrapper, saveButton: dialogSave }
    }],
    ['LINE', 'POST /api/v1/teams/7/line/config', async () => {
      routes['GET /api/v1/teams/7/line/config'] = () => { throw new Error('404') }
      const wrapper = await mountSuspended(LineSettingsPage, { attachTo: document.body })
      await flushPromises()
      for (const input of wrapper.findAll('input:not([role="switch"]):not([readonly])')) await input.setValue('123')
      const saveButton = () => wrapper.findAll('button').find((b) => b.text() === '保存')!.element as HTMLButtonElement
      return { wrapper, saveButton }
    }],
  ] as const)('%s: 応答を待つ間の連打は1回だけ送り、失敗後はもう一度保存できる', async (_name, route, mountForm) => {
    let fail!: (reason: unknown) => void
    routes[route] = () => new Promise((_resolve, reject) => { fail = reject })
    const { wrapper, saveButton } = await mountForm()

    // 描画更新を挟まない（同じ tick の）連打
    for (let i = 0; i < 8; i++) saveButton().click()
    await flushPromises()
    expect(callsOf('POST')).toHaveLength(1)

    fail(new Error('x'))
    await flushPromises()
    saveButton().click()
    await flushPromises()
    expect(callsOf('POST')).toHaveLength(2)
    fail(new Error('x'))
    await flushPromises()
    wrapper.unmount()
  })
})

describe('F. 保存成功後に閉じかけのダイアログで保存ボタンを押す', () => {
  it.each([
    ['スケジュールのカテゴリ', 'POST /api/v1/teams/7/event-categories', ScheduleSettingsPage, 'カテゴリを追加'],
    ['SNS', 'POST /api/v1/teams/7/sns/feeds', SnsSettingsPage, 'アカウントを追加'],
  ] as const)('%s: もう一度は送らない', async (_name, route, page, addLabel) => {
    routes[route] = () => ({ data: {} })
    const wrapper = await mountSuspended(page, { attachTo: document.body })
    await flushPromises()
    await wrapper.findAll('button').find((b) => b.text() === addLabel)!.trigger('click')
    await flushPromises()
    const input = document.querySelector<HTMLInputElement>('.p-dialog input[type="text"]')!
    input.value = 'name'
    input.dispatchEvent(new Event('input'))
    await flushPromises()
    const save = [...document.querySelectorAll<HTMLButtonElement>('.p-dialog button')]
      .find((b) => b.textContent!.trim() === '保存')!

    save.click()
    await flushPromises()
    expect(wrapper.findComponent({ name: 'Dialog' }).props('visible')).toBe(false)
    save.click()
    await flushPromises()
    expect(callsOf('POST')).toHaveLength(1)
    wrapper.unmount()
  })
})

const CATEGORY = { id: 11, name: '練習', color: '#3B82F6', scope: 'TEAM' }
const FEED = { id: 21, provider: 'INSTAGRAM', accountUsername: 'club', displayCount: 6, isActive: true }
const LINE_CONFIG = { id: 1, channelId: '123', webhookUrl: 'https://app.example.com/w', notificationEnabled: true }
const LIST_PAGES = [
  { name: 'スケジュールのカテゴリ', page: ScheduleSettingsPage, list: '/event-categories', item: CATEGORY, addLabel: 'カテゴリを追加' },
  { name: 'SNS', page: SnsSettingsPage, list: '/sns/feeds', item: FEED, addLabel: 'アカウントを追加' },
]

describe('G. 保存中のダイアログ', () => {
  it.each(LIST_PAGES)('$name: 保存の応答を待つ間は閉じられず、失敗したら入力を残して閉じられるようになる', async ({ page, list, addLabel }) => {
    let fail!: (reason: unknown) => void
    routes[`POST /api/v1/teams/7${list}`] = () => new Promise((_resolve, reject) => { fail = reject })
    // Dialog は Transition の enter で Esc を受け付け始めるので、Transition も実物にする
    const wrapper = await mountSuspended(page, { attachTo: document.body, global: { stubs: { transition: false } } })
    await flushPromises()
    await wrapper.findAll('button').find((b) => b.text() === addLabel)!.trigger('click')
    await flushPromises()
    const input = document.querySelector<HTMLInputElement>('.p-dialog input[type="text"]')!
    input.value = 'name'
    input.dispatchEvent(new Event('input'))
    await flushPromises()
    const dialogButton = (label: string) => [...document.querySelectorAll<HTMLButtonElement>('.p-dialog button')]
      .find((b) => b.textContent!.trim() === label)!
    const closeIcon = () => document.querySelector('.p-dialog-close-button')
    const pressEscape = async () => {
      document.dispatchEvent(new KeyboardEvent('keydown', { code: 'Escape', key: 'Escape', bubbles: true }))
      await flushPromises()
    }
    const visible = () => wrapper.findComponent({ name: 'Dialog' }).props('visible')
    expect(closeIcon()).not.toBeNull()

    dialogButton('保存').click()
    await flushPromises()
    expect(dialogButton('キャンセル').disabled).toBe(true)
    expect(closeIcon()).toBeNull()
    dialogButton('キャンセル').click()
    await pressEscape()
    expect(visible()).toBe(true)

    fail(new Error('x'))
    await flushPromises()
    expect(input.value).toBe('name')
    expect(dialogButton('キャンセル').disabled).toBe(false)
    expect(closeIcon()).not.toBeNull()
    await pressEscape()
    expect(visible()).toBe(false)
    wrapper.unmount()
  })
})

describe('H. 削除の連打', () => {
  const PAGES = [
    ...LIST_PAGES.map(({ name, page, list, item }) => ({
      name,
      page,
      get: `GET /api/v1/teams/7${list}`,
      before: [item] as unknown,
      after: [] as unknown,
      deleteUrl: list === '/event-categories' ? '/api/v1/event-categories/11' : '/api/v1/teams/7/sns/feeds/21',
      isDelete: (b: DOMWrapper<Element>) => b.find('.pi-trash').exists(),
      isOther: (b: DOMWrapper<Element>) => b.find('.pi-pencil').exists(),
    })),
    {
      name: 'LINE',
      page: LineSettingsPage,
      get: 'GET /api/v1/teams/7/line/config',
      before: LINE_CONFIG as unknown,
      after: null as unknown,
      deleteUrl: '/api/v1/teams/7/line/config',
      isDelete: (b: DOMWrapper<Element>) => b.text() === '削除',
      isOther: (b: DOMWrapper<Element>) => b.text() === '保存',
    },
  ]
  beforeEach(() => { vi.stubGlobal('confirm', vi.fn(() => true)) })
  afterEach(() => { vi.unstubAllGlobals() })

  it.each(PAGES)('$name: 応答をまたぐ連打でも1回だけ送り、成功の通知だけを1回出す', async ({ page, get, before, after, deleteUrl, isDelete, isOther }) => {
    let deleted = false
    let release!: () => void
    routes[get] = () => ({ data: deleted ? after : before })
    // 2回目以降の削除は、BE と同じく対象なしで失敗する
    routes[`DELETE ${deleteUrl}`] = () => {
      if (deleted) throw new Error('404')
      return new Promise((resolve) => { release = () => { deleted = true; resolve({}) } })
    }
    const wrapper = await mountSuspended(page, { attachTo: document.body })
    await flushPromises()
    const button = wrapper.findAll('button').find(isDelete)!.element as HTMLButtonElement
    for (let i = 0; i < 3; i++) button.click()
    await flushPromises()
    expect(button.disabled).toBe(true)
    expect(wrapper.findAll('button').find(isOther)!.attributes('disabled')).toBeDefined()
    release()
    await flushPromises()
    wrapper.findAll('button').find(isDelete)?.element.dispatchEvent(new MouseEvent('click'))
    await flushPromises()
    expect(callsOf('DELETE').map((c) => c.url)).toEqual([deleteUrl])
    expect(confirm).toHaveBeenCalledOnce()
    expect(notice.success).toHaveBeenCalledOnce()
    expect(notice.error).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it.each(PAGES)('$name: 失敗したら通知して、もう一度削除できる', async ({ page, get, before, deleteUrl, isDelete }) => {
    routes[get] = () => ({ data: before })
    routes[`DELETE ${deleteUrl}`] = () => { throw new Error('x') }
    const wrapper = await mountSuspended(page, { attachTo: document.body })
    await flushPromises()
    for (let i = 0; i < 2; i++) {
      await wrapper.findAll('button').find(isDelete)!.trigger('click')
      await flushPromises()
    }
    expect(callsOf('DELETE')).toHaveLength(2)
    expect(notice.error).toHaveBeenCalledTimes(2)
    expect(notice.success).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it.each(LIST_PAGES)('$name: 削除に成功した行は、一覧の読み直しに失敗しても残さない', async ({ page, list, item }) => {
    let failing = false
    routes[`GET /api/v1/teams/7${list}`] = () => {
      if (failing) throw new Error('x')
      return { data: [item] }
    }
    const wrapper = await mountSuspended(page, { attachTo: document.body })
    await flushPromises()
    failing = true
    await wrapper.find('button:has(.pi-trash)').trigger('click')
    await flushPromises()
    expect(notice.success).toHaveBeenCalledOnce()
    expect(wrapper.find('button:has(.pi-trash)').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('I. スコープ切替で退場していく古い画面', () => {
  // 切り替わるとページは key で作り直されるが、退場アニメーションの間は古い画面を操作できる
  beforeEach(() => { vi.stubGlobal('confirm', () => true) })
  afterEach(() => { vi.unstubAllGlobals() })
  const toOrganization = async () => {
    useScopeStore().setOrganizationScope(8, '別の組織')
    await flushPromises()
  }
  const writes = () => calls().filter((c) => c.method && c.method !== 'GET').map((c) => `${c.method} ${c.url}`)
  const urls = () => calls().map((c) => c.url)

  it.each([
    ['作成', false, '保存', 'POST'],
    ['更新', true, '保存', 'PUT'],
    ['削除', true, '削除', 'DELETE'],
  ] as const)('LINE の%sは、画面を開いたときのスコープにだけ送る', async (_name, configured, label, method) => {
    const url = '/api/v1/teams/7/line/config'
    routes[`GET ${url}`] = () => ({ data: configured ? LINE_CONFIG : null })
    routes[`${method} ${url}`] = () => ({ data: LINE_CONFIG })
    const wrapper = await mountSuspended(LineSettingsPage)
    await flushPromises()
    for (const input of wrapper.findAll('input:not([role="switch"]):not([readonly])')) await input.setValue('456')
    await toOrganization()
    await wrapper.findAll('button').find((b) => b.text() === label)!.trigger('click')
    await flushPromises()
    expect(writes()).toEqual([`${method} ${url}`])
    expect(urls().filter((u) => u.includes('/organizations/8'))).toEqual([])
  })

  it.each(LIST_PAGES)('$name の作成は、画面を開いたときのスコープにだけ送る', async ({ page, list, addLabel }) => {
    const wrapper = await mountSuspended(page, { attachTo: document.body })
    await flushPromises()
    await wrapper.findAll('button').find((b) => b.text() === addLabel)!.trigger('click')
    await flushPromises()
    const input = document.querySelector<HTMLInputElement>('.p-dialog input[type="text"]')!
    input.value = 'name'
    input.dispatchEvent(new Event('input'))
    await toOrganization()
    ;[...document.querySelectorAll<HTMLButtonElement>('.p-dialog button')].find((b) => b.textContent!.trim() === '保存')!.click()
    await flushPromises()
    expect(writes()).toEqual([`POST /api/v1/teams/7${list}`])
    expect(urls().filter((u) => u.includes('/organizations/8'))).toEqual([])
    wrapper.unmount()
  })

  it('SNS の削除は、画面を開いたときのスコープにだけ送る', async () => {
    routes['GET /api/v1/teams/7/sns/feeds'] = () => ({ data: [FEED] })
    const wrapper = await mountSuspended(SnsSettingsPage)
    await flushPromises()
    await toOrganization()
    await wrapper.find('button:has(.pi-trash)').trigger('click')
    await flushPromises()
    expect(writes()).toEqual(['DELETE /api/v1/teams/7/sns/feeds/21'])
    expect(urls().filter((u) => u.includes('/organizations/8'))).toEqual([])
  })
})
