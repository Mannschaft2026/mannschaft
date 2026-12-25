import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import WebhookApiKeyTab from '~/components/webhooks/WebhookApiKeyTab.vue'
import WebhookIncomingTab from '~/components/webhooks/WebhookIncomingTab.vue'
import WebhookOutgoingTab from '~/components/webhooks/WebhookOutgoingTab.vue'

/**
 * Webhook 画面と BE の契約（URL・本文・応答の項目名）。通信の関数（useApi）だけを差し替え、
 * 応答は BE の DTO と同じ形で返す。BE 側は WebhookScreenContractIT が同じ項目名を固定している。
 */
const { api, getTeam } = vi.hoisted(() => ({ api: vi.fn(), getTeam: vi.fn() }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useTeamApi', () => () => ({ getTeam }))

const ISSUED = {
  id: 3, scopeType: 'TEAM', scopeId: 42, name: '連携キー', keyPrefix: 'mft_1234', description: null,
  permissions: ['read:members', 'write:posts'], expiresAt: null, createdAt: '2026-12-01T00:00:00',
}
const KEY = { ...ISSUED, isActive: true, lastUsedAt: '2026-12-24T00:00:00' }
const ENDPOINT = {
  id: 1, scopeType: 'TEAM', scopeId: 42, name: '通知先', url: 'https://example.com/hook', isActive: true,
  description: null, timeoutMs: 5000, eventTypes: [], createdAt: '2026-12-01T00:00:00',
}
let lists: Record<string, unknown[]>
let posted: { url: string; body: Record<string, unknown> }[]

const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper
async function mount(tab: Component) {
  wrapper = await mountSuspended(tab, {
    props: { scopeType: 'TEAM', scopeId: 'my-team' },
    global: { stubs: { Dialog: Overlay, Drawer: Overlay } },
  })
  await flushPromises()
}
async function click(label: string) {
  await wrapper.findAll('button').find((b) => b.text() === label)!.trigger('click')
  await flushPromises()
}
const text = () => wrapper.text().replace(/\s+/g, ' ')

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  lists = {}
  posted = []
  getTeam.mockResolvedValue({ data: { id: 'my-team', numericId: 42 } })
  api.mockImplementation(async (url: string, options?: { method?: string; body?: Record<string, unknown> }) => {
    if (options?.method === 'POST') {
      posted.push({ url, body: options.body! })
      return { data: url === '/api/api-keys' ? { ...ISSUED, rawKey: 'mft_dummy-raw-key' } : {} }
    }
    return { data: lists[url.split('?')[0]!] ?? [] }
  })
})
afterEach(() => wrapper.unmount())

it.each<[string, Component, string, string, string, Record<string, string>]>([
  ['送信Webhook', WebhookOutgoingTab, '/api/webhooks/endpoints', '追加', '例: Slack通知', { 'https://example.com/webhook': 'https://example.com/new' }],
  ['受信Webhook', WebhookIncomingTab, '/api/webhooks/incoming', '追加', '例: GitHub連携', {}],
  ['APIキー', WebhookApiKeyTab, '/api/api-keys', '発行', '例: 外部連携システム', {}],
])('%s: slug の画面から作成しても、本文の scopeId は数値 ID で送る', async (_, tab, url, add, name, others) => {
  await mount(tab)
  await click(add)
  for (const [placeholder, value] of Object.entries({ [name]: '新規', ...others })) {
    await wrapper.get(`input[placeholder="${placeholder}"]`).setValue(value)
  }
  await wrapper.get('form').trigger('submit')
  await vi.waitFor(() => expect(posted).toHaveLength(1))
  expect(posted[0]).toMatchObject({ url, body: { scopeType: 'TEAM', scopeId: 42, name: '新規' } })
})

describe('APIキー', () => {
  it('発行したキーの値を表示し、その値をコピーする', async () => {
    const writeText = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue()
    await mount(WebhookApiKeyTab)
    await click('発行')
    await wrapper.get('input[placeholder="例: 外部連携システム"]').setValue('新規')
    await wrapper.get('form').trigger('submit')
    await vi.waitFor(() => expect(text()).toContain('mft_dummy-raw-key'))
    await wrapper.get('button .pi-copy').trigger('click')
    expect(writeText).toHaveBeenCalledWith('mft_dummy-raw-key')
    writeText.mockRestore()
  })

  it('一覧に権限・最終使用・状態を出し、権限の記録が無いキーは「—」にする', async () => {
    lists['/api/api-keys'] = [KEY, { ...KEY, id: 4, permissions: [], lastUsedAt: null, isActive: false }]
    await mount(WebhookApiKeyTab)
    const [used, legacy] = wrapper.findAll('tbody tr').map((r) => r.text())
    expect(used).toContain('read:members')
    expect(used).toContain('write:posts')
    expect(used).toContain('有効')
    expect(used).not.toContain('未使用')
    expect(legacy).toMatch(/—.*未使用.*無効/s)
  })
})

it('配信ログ: 種別・結果・日時を出し、リトライは失敗した配信だけに出す', async () => {
  lists['/api/webhooks/endpoints'] = [ENDPOINT]
  const log = { endpointId: 1, durationMs: null, sentAt: '2026-12-24T09:30:00' }
  lists['/api/webhooks/endpoints/1/deliveries'] = [
    { ...log, id: 1, eventType: 'team.member.joined', statusCode: 200, status: 'SUCCESS' },
    { ...log, id: 2, eventType: 'team.member.left', statusCode: 500, status: 'FAILED' },
    { ...log, id: 3, eventType: 'team.post.published', statusCode: null, status: 'RETRYING' },
  ]
  await mount(WebhookOutgoingTab)
  await click('配信ログ')
  expect(text()).toMatch(/team\.member\.joined ?成功 ?HTTP 200.*team\.member\.left ?失敗 ?HTTP 500.*team\.post\.published ?送信中/)
  expect(text()).toContain('2026')
  expect(text()).not.toContain('Invalid')
  expect(text()).not.toContain('タイムアウト')
  expect(wrapper.findAll('button').filter((b) => b.text() === 'リトライ')).toHaveLength(1)
})
