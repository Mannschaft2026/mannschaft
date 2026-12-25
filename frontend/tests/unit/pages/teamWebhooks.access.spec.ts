import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import WebhooksPage from '~/pages/teams/[slug]/webhooks.vue'

/** チームの Webhook 画面は、対象チームの ADMIN / DEPUTY_ADMIN にだけ枠とボタンを出す（BE の認可と同じ基準）。 */
const { api, getTeam } = vi.hoisted(() => ({ api: vi.fn(), getTeam: vi.fn() }))
// 権限の API だけを api に渡す（機能フラグなど他の取得が Once の応答を消費しないように）
mockNuxtImport('useApi', () => () => (url: string) =>
  url.endsWith('/me/permissions') ? api(url) : Promise.resolve({ data: [] }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'my-team' }, query: {}, path: '/teams/my-team/webhooks' }))

let wrapper: VueWrapper
async function mount() {
  wrapper = await mountSuspended(WebhooksPage, {
    global: {
      stubs: {
        WebhookOutgoingTab: { template: '<div data-testid="outgoing" />' },
        WebhookIncomingTab: true, WebhookApiKeyTab: true, LoadingBounce: { template: '<div data-testid="loading" />' },
        PageHeader: { props: ['title'], template: '<h1>{{ title }}</h1>' },
      },
    },
  })
  await flushPromises()
}
const has = (id: string) => wrapper.find(`[data-testid="${id}"]`).exists()
const permissions = (roleName: string | null, scopeAdminOrDeputy: boolean) =>
  ({ data: { roleName, permissions: [], scopeAdmin: roleName === 'ADMIN', scopeAdminOrDeputy } })
const httpError = (status: number) => Object.assign(new Error('x'), { statusCode: status, response: { status } })

beforeEach(() => {
  api.mockReset()
  getTeam.mockReset().mockResolvedValue({ data: { id: 'my-team', numericId: 42 } })
})
afterEach(() => {
  wrapper.unmount()
  useAuthStore().user = null
})

it.each([['ADMIN'], ['DEPUTY_ADMIN']])('%s には画面を出す', async (role) => {
  api.mockResolvedValue(permissions(role, true))
  await mount()
  expect(has('outgoing')).toBe(true)
  expect(has('scope-not-found')).toBe(false)
})

it.each([['MEMBER'], ['SUPPORTER'], [null]])('%s（null は SYSTEM_ADMIN・非所属）には「見つかりません」だけを出す', async (role) => {
  api.mockResolvedValue(permissions(role, false))
  await mount()
  expect(has('scope-not-found')).toBe(true)
  expect(has('outgoing')).toBe(false)
  expect(wrapper.find('h1').exists()).toBe(false)
})

it('権限の取得が 403 なら「見つかりません」', async () => {
  api.mockRejectedValue(httpError(403))
  await mount()
  expect(has('scope-not-found')).toBe(true)
})

it('権限の取得中は読み込み中だけを出し、通信の失敗は権限なしと区別して再試行できる', async () => {
  api.mockRejectedValueOnce(httpError(500))
  await mount()
  expect(has('scope-not-found')).toBe(false)
  expect(has('outgoing')).toBe(false)

  let finish!: (value: unknown) => void
  api.mockReturnValueOnce(new Promise((resolve) => { finish = resolve }))
  await wrapper.get('button').trigger('click')
  await flushPromises()
  expect(has('loading')).toBe(true)
  expect(has('scope-not-found')).toBe(false)
  finish(permissions('ADMIN', true))
  await flushPromises()
  expect(has('outgoing')).toBe(true)
})

it('取得失敗の表示中に利用者が切り替わり、新しい利用者の取得が成功したら画面を出す', async () => {
  useAuthStore().user = { id: 1 } as never
  api.mockRejectedValueOnce(httpError(500))
  await mount()
  expect(has('outgoing')).toBe(false)

  api.mockResolvedValue(permissions('ADMIN', true))
  useAuthStore().user = { id: 2 } as never
  await flushPromises()
  expect(has('outgoing')).toBe(true)
})

it('利用者の切替後の自動取得が通信で失敗しても、「見つかりません」にせず再試行できる', async () => {
  useAuthStore().user = { id: 1 } as never
  api.mockResolvedValueOnce(permissions('ADMIN', true))
  await mount()
  expect(has('outgoing')).toBe(true)

  api.mockRejectedValueOnce(httpError(500))
  useAuthStore().user = { id: 2 } as never
  await flushPromises()
  expect(has('outgoing')).toBe(false)
  expect(has('scope-not-found')).toBe(false)

  api.mockResolvedValue(permissions('ADMIN', true))
  await wrapper.get('button').trigger('click')
  await flushPromises()
  expect(has('outgoing')).toBe(true)
})
