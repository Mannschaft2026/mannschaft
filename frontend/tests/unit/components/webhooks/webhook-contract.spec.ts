import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import WebhookApiKeyTab from '~/components/webhooks/WebhookApiKeyTab.vue'
import WebhookIncomingTab from '~/components/webhooks/WebhookIncomingTab.vue'
import WebhookOutgoingTab from '~/components/webhooks/WebhookOutgoingTab.vue'

/**
 * Webhook 画面と BE の契約（CMP-260905-2214 で見つかった既存不具合の修正）。
 * useApi の境界で止め、BE の実際の応答の形（`{ data: ... }`）と、画面が送る本文を固定する。
 */
type Options = { method?: string; body?: Record<string, unknown> }
const { request, confirmRequire, getTeam, getOrganization, notice } = vi.hoisted(() => ({
  request: vi.fn(),
  confirmRequire: vi.fn(),
  getTeam: vi.fn(),
  getOrganization: vi.fn(),
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
}))
mockNuxtImport('useApi', () => () => request)
mockNuxtImport('useTeamApi', () => () => ({ getTeam }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization }))
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useConfirm', () => () => ({ require: confirmRequire, close: vi.fn() }))

const createdAt = '2026-12-01T00:00:00'
const SECRET = 'whsec_0123456789abcdef'
const RAW_KEY = 'mft_abcdefghijklmnopqrstuvwxyz'
const apiKey = {
  id: 3, scopeType: 'TEAM', scopeId: 42, name: '連携キー', keyPrefix: 'mft_abcd', description: null,
  scopePermission: 'READ_ONLY', isActive: true, lastUsedAt: null as string | null, expiresAt: null, createdAt,
}
const endpoint = {
  id: 1, scopeType: 'TEAM', scopeId: 42, name: '通知先', url: 'https://example.com/hook', isActive: true,
  description: null, timeoutMs: 5000, eventTypes: ['team.member.joined'], createdAt,
  deliveryFormat: 'GENERIC', lastDeliveredAt: null as string | null, failureCount: 0, autoDisabledAt: null as string | null,
}
const log = {
  id: 1, endpointId: 1, eventType: 'team.member.joined', statusCode: null as number | null, status: 'FAILED',
  failureReason: null as string | null, retryCount: 0, nextAttemptAt: null as string | null, durationMs: null, sentAt: '2026-12-20T10:00:00',
}
let lists: { endpoints: unknown[]; deliveries: unknown[]; incoming: unknown[]; keys: unknown[] }

const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function mount(tab: Component, scopeType: 'TEAM' | 'ORGANIZATION' = 'TEAM', scopeId = 'my-scope') {
  wrapper = await mountSuspended(tab, {
    props: { scopeType, scopeId },
    global: { stubs: { Dialog: Overlay, Drawer: Overlay } },
  })
  await flushPromises()
}
async function click(label: string) {
  const found = wrapper!.findAll('button').filter((b) => b.text() === label)
  expect(found.length, label).toBeGreaterThan(0)
  await found[0]!.trigger('click')
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const posted = () => request.mock.calls.filter(([, o]) => (o as Options | undefined)?.method === 'POST')
const put = () => request.mock.calls.filter(([, o]) => (o as Options | undefined)?.method === 'PUT')
const gets = (path: string) => request.mock.calls.filter(([url, o]) => !o && (url as string).startsWith(path)).length
const deliveryRows = () => wrapper!.findAll('[data-testid="webhook-delivery"]')
const button = (label: string) => wrapper!.findAll('button').find((b) => b.text() === label)
/** 指定の操作だけを失敗させ、ほかの API は既定の応答のままにする。 */
function rejectOnce(method: string, error: unknown, before?: () => void) {
  const base = request.getMockImplementation()!
  request.mockImplementation(async (url: string, options?: Options) => {
    if (options?.method !== method) return base(url, options)
    before?.()
    throw error
  })
}
const conflict = (code: string) =>
  Object.assign(new Error(code), { statusCode: 409, data: { error: { code, message: 'BE の文言' } } })
/** 失敗の応答。code を渡さなければ、基盤のレート制限と同じ文字列本文にする。 */
const failure = (statusCode: number, code?: string) =>
  Object.assign(new Error('x'), { statusCode, data: { error: code ? { code, message: 'BE の文言' } : 'x' } })
/** 指定の操作の応答を、手で終わらせる。 */
function hold(method: string) {
  const base = request.getMockImplementation()!
  const held: { url: string; resolve: (data: unknown) => void; reject: () => void }[] = []
  request.mockImplementation((url: string, options?: Options) => options?.method === method
    ? new Promise((resolve, reject) => {
        held.push({ url, resolve: (data) => resolve({ data }), reject: () => reject(new Error('x')) })
      })
    : base(url, options))
  return held
}
const rowButton = (row: number, label: string) =>
  wrapper!.findAll('tbody tr')[row]!.findAll('button').find((b) => b.text() === label)
const formatRadio = (value: string) => wrapper!.get(`input[type="radio"][value="${value}"]`)
const submit = () => wrapper!.get('form').trigger('submit')
const refreshButton = () => button('配信ログを更新')!
/** 配信ログの取得を、呼んだ順に手で終わらせる。 */
function holdDeliveries() {
  const base = request.getMockImplementation()!
  const held: { url: string; resolve: (rows: unknown[]) => void; reject: () => void }[] = []
  request.mockImplementation((url: string, options?: Options) => url.endsWith('/deliveries')
    ? new Promise((resolve, reject) => {
        held.push({ url, resolve: (rows) => resolve({ data: rows }), reject: () => reject(new Error('x')) })
      })
    : base(url, options))
  return held
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  lists = { endpoints: [endpoint], deliveries: [], incoming: [], keys: [apiKey] }
  getTeam.mockResolvedValue({ data: { numericId: 42 } })
  getOrganization.mockResolvedValue({ data: { numericId: 77 } })
  request.mockImplementation(async (url: string, options?: Options) => {
    if (options?.method === 'POST' && url === '/api/api-keys') {
      return { data: { ...apiKey, ...options.body, rawKey: RAW_KEY } }
    }
    if (options?.method === 'POST' && url === '/api/webhooks/endpoints') {
      return { data: { ...endpoint, ...options.body, signingSecret: SECRET } }
    }
    if (options?.method === 'POST' || options?.method === 'PUT') return { data: {} }
    if (url.includes('/deliveries')) return { data: lists.deliveries }
    if (url.startsWith('/api/webhooks/endpoints')) return { data: lists.endpoints }
    if (url.startsWith('/api/webhooks/incoming')) return { data: lists.incoming }
    if (url.startsWith('/api/api-keys')) return { data: lists.keys }
    throw new Error(`想定外の API: ${url}`)
  })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  vi.restoreAllMocks()
})

describe('API キー', () => {
  it('発行したキーの値を表示・コピーでき、閉じると画面から消える', async () => {
    const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue()
    await mount(WebhookApiKeyTab)
    await click('発行')
    await wrapper!.get('input[placeholder="例: 外部連携システム"]').setValue('連携キー')
    await submit()
    await vi.waitFor(() => expect(text()).toContain(RAW_KEY))
    const issued = wrapper!.findAll('[role="dialog"]').find((d) => d.text().includes(RAW_KEY))!
    await issued.get('button:has(.pi-copy)').trigger('click')
    await flushPromises()
    expect(write).toHaveBeenCalledWith(RAW_KEY)
    expect(notice.success).toHaveBeenLastCalledWith('APIキーをコピーしました')
    await click('閉じる')
    expect(wrapper!.html()).not.toContain(RAW_KEY)
  })

  it.each([
    ['選ばなければ、安全側の読み取り専用', null, 'READ_ONLY'],
    ['読み書きを選べる', 'READ_WRITE', 'READ_WRITE'],
  ])('権限は2択: %s', async (_, choice, expected) => {
    await mount(WebhookApiKeyTab)
    await click('発行')
    expect(wrapper!.findAll('input[type="radio"]').map((i) => i.attributes('value'))).toEqual(['READ_ONLY', 'READ_WRITE'])
    expect(wrapper!.find('input[type="checkbox"]').exists()).toBe(false)
    await wrapper!.get('input[placeholder="例: 外部連携システム"]').setValue('連携キー')
    if (choice) await wrapper!.get(`input[type="radio"][value="${choice}"]`).setValue()
    await submit()
    await vi.waitFor(() => expect(posted()).toHaveLength(1))
    const body = (posted()[0]![1] as Options).body!
    expect(body.scopePermission).toBe(expected)
    expect(body).not.toHaveProperty('permissions')
  })

  it('前に読み書きを選んでも、開き直すと読み取り専用に戻る', async () => {
    await mount(WebhookApiKeyTab)
    await click('発行')
    await wrapper!.get('input[type="radio"][value="READ_WRITE"]').setValue()
    await click('キャンセル')
    await click('発行')
    expect((wrapper!.get('input[type="radio"][value="READ_ONLY"]').element as HTMLInputElement).checked).toBe(true)
  })

  it('一覧に状態・権限・最終使用を出す', async () => {
    lists.keys = [
      apiKey,
      { ...apiKey, id: 4, scopePermission: 'READ_WRITE', isActive: false, lastUsedAt: '2026-12-20T10:00:00' },
    ]
    await mount(WebhookApiKeyTab)
    const [first, second] = wrapper!.findAll('tbody tr').map((r) => r.text())
    expect(first).toMatch(/読み取り専用.*未使用.*有効/s)
    expect(second).toMatch(/読み書き.*2026\/12\/20.*無効/s)
    expect(second).not.toContain('未使用')
  })
})

const forms: [string, Component, string, string, string][] = [
  ['送信Webhook', WebhookOutgoingTab, '追加', '例: Slack通知', '/api/webhooks/endpoints'],
  ['受信Webhook', WebhookIncomingTab, '追加', '例: GitHub連携', '/api/webhooks/incoming'],
  ['APIキー', WebhookApiKeyTab, '発行', '例: 外部連携システム', '/api/api-keys'],
]
async function fillAndSubmit(add: string, placeholder: string) {
  await click(add)
  await wrapper!.get(`input[placeholder="${placeholder}"]`).setValue('新規')
  const url = wrapper!.find('input[placeholder="https://example.com/webhook"]')
  if (url.exists()) await url.setValue('https://example.com/new')
  await submit()
}

describe('作成・発行の連打と失敗の理由', () => {
  it.each(forms)('%s: 保存中に続けて送っても、登録は1回だけ', async (_, tab, add, placeholder) => {
    await mount(tab)
    const base = request.getMockImplementation()!
    let release = () => {}
    request.mockImplementation(async (url: string, options?: Options) => {
      if (options?.method === 'POST') await new Promise<void>((resolve) => { release = resolve })
      return base(url, options)
    })
    await fillAndSubmit(add, placeholder)
    await submit()
    await vi.waitFor(() => expect(posted().length).toBeGreaterThan(0))
    await submit()
    await flushPromises()
    await new Promise((resolve) => setTimeout(resolve, 50))
    expect(posted()).toHaveLength(1)
    release()
    await flushPromises()
  })

  it.each([
    [forms[0]!, 'WEBHOOK_004', '作成に失敗しました'],
    [forms[0]!, 'WEBHOOK_015', '作成に失敗しました'],
    [forms[1]!, 'WEBHOOK_006', '作成に失敗しました'],
    [forms[2]!, 'WEBHOOK_008', 'APIキーの発行に失敗しました'],
    [forms[2]!, 'WEBHOOK_019', 'APIキーの発行に失敗しました'],
  ] as const)('%s を断られたら、BE が返す理由を出す（%s）。知らない理由は従来の文言', async (form, code, generic) => {
    const [, tab, add, placeholder] = form
    await mount(tab)
    rejectOnce('POST', conflict(code))
    await fillAndSubmit(add, placeholder)
    await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith('BE の文言'))
    rejectOnce('POST', conflict('COMMON_999'))
    await submit()
    await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith(generic))
  })

  it('送信Webhookの更新も、BE が返す理由を出す', async () => {
    await mount(WebhookOutgoingTab)
    await click('編集')
    rejectOnce('PUT', conflict('WEBHOOK_015'))
    await submit()
    await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith('BE の文言'))
  })
})

describe('受信Webhook', () => {
  const TOKEN = '00000000-0000-4000-8000-000000005566'
  const URL = `https://mannschaft.example/api/v1/webhooks/incoming/${TOKEN}`
  const row = {
    id: 2, scopeType: 'TEAM', scopeId: 42, name: '受け口', token: '00000000****5566', isActive: true, description: null, createdAt,
  }

  it('作成した直後だけ受信 URL を表示・コピーでき、閉じると画面から消える', async () => {
    const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue()
    await mount(WebhookIncomingTab)
    const base = request.getMockImplementation()!
    request.mockImplementation(async (url: string, options?: Options) => {
      if (options?.method !== 'POST') return base(url, options)
      lists.incoming = [row]
      return { data: { ...row, token: TOKEN, webhookUrl: URL } }
    })
    await fillAndSubmit('追加', '例: GitHub連携')
    await vi.waitFor(() => expect(text()).toContain(URL))
    const issued = wrapper!.findAll('[role="dialog"]').find((d) => d.text().includes(URL))!
    expect(issued.text()).toContain('一度しか表示されません')
    await issued.get('button[aria-label="受信URLをコピー"]').trigger('click')
    await flushPromises()
    expect(write).toHaveBeenCalledWith(URL)
    expect(notice.success).toHaveBeenLastCalledWith('受信URLをコピーしました')
    await click('閉じる')
    expect(wrapper!.html()).not.toContain(TOKEN)
  })

  it('一覧は伏せ字だけを出し、使えない値のコピー・表示切替は置かない。内容が投稿されないことを知らせる', async () => {
    lists.incoming = [row]
    await mount(WebhookIncomingTab)
    const cells = wrapper!.findAll('tbody tr td')
    expect(cells[1]!.text()).toBe('00000000****5566')
    expect(cells[1]!.find('button').exists()).toBe(false)
    expect(text()).toContain('受け取った内容は、まだタイムラインなどに投稿されず、この画面でも確認できません')
  })
})

describe('入力欄とボタンの表示', () => {
  it('タイムアウトの薄字は、BE の既定値と同じ', async () => {
    await mount(WebhookOutgoingTab)
    await click('追加')
    expect(wrapper!.find('input[placeholder="10000"]').exists()).toBe(true)
  })

  it('発行したキーのコピーボタンに、読み上げ用の名前がある', async () => {
    await mount(WebhookApiKeyTab)
    await fillAndSubmit('発行', '例: 外部連携システム')
    await vi.waitFor(() => expect(wrapper!.find('button[aria-label="APIキーをコピー"]').exists()).toBe(true))
  })
})

describe('作成・発行は、画面の slug を数値の ID にして送る', () => {

  it.each(forms)('%s', async (_, tab, add, placeholder, path) => {
    for (const [scopeType, id] of [['TEAM', 42], ['ORGANIZATION', 77]] as const) {
      request.mockClear()
      await mount(tab, scopeType)
      await fillAndSubmit(add, placeholder)
      await vi.waitFor(() => expect(posted()).toHaveLength(1))
      expect(posted()[0]![0]).toBe(path)
      expect((posted()[0]![1] as Options).body).toMatchObject({ scopeType, scopeId: id })
      wrapper!.unmount()
    }
    wrapper = undefined
  })

  it.each(forms)('%s: 数値の ID を引けなければ、送らずに失敗を知らせる', async (name, tab, add, placeholder) => {
    getTeam.mockRejectedValue(new Error('x'))
    await mount(tab)
    notice.error.mockClear()
    await fillAndSubmit(add, placeholder)
    const message = name === 'APIキー' ? 'APIキーの発行に失敗しました' : '作成に失敗しました'
    await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith(message))
    expect(posted()).toEqual([])
  })
})

describe('送信Webhook', () => {
  it('一覧に最終配信と失敗回数を出す', async () => {
    lists.endpoints = [{ ...endpoint, lastDeliveredAt: '2026-12-20T10:00:00', failureCount: 4 }]
    await mount(WebhookOutgoingTab)
    const cells = wrapper!.findAll('tbody tr td').map((c) => c.text())
    expect(cells[3]).toContain('2026/12/20')
    expect(cells[4]).toBe('4')
  })

  it('配信ログに種別の訳と5つの状態を出し、再送は失敗だけに出す', async () => {
    lists.deliveries = [
      { ...log, id: 1, statusCode: 200, status: 'SUCCESS' },
      { ...log, id: 2, eventType: 'team.member.left' },
      { ...log, id: 3, eventType: 'team.unknown.happened', status: 'RETRYING' },
      { ...log, id: 4, statusCode: 500 },
      { ...log, id: 5, eventType: 'team.event.created', status: 'PENDING' },
      { ...log, id: 6, status: 'SENDING' },
    ]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    const shown = deliveryRows().map((r) => r.text().replace(/\s+/g, ' '))
    expect(shown[0]).toMatch(/メンバー参加.*成功.*HTTP 200.*2026\/12\/20/)
    expect(shown[1]).toMatch(/メンバー退出.*失敗.*応答なし.*2026\/12\/20/)
    expect(shown[2]).toMatch(/team\.unknown\.happened.*リトライ待ち.*2026\/12\/20/)
    expect(shown[2]).not.toMatch(/失敗|応答なし|送信中/)
    expect(shown[3]).toMatch(/失敗.*HTTP 500/)
    expect(shown[4]).toMatch(/イベントの公開.*送信待ち/)
    expect(shown[5]).toMatch(/送信中/)
    for (const row of [shown[4], shown[5]]) expect(row).not.toContain('応答なし')
    expect(text()).not.toContain('タイムアウト')
    expect(deliveryRows().map((r) => r.findAll('button').length)).toEqual([0, 1, 0, 1, 0, 0])
  })

  it('画面が知らない状態が返っても、値をそのまま出して他の行も表示する', async () => {
    lists.deliveries = [{ ...log, id: 1, status: 'PAUSED' }, { ...log, id: 2 }]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    const rows = deliveryRows()
    expect(rows).toHaveLength(2)
    expect(rows[0]!.text()).toContain('PAUSED')
    expect(rows[0]!.find('button').exists()).toBe(false)
    expect(rows[1]!.text()).toContain('失敗')
  })

  it('配信ログに済んだ自動リトライの回数を出し、次の送信予定は待っている行だけに出す', async () => {
    const nextAttemptAt = '2026-12-21T01:30:00Z'
    // retryCount は予約した数。待っている・送信中の1回は、まだ済んでいない
    const statuses = [['PENDING', 0, 0], ['RETRYING', 1, 0], ['SENDING', 2, 1], ['SUCCESS', 3, 3], ['FAILED', 3, 3]] as const
    lists.deliveries = [
      ...statuses.map(([status, retryCount], i) => ({ ...log, id: i + 1, status, retryCount, nextAttemptAt })),
      { ...log, id: 9, status: 'RETRYING', nextAttemptAt: null },
    ]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    const shown = deliveryRows().map((r) => r.text().replace(/\s+/g, ' '))
    statuses.forEach(([,, done], i) => expect(shown[i]).toContain(`済んだ自動リトライ: ${done}回`))
    expect(shown.map((s) => s.includes('次の送信予定'))).toEqual([true, true, false, false, false, false])
    expect(shown[0]).toContain('次の送信予定: 2026/12/21 10:30')
  })

  it.each([
    ['HTTP_STATUS', 500, '送信先が、成功（2xx）以外の応答を返しました'],
    ['TIMEOUT', null, '送信先から時間内に応答がありませんでした'],
    ['INVALID_URL', null, '送信先のURLが正しくありません'],
    ['UNRESOLVED_HOST', null, '送信先のホスト名が見つかりませんでした'],
    ['BLOCKED_ADDRESS', null, '許可されていないアドレスのため、送信できませんでした'],
    ['TLS', null, '送信先と安全な接続を確立できませんでした。送信先の証明書を確認してください'],
    ['CONNECTION', null, '送信先に接続できなかったか、通信が途中で切れました'],
    ['EXPIRED', null, '24時間以内に送信できなかったため、送信を取りやめました'],
    ['ENDPOINT_STOPPED', null, 'エンドポイントが停止または削除されたため、送信を取りやめました'],
    ['NO_LONGER_DELIVERABLE', null, '公開範囲が変わったか、対象が削除されたため、送信を取りやめました'],
  ])('失敗の理由 %s を言葉で出す', async (failureReason, statusCode, message) => {
    lists.deliveries = [{ ...log, failureReason, statusCode, retryCount: 2 }]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    const row = deliveryRows()[0]!.text()
    expect(row).toContain(message)
    expect(row).not.toContain(failureReason)
    expect(row).not.toContain('応答なし')
    expect(row.includes('HTTP 500')).toBe(statusCode === 500)
    // 送らずに終えた分は、予約していた最後の1回が済んでいない
    const unsent = ['EXPIRED', 'ENDPOINT_STOPPED', 'NO_LONGER_DELIVERABLE'].includes(failureReason)
    expect(row).toContain(`済んだ自動リトライ: ${unsent ? 1 : 2}回`)
    expect(button('リトライ')).toBeDefined()
  })

  it('画面が知らない理由は、値を出さずに応答なしとする', async () => {
    lists.deliveries = [{ ...log, failureReason: 'NEW_REASON' }]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    expect(deliveryRows()[0]!.text()).toContain('応答なし')
    expect(text()).not.toContain('NEW_REASON')
  })

  it('配信ログを更新ボタンで取り直せる。取り直す間は押せず、前の内容は残す', async () => {
    lists.deliveries = [{ ...log, status: 'PENDING' }]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    const held = holdDeliveries()
    await refreshButton().trigger('click')
    expect(refreshButton().attributes('disabled')).toBeDefined()
    expect(deliveryRows()[0]!.text()).toContain('送信待ち')
    held[0]!.resolve([{ ...log, status: 'SUCCESS', statusCode: 200 }])
    await flushPromises()
    expect(held).toHaveLength(1)
    expect(deliveryRows()[0]!.text()).toContain('成功')
    expect(refreshButton().attributes('disabled')).toBeUndefined()
  })

  it('配信ログの取得に失敗したら、前の宛先の配信ログも「ありません」も出さず、更新で取り直せる', async () => {
    lists.endpoints = [endpoint, { ...endpoint, id: 2, name: '別の通知先' }]
    lists.deliveries = [log]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    expect(deliveryRows()).toHaveLength(1)
    const held = holdDeliveries()
    await wrapper!.findAll('button').filter((b) => b.text() === '配信ログ')[1]!.trigger('click')
    expect(deliveryRows()).toHaveLength(0)
    held[0]!.reject()
    await flushPromises()
    expect(text()).toContain('配信ログ: 別の通知先')
    expect(deliveryRows()).toHaveLength(0)
    expect(text()).toContain('配信ログの取得に失敗しました')
    expect(text()).not.toContain('配信ログがありません')
    await refreshButton().trigger('click')
    held[1]!.resolve([{ ...log, endpointId: 2 }])
    await flushPromises()
    expect(held.map((h) => h.url)).toEqual(Array(2).fill('/api/webhooks/endpoints/2/deliveries'))
    expect(deliveryRows()).toHaveLength(1)
  })

  it('続けて別の宛先を開いたら、先に開いた宛先の遅い応答は捨てる', async () => {
    lists.endpoints = [endpoint, { ...endpoint, id: 2 }]
    await mount(WebhookOutgoingTab)
    const held = holdDeliveries()
    for (const b of wrapper!.findAll('button').filter((b) => b.text() === '配信ログ')) await b.trigger('click')
    held[0]!.resolve([log, { ...log, id: 2 }])
    await flushPromises()
    expect(deliveryRows()).toHaveLength(0)
    expect(refreshButton().attributes('disabled')).toBeDefined()
    held[1]!.resolve([{ ...log, id: 3, endpointId: 2 }])
    await flushPromises()
    expect(deliveryRows()).toHaveLength(1)
  })

  it('空白だけの名前と1001文字のURLは送らず、1000文字のURLと前後の空白を除いた名前は送る', async () => {
    const url = 'https://example.com/'.padEnd(1000, 'a')
    lists.endpoints = [{ ...endpoint, name: ' \u3000 ', url: `${url}a` }]
    await mount(WebhookOutgoingTab)
    await click('編集')
    await submit()
    await vi.waitFor(() => expect(text()).toMatch(/名前は必須です.*1000文字以内で入力してください/))
    expect(put()).toEqual([])
    await wrapper!.get('input[placeholder="例: Slack通知"]').setValue(' 通知先 ')
    await wrapper!.get('input[placeholder="https://example.com/webhook"]').setValue(url)
    await submit()
    await vi.waitFor(() => expect(put()).toHaveLength(1))
    expect((put()[0]![1] as Options).body).toMatchObject({ name: '通知先', url })
  })

  it.each([['TEAM', 'team'], ['ORGANIZATION', 'organization']] as const)(
    '選べる種別は4つだけ（%s）', async (scopeType, prefix) => {
      await mount(WebhookOutgoingTab, scopeType)
      await click('追加')
      const choices = wrapper!.findAll('label[for^="evt-"]')
      expect(choices.map((c) => [c.attributes('for'), c.text()])).toEqual([
        [`evt-${prefix}.member.joined`, 'メンバー参加'],
        [`evt-${prefix}.member.left`, 'メンバー退出'],
        [`evt-${prefix}.event.created`, 'イベントの公開'],
        [`evt-${prefix}.schedule.updated`, 'スケジュール更新'],
      ])
    })

  it('有効・無効・自動停止を見分けられ、再開は止まっている宛先だけに出す', async () => {
    lists.endpoints = [
      endpoint,
      { ...endpoint, id: 2, isActive: false },
      { ...endpoint, id: 3, isActive: false, failureCount: 10, autoDisabledAt: '2026-12-21T01:30:00Z' },
    ]
    await mount(WebhookOutgoingTab)
    const rows = wrapper!.findAll('tbody tr')
    expect(rows.map((r) => r.findAll('td')[2]!.get('.p-tag').text())).toEqual(['有効', '無効', '自動停止'])
    expect(rows.map((r) => r.text().includes('失敗が続いたため、2026/12/21 10:30 に自動停止しました'))).toEqual([false, false, true])
    expect(rows.map((r) => r.findAll('button').some((b) => b.text() === '再開'))).toEqual([false, true, true])
  })

  it('止まっている宛先を再開すると、有効にする指定だけを送り、一覧を取り直す', async () => {
    lists.endpoints = [{ ...endpoint, isActive: false, autoDisabledAt: '2026-12-21T01:30:00Z' }]
    await mount(WebhookOutgoingTab)
    lists.endpoints = [endpoint]
    await click('再開')
    expect(put()).toEqual([['/api/webhooks/endpoints/1', { method: 'PUT', body: { isActive: true } }]])
    expect(notice.success).toHaveBeenLastCalledWith('Webhookエンドポイントを再開しました')
    expect(wrapper!.get('tbody tr').text()).toContain('有効')
    expect(button('再開')).toBeUndefined()
  })

  it('再開に失敗したら知らせ、止まった表示のまま残す', async () => {
    lists.endpoints = [{ ...endpoint, isActive: false }]
    await mount(WebhookOutgoingTab)
    rejectOnce('PUT', new Error('x'))
    await click('再開')
    expect(notice.error).toHaveBeenLastCalledWith('再開に失敗しました')
    expect(notice.success).not.toHaveBeenCalled()
    expect(button('再開')).toBeDefined()
  })

  it('宛先が止まっていれば、リトライを押せず、理由を出す', async () => {
    lists.endpoints = [{ ...endpoint, isActive: false }]
    lists.deliveries = [log]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    expect(button('リトライ')!.attributes('disabled')).toBeDefined()
    expect(text()).toContain('このエンドポイントは無効のため、リトライできません。先に再開してください。')
  })

  it('リトライは受け付けたことを知らせ、配信ログを取り直す', async () => {
    lists.deliveries = [log]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    expect(text()).not.toContain('このエンドポイントは無効のため')
    lists.deliveries = [{ ...log, status: 'PENDING', nextAttemptAt: '2026-12-21T01:30:00Z' }]
    await click('リトライ')
    expect(posted().map(([url]) => url)).toEqual(['/api/webhooks/deliveries/1/retry'])
    expect(notice.success).toHaveBeenLastCalledWith('リトライを受け付けました')
    expect(deliveryRows()[0]!.text()).toContain('送信待ち')
    expect(button('リトライ')).toBeUndefined()
  })

  it('受け付けた後の取り直しだけが失敗したら、リトライの失敗とは言わない', async () => {
    lists.deliveries = [log]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    const base = request.getMockImplementation()!
    request.mockImplementation(async (url: string, options?: Options) => {
      if (url.endsWith('/deliveries')) throw new Error('x')
      return base(url, options)
    })
    await click('リトライ')
    expect(notice.success).toHaveBeenLastCalledWith('リトライを受け付けました')
    expect(notice.error.mock.calls).toEqual([['配信ログの取得に失敗しました']])
  })

  it('失敗でなくなっていた配信（WEBHOOK_017）は、理由を知らせて配信ログを取り直す', async () => {
    lists.deliveries = [log]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    rejectOnce('POST', conflict('WEBHOOK_017'), () => { lists.deliveries = [{ ...log, statusCode: 200, status: 'SUCCESS' }] })
    await click('リトライ')
    expect(notice.error.mock.calls).toEqual([['リトライできるのは失敗した配信だけです。最新の状態を表示します']])
    expect(deliveryRows()[0]!.text()).toContain('成功')
    expect(button('リトライ')).toBeUndefined()
  })

  it('止まっていた宛先（WEBHOOK_018）は、理由を知らせて一覧と配信ログを取り直す', async () => {
    lists.deliveries = [log]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    const before = [gets('/api/webhooks/endpoints?'), gets('/api/webhooks/endpoints/1/deliveries')]
    rejectOnce('POST', conflict('WEBHOOK_018'), () => { lists.endpoints = [{ ...endpoint, isActive: false }] })
    await click('リトライ')
    expect(notice.error.mock.calls).toEqual([['無効または削除済みのエンドポイントにはリトライできません']])
    expect([gets('/api/webhooks/endpoints?'), gets('/api/webhooks/endpoints/1/deliveries')]).toEqual(before.map((n) => n + 1))
    expect(button('リトライ')!.attributes('disabled')).toBeDefined()
    expect(button('再開')).toBeDefined()
  })

  it('削除済みの宛先（WEBHOOK_018）は、一覧から消えたら配信ログも閉じる', async () => {
    lists.deliveries = [log]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    rejectOnce('POST', conflict('WEBHOOK_018'), () => { lists.endpoints = [] })
    await click('リトライ')
    expect(notice.error.mock.calls).toEqual([['無効または削除済みのエンドポイントにはリトライできません']])
    expect(deliveryRows()).toHaveLength(0)
    expect(wrapper!.find('[role="dialog"]').exists()).toBe(false)
  })

  it.each([
    [999, '1000ms以上を指定してください'], [1000, null], [30000, null], [30001, '30000ms以下を指定してください'],
  ])('タイムアウト %i の入力検査は BE の 1000〜30000 と同じ', async (timeoutMs, message) => {
    lists.endpoints = [{ ...endpoint, timeoutMs }]
    await mount(WebhookOutgoingTab)
    await click('編集')
    await submit()
    if (message) {
      await vi.waitFor(() => expect(text()).toContain(message))
      expect(put()).toEqual([])
    } else {
      await vi.waitFor(() => expect(put()).toHaveLength(1))
      expect((put()[0]![1] as Options).body).toMatchObject({ timeoutMs })
    }
  })

  it('一覧に送信形式を出す', async () => {
    lists.endpoints = [endpoint, { ...endpoint, id: 2, deliveryFormat: 'SLACK' }]
    await mount(WebhookOutgoingTab)
    expect(wrapper!.findAll('tbody tr').map((r) => r.findAll('td')[0]!.get('.p-tag').text())).toEqual(['汎用', 'Slack'])
  })

  it.each([
    ['選ばなければ汎用', null, 'GENERIC'],
    ['Slack を選べる', 'SLACK', 'SLACK'],
  ])('作成の送信形式: %s', async (_, choice, expected) => {
    await mount(WebhookOutgoingTab)
    await click('追加')
    expect(wrapper!.findAll('input[type="radio"]').map((i) => i.attributes('value'))).toEqual(['GENERIC', 'SLACK'])
    expect(text()).not.toContain('Incoming Webhook')
    if (choice) {
      await formatRadio(choice).setValue()
      expect(text()).toContain('SlackのIncoming WebhookのURLを入力してください')
    }
    await wrapper!.get('input[placeholder="例: Slack通知"]').setValue('新規')
    await wrapper!.get('input[placeholder="https://example.com/webhook"]').setValue('https://example.com/new')
    await submit()
    await vi.waitFor(() => expect(posted()).toHaveLength(1))
    expect((posted()[0]![1] as Options).body).toMatchObject({ deliveryFormat: expected })
  })

  it('編集では今の送信形式を保ち、変えることもできる。その後の追加は汎用に戻る', async () => {
    lists.endpoints = [{ ...endpoint, deliveryFormat: 'SLACK' }]
    await mount(WebhookOutgoingTab)
    await click('編集')
    await submit()
    await vi.waitFor(() => expect(put()).toHaveLength(1))
    expect((put()[0]![1] as Options).body).toMatchObject({ deliveryFormat: 'SLACK' })
    await flushPromises()
    await click('編集')
    await formatRadio('GENERIC').setValue()
    await submit()
    await vi.waitFor(() => expect(put()).toHaveLength(2))
    expect((put()[1]![1] as Options).body).toMatchObject({ deliveryFormat: 'GENERIC' })
    await flushPromises()
    await click('編集')
    await click('キャンセル')
    await click('追加')
    expect((formatRadio('GENERIC').element as HTMLInputElement).checked).toBe(true)
  })

  it('編集した後の追加に、前の宛先の値を残さない', async () => {
    await mount(WebhookOutgoingTab)
    await click('編集')
    await click('キャンセル')
    await click('追加')
    const inputs = wrapper!.get('form').findAll('input:not([type="radio"]):not([type="checkbox"]), textarea')
    expect(inputs.map((i) => (i.element as HTMLInputElement).value)).toEqual(['', '', '', ''])
    await submit()
    await vi.waitFor(() => expect(text()).toContain('名前は必須です'))
    expect(posted()).toEqual([])
  })

  describe('署名用の鍵', () => {
    async function create() {
      await mount(WebhookOutgoingTab)
      await click('追加')
      await wrapper!.get('input[placeholder="例: Slack通知"]').setValue('新規')
      await wrapper!.get('input[placeholder="https://example.com/webhook"]').setValue('https://example.com/new')
      await submit()
    }

    it('作成した直後に表示・コピーでき、閉じると画面から消える', async () => {
      const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue()
      await create()
      await vi.waitFor(() => expect(text()).toContain(SECRET))
      expect(text()).toContain('この鍵は一度しか表示されません')
      expect(text()).toContain('届いた通知が本物か')
      await wrapper!.get('button[aria-label="署名用の鍵をコピー"]').trigger('click')
      await flushPromises()
      expect(write).toHaveBeenCalledWith(SECRET)
      expect(notice.success).toHaveBeenLastCalledWith('署名用の鍵をコピーしました')
      await click('閉じる')
      expect(wrapper!.html()).not.toContain(SECRET)
    })

    it('コピーできなければ知らせ、鍵は表示したまま残す', async () => {
      vi.spyOn(navigator.clipboard, 'writeText').mockRejectedValue(new Error('x'))
      await create()
      await vi.waitFor(() => expect(text()).toContain(SECRET))
      await wrapper!.get('button[aria-label="署名用の鍵をコピー"]').trigger('click')
      await flushPromises()
      expect(notice.error).toHaveBeenLastCalledWith('コピーに失敗しました')
      expect(text()).toContain(SECRET)
    })

    it('一覧の取り直しに失敗しても、鍵は見られる', async () => {
      await mount(WebhookOutgoingTab)
      const base = request.getMockImplementation()!
      request.mockImplementation(async (url: string, options?: Options) => {
        if (!options) throw new Error('x')
        return base(url, options)
      })
      await click('追加')
      await wrapper!.get('input[placeholder="例: Slack通知"]').setValue('新規')
      await wrapper!.get('input[placeholder="https://example.com/webhook"]').setValue('https://example.com/new')
      await submit()
      await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith('Webhookエンドポイントの取得に失敗しました'))
      expect(text()).toContain(SECRET)
    })

    it('続けて送信しても、宛先は1つしか作らない', async () => {
      await mount(WebhookOutgoingTab)
      const held = hold('POST')
      await click('追加')
      await wrapper!.get('input[placeholder="例: Slack通知"]').setValue('新規')
      await wrapper!.get('input[placeholder="https://example.com/webhook"]').setValue('https://example.com/new')
      void submit()
      void submit()
      await vi.waitFor(() => expect(held).toHaveLength(1))
      await flushPromises()
      expect(held).toHaveLength(1)
    })

    it('更新では鍵の窓を出さない', async () => {
      await mount(WebhookOutgoingTab)
      await click('編集')
      await submit()
      await vi.waitFor(() => expect(notice.success).toHaveBeenLastCalledWith('Webhookエンドポイントを更新しました'))
      expect(wrapper!.find('[role="dialog"]').exists()).toBe(false)
    })
  })

  describe('テスト送信', () => {
    const result = { success: true, statusCode: 200 as number | null, failureReason: null as string | null, deliveryFormat: 'GENERIC' }

    it('送信中は押せず、届いたら成功を知らせる。ほかの宛先は押せる', async () => {
      lists.endpoints = [endpoint, { ...endpoint, id: 2, name: '別の通知先' }]
      await mount(WebhookOutgoingTab)
      const held = hold('POST')
      await rowButton(0, 'テスト送信')!.trigger('click')
      expect(rowButton(0, 'テスト送信')!.attributes('disabled')).toBeDefined()
      await rowButton(1, 'テスト送信')!.trigger('click')
      expect(held.map((h) => h.url)).toEqual(['/api/webhooks/endpoints/1/test', '/api/webhooks/endpoints/2/test'])
      // 片方が終わっても、もう片方は送信中のまま
      held[1]!.resolve(result)
      await flushPromises()
      expect(notice.success.mock.calls).toEqual([['「別の通知先」にテスト送信が届きました']])
      expect(rowButton(0, 'テスト送信')!.attributes('disabled')).toBeDefined()
      expect(rowButton(1, 'テスト送信')!.attributes('disabled')).toBeUndefined()
      held[0]!.resolve(result)
      await flushPromises()
      expect(rowButton(0, 'テスト送信')!.attributes('disabled')).toBeUndefined()
      expect(request.mock.calls.find(([url]) => (url as string).endsWith('/1/test'))).toEqual([
        '/api/webhooks/endpoints/1/test', { method: 'POST' },
      ])
    })

    it('停止中の宛先でも送れる', async () => {
      lists.endpoints = [{ ...endpoint, isActive: false }]
      await mount(WebhookOutgoingTab)
      expect(rowButton(0, 'テスト送信')!.attributes('disabled')).toBeUndefined()
      const held = hold('POST')
      await click('テスト送信')
      expect(held).toHaveLength(1)
    })

    it.each([
      ['応答コードあり', { statusCode: 404, failureReason: 'HTTP_STATUS' }, 'HTTP 404: 送信先が、成功（2xx）以外の応答を返しました'],
      ['応答なし', { statusCode: null, failureReason: 'TIMEOUT' }, '送信先から時間内に応答がありませんでした'],
      ['画面が知らない理由', { statusCode: null, failureReason: 'NEW_REASON' }, '応答なし'],
    ])('届かなかったら、理由を知らせる: %s', async (_, failed, detail) => {
      await mount(WebhookOutgoingTab)
      const held = hold('POST')
      await click('テスト送信')
      held[0]!.resolve({ ...result, success: false, ...failed })
      await flushPromises()
      expect(notice.error.mock.calls).toEqual([['「通知先」にテスト送信が届きませんでした', detail]])
      expect(notice.success).not.toHaveBeenCalled()
    })

    it.each([
      ['回数の上限（WEBHOOK_012）は、少し待つよう案内する', failure(429, 'WEBHOOK_012'),
        [['テスト送信の回数が上限に達しました。1分ほど待ってから、もう一度お試しください']]],
      // 基盤のレート制限は useApi が案内を出すので、重ねない
      ['基盤の 429 は useApi に任せる', failure(429), []],
      ['その他のエラー', failure(500, 'COMMON_999'), [['テスト送信を実行できませんでした']]],
    ])('%s', async (_, error, shown) => {
      await mount(WebhookOutgoingTab)
      rejectOnce('POST', error)
      await click('テスト送信')
      expect([...notice.warn.mock.calls, ...notice.error.mock.calls]).toEqual(shown)
      expect(rowButton(0, 'テスト送信')!.attributes('disabled')).toBeUndefined()
    })
  })

  describe('一時停止', () => {
    type Confirm = { message: string; accept: () => Promise<void> }
    const asked = () => confirmRequire.mock.calls.at(-1)![0] as Confirm

    it('有効な宛先だけに出し、確認するまで何も送らない', async () => {
      lists.endpoints = [
        endpoint,
        { ...endpoint, id: 2, isActive: false },
        { ...endpoint, id: 3, isActive: false, autoDisabledAt: '2026-12-21T01:30:00Z' },
      ]
      await mount(WebhookOutgoingTab)
      expect([0, 1, 2].map((i) => rowButton(i, '一時停止') !== undefined)).toEqual([true, false, false])
      await click('一時停止')
      expect(confirmRequire).toHaveBeenCalledTimes(1)
      expect(asked().message).toBe(
        '「通知先」への送信を一時停止しますか？停止している間のイベントと、送信待ち・リトライ待ちの通知は送信されません。再開しても、後から送信されることはありません。',
      )
      expect(put()).toEqual([])
    })

    it('確認すると止める指定だけを送り、「無効」と「再開」を出す。処理中は押せない', async () => {
      await mount(WebhookOutgoingTab)
      await click('一時停止')
      const held = hold('PUT')
      const accepted = asked().accept()
      await flushPromises()
      expect(rowButton(0, '一時停止')!.attributes('disabled')).toBeDefined()
      lists.endpoints = [{ ...endpoint, isActive: false }]
      held[0]!.resolve({})
      await accepted
      await flushPromises()
      expect(put()).toEqual([['/api/webhooks/endpoints/1', { method: 'PUT', body: { isActive: false } }]])
      expect(notice.success).toHaveBeenLastCalledWith('Webhookエンドポイントを一時停止しました')
      expect(wrapper!.findAll('tbody tr td')[2]!.get('.p-tag').text()).toBe('無効')
      expect(rowButton(0, '再開')).toBeDefined()
      expect(rowButton(0, '一時停止')).toBeUndefined()
      expect(text()).not.toContain('自動停止')
    })

    it('確認の窓が閉じきる前に続けて押しても、止めるのは1回だけ', async () => {
      await mount(WebhookOutgoingTab)
      await click('一時停止')
      await asked().accept()
      await asked().accept()
      expect(put()).toHaveLength(1)
      expect(notice.success).toHaveBeenCalledTimes(1)
    })

    it('失敗したら知らせ、有効の表示のまま残す', async () => {
      await mount(WebhookOutgoingTab)
      await click('一時停止')
      rejectOnce('PUT', new Error('x'))
      await asked().accept()
      await flushPromises()
      expect(notice.error.mock.calls).toEqual([['一時停止に失敗しました']])
      expect(notice.success).not.toHaveBeenCalled()
      expect(wrapper!.findAll('tbody tr td')[2]!.get('.p-tag').text()).toBe('有効')
      expect(rowButton(0, '一時停止')!.attributes('disabled')).toBeUndefined()
    })
  })
})
