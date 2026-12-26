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
const { request, getTeam, getOrganization, notice } = vi.hoisted(() => ({
  request: vi.fn(),
  getTeam: vi.fn(),
  getOrganization: vi.fn(),
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
}))
mockNuxtImport('useApi', () => () => request)
mockNuxtImport('useTeamApi', () => () => ({ getTeam }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization }))
mockNuxtImport('useNotification', () => () => notice)

const createdAt = '2026-12-01T00:00:00'
const RAW_KEY = 'mft_abcdefghijklmnopqrstuvwxyz'
const apiKey = {
  id: 3, scopeType: 'TEAM', scopeId: 42, name: '連携キー', keyPrefix: 'mft_abcd', description: null,
  scopePermission: 'READ_ONLY', isActive: true, lastUsedAt: null as string | null, expiresAt: null, createdAt,
}
const endpoint = {
  id: 1, scopeType: 'TEAM', scopeId: 42, name: '通知先', url: 'https://example.com/hook', isActive: true,
  description: null, timeoutMs: 5000, eventTypes: ['team.member.joined'], createdAt,
  lastDeliveredAt: null as string | null, failureCount: 0,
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
const submit = () => wrapper!.get('form').trigger('submit')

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
    if (options?.method === 'POST') return { data: {} }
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

describe('作成・発行は、画面の slug を数値の ID にして送る', () => {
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

  it('配信ログに種別の訳と 成功・失敗・送信中 を出し、再送は失敗だけに出す', async () => {
    const log = { endpointId: 1, durationMs: null, sentAt: '2026-12-20T10:00:00' }
    lists.deliveries = [
      { ...log, id: 1, eventType: 'team.member.joined', statusCode: 200, status: 'SUCCESS' },
      { ...log, id: 2, eventType: 'team.member.left', statusCode: null, status: 'FAILED' },
      { ...log, id: 3, eventType: 'team.unknown.happened', statusCode: null, status: 'RETRYING' },
      { ...log, id: 4, eventType: 'team.member.joined', statusCode: 500, status: 'FAILED' },
    ]
    await mount(WebhookOutgoingTab)
    await click('配信ログ')
    const rows = wrapper!.findAll('[data-testid="webhook-delivery"]')
    const shown = rows.map((r) => r.text().replace(/\s+/g, ' '))
    expect(shown[0]).toMatch(/メンバー参加.*成功.*HTTP 200.*2026\/12\/20/)
    expect(shown[1]).toMatch(/メンバー退出.*失敗.*応答なし.*2026\/12\/20/)
    expect(shown[2]).toMatch(/team\.unknown\.happened.*送信中.*2026\/12\/20/)
    expect(shown[2]).not.toMatch(/失敗|応答なし/)
    expect(shown[3]).toMatch(/失敗.*HTTP 500/)
    expect(text()).not.toContain('タイムアウト')
    expect(shown.map((s) => s.includes('リトライ'))).toEqual([false, true, false, true])
  })
})
