import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import WebhookApiKeyTab from '~/components/webhooks/WebhookApiKeyTab.vue'
import WebhookIncomingTab from '~/components/webhooks/WebhookIncomingTab.vue'
import WebhookOutgoingTab from '~/components/webhooks/WebhookOutgoingTab.vue'

/**
 * Webhook 画面のうち、実機では出しにくい文言（失敗の通知・配信ログの行・入力の検査）を確かめる（CMP-260905-2214）。
 * 画面の操作と6言語の表示は実機 spec（cmp-260905-2214-webhooks-i18n.real.spec.ts）で確かめる。
 */
const { api, notice } = vi.hoisted(() => {
  const names = [
    'getEndpoints', 'createEndpoint', 'updateEndpoint', 'deleteEndpoint', 'testEndpoint', 'getDeliveries', 'retryDelivery',
    'getIncomingWebhooks', 'createIncomingWebhook', 'deleteIncomingWebhook',
    'getApiKeys', 'issueApiKey', 'deleteApiKey',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  }
})
mockNuxtImport('useWebhookApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)

const endpoint = {
  id: 1, scopeType: 'TEAM', scopeId: 42, name: '通知先', url: 'https://example.com/hook', isActive: true,
  description: null, timeoutMs: 5000, eventTypes: ['team.member.joined', 'team.member.left'], createdAt: '2026-12-01T00:00:00',
  deliveryFormat: 'GENERIC', lastDeliveredAt: null, failureCount: 0, autoDisabledAt: null,
}
const incoming = { id: 2, name: '受け口', token: 'dummy-token', isActive: false, createdAt: '2026-12-01T00:00:00' }
const apiKey = { id: 3, name: '連携キー', keyPrefix: 'mft_1', scopePermission: 'READ_ONLY', isActive: true, expiresAt: null, lastUsedAt: null }

const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function mount(tab: Component) {
  wrapper = await mountSuspended(tab, {
    props: { scopeType: 'TEAM', scopeId: '42' },
    global: { stubs: { Dialog: Overlay, Drawer: Overlay } },
  })
  await flushPromises()
  return wrapper
}
async function click(label: string, last = false) {
  const found = wrapper!.findAll('button').filter((b) => b.text() === label)
  expect(found.length, label).toBeGreaterThan(0)
  await found.at(last ? -1 : 0)!.trigger('click')
  await flushPromises()
}
/** vee-validate の検証は非同期に終わるので、文言が出るまで待つ。 */
const submit = () => wrapper!.get('form').trigger('submit')
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const failing = () => Promise.reject(new Error('x'))

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  api.getEndpoints.mockResolvedValue({ data: [endpoint] })
  api.getIncomingWebhooks.mockResolvedValue({ data: [incoming] })
  api.getApiKeys.mockResolvedValue({ data: [apiKey] })
  vi.stubGlobal('confirm', vi.fn(() => true))
  vi.spyOn(navigator.clipboard, 'writeText').mockImplementation(failing)
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('送信Webhook', () => {
  it('配信ログの成功・失敗・応答なしとリトライの結果を日本語で出す', async () => {
    const delivery = { endpointId: 1, eventType: 'team.member.joined', failureReason: null, retryCount: 0, nextAttemptAt: null, durationMs: null, sentAt: '2026-12-01T00:00:00' }
    api.getDeliveries.mockResolvedValue({ data: [
      { ...delivery, id: 1, statusCode: 200, status: 'SUCCESS' },
      { ...delivery, id: 2, statusCode: null, status: 'FAILED' },
    ] })
    await mount(WebhookOutgoingTab)
    expect(text()).toContain('2件')
    await click('配信ログ')
    expect(text()).toContain('配信ログ: 通知先')
    expect(text()).toMatch(/成功.*HTTP 200.*失敗.*応答なし/)
    api.retryDelivery.mockResolvedValueOnce({})
    await click('リトライ')
    expect(notice.success).toHaveBeenLastCalledWith('リトライを受け付けました')
    api.retryDelivery.mockImplementationOnce(failing)
    await click('リトライ')
    expect(notice.error).toHaveBeenLastCalledWith('リトライに失敗しました')
  })

  it('取得・作成・更新・削除・配信ログの失敗を知らせる', async () => {
    api.getEndpoints.mockImplementationOnce(failing)
    await mount(WebhookOutgoingTab)
    expect(notice.error).toHaveBeenLastCalledWith('Webhookエンドポイントの取得に失敗しました')
    wrapper!.unmount()

    await mount(WebhookOutgoingTab)
    api.getDeliveries.mockImplementation(failing)
    await click('配信ログ')
    expect(notice.error).toHaveBeenLastCalledWith('配信ログの取得に失敗しました')
    api.deleteEndpoint.mockImplementation(failing)
    await click('削除')
    expect(confirm).toHaveBeenLastCalledWith('「通知先」を削除しますか？')
    expect(notice.error).toHaveBeenLastCalledWith('削除に失敗しました')

    api.updateEndpoint.mockImplementation(failing)
    await click('編集')
    await submit()
    await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith('更新に失敗しました'))

    api.createEndpoint.mockImplementation(failing)
    await click('追加')
    await wrapper!.get('input[placeholder="例: Slack通知"]').setValue('新規')
    await wrapper!.get('input[placeholder="https://example.com/webhook"]').setValue('https://example.com/new')
    await submit()
    await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith('作成に失敗しました'))
  })

  it('入力の誤りを項目ごとに知らせる', async () => {
    await mount(WebhookOutgoingTab)
    await click('追加')
    await wrapper!.get('input[placeholder="例: Slack通知"]').setValue('あ'.repeat(101))
    await wrapper!.get('input[placeholder="https://example.com/webhook"]').setValue('x')
    await wrapper!.get('textarea').setValue('あ'.repeat(501))
    await submit()
    await vi.waitFor(() => {
      expect(text()).toContain('100文字以内で入力してください')
      expect(text()).toContain('有効なURLを入力してください')
      expect(text()).toContain('500文字以内')
    })
    await wrapper!.get('input[placeholder="例: Slack通知"]').setValue('')
    await vi.waitFor(() => expect(text()).toContain('名前は必須です'))
  })
})

it.each<[string, Component, string, string[]]>([
  ['送信Webhook', WebhookOutgoingTab, '追加', ['名前は必須です', '有効なURLを入力してください']],
  ['受信Webhook', WebhookIncomingTab, '追加', ['名前は必須です']],
  ['APIキー', WebhookApiKeyTab, '発行', ['名前は必須です']],
])('%s: 何も入力せずに送ると、必須の項目を日本語で知らせる', async (_, tab, add, errors) => {
  await mount(tab)
  await click(add)
  await submit()
  await vi.waitFor(() => errors.forEach((message) => expect(text()).toContain(message)))
  expect(text()).not.toContain('Invalid')
  for (const [name, message] of [['あ'.repeat(101), '100文字以内で入力してください'], [' \u3000', '名前は必須です']] as const) {
    await wrapper!.get('form input').setValue(name)
    await vi.waitFor(() => expect(text()).toContain(message))
  }
})

// 表示言語の切替は毎回、その言語のファイル一式の読み込みを伴う。混んだ環境では既定の5秒を超えるため、上限を延ばす
it('画面を開いた後に表示言語が変わっても、入力の誤りは今の言語で出す', async () => {
  const { $i18n } = useNuxtApp()
  await mount(WebhookOutgoingTab)
  try {
    await $i18n.setLocale('en')
    await click('Add')
    await submit()
    await vi.waitFor(() => {
      expect(text()).toContain('Name is required')
      expect(text()).toContain('Enter a valid URL')
    })
  } finally {
    await $i18n.setLocale('ja')
  }
}, 60_000)

describe('受信Webhook', () => {
  it('取得・作成・削除・コピーの失敗を知らせる', async () => {
    api.getIncomingWebhooks.mockImplementationOnce(failing)
    await mount(WebhookIncomingTab)
    expect(notice.error).toHaveBeenLastCalledWith('受信Webhookの取得に失敗しました')
    wrapper!.unmount()

    await mount(WebhookIncomingTab)
    expect(text()).toContain('無効')

    api.deleteIncomingWebhook.mockImplementation(failing)
    await click('削除')
    expect(text()).toContain('「受け口」を削除しますか？この操作は取り消せません。')
    await click('削除', true)
    expect(notice.error).toHaveBeenLastCalledWith('削除に失敗しました')
    await click('キャンセル')

    api.createIncomingWebhook.mockImplementation(failing)
    await click('追加')
    await wrapper!.get('input[placeholder="例: GitHub連携"]').setValue('新規')
    await submit()
    await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith('作成に失敗しました'))

    api.createIncomingWebhook.mockResolvedValue({
      data: { ...incoming, webhookUrl: 'https://mannschaft.example/api/v1/webhooks/incoming/dummy-token' },
    })
    await submit()
    await vi.waitFor(() => expect(wrapper!.find('button[aria-label="受信URLをコピー"]').exists()).toBe(true))
    await wrapper!.get('button[aria-label="受信URLをコピー"]').trigger('click')
    await flushPromises()
    expect(notice.error).toHaveBeenLastCalledWith('コピーに失敗しました')
  })
})

describe('APIキー', () => {
  it('取得・発行・削除・コピーの失敗と、使われ方の表示を日本語で出す', async () => {
    api.getApiKeys.mockImplementationOnce(failing)
    await mount(WebhookApiKeyTab)
    expect(notice.error).toHaveBeenLastCalledWith('APIキーの取得に失敗しました')
    wrapper!.unmount()

    await mount(WebhookApiKeyTab)
    expect(text()).toMatch(/読み取り専用.*無期限.*未使用.*有効/)
    api.deleteApiKey.mockImplementation(failing)
    await click('削除')
    expect(text()).toContain('「連携キー」を削除しますか？このキーを使用している連携は動作しなくなります。')
    await click('削除', true)
    expect(notice.error).toHaveBeenLastCalledWith('削除に失敗しました')
    await click('キャンセル')

    api.issueApiKey.mockImplementationOnce(failing)
    await click('発行')
    await wrapper!.get('input[placeholder="例: 外部連携システム"]').setValue('新規')
    await submit()
    await vi.waitFor(() => expect(notice.error).toHaveBeenLastCalledWith('APIキーの発行に失敗しました'))

    api.issueApiKey.mockResolvedValueOnce({ data: { ...apiKey, rawKey: 'mft_1_secret' } })
    await submit()
    await vi.waitFor(() => expect(text()).toContain('APIキーが発行されました'))
    await wrapper!.get('button .pi-copy').trigger('click')
    await flushPromises()
    expect(notice.error).toHaveBeenLastCalledWith('コピーに失敗しました')
  })
})
