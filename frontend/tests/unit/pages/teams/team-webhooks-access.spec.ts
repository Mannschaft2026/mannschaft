import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import WebhooksPage from '~/pages/teams/[slug]/webhooks.vue'

/**
 * チームの Webhook 画面の権限（組織の org-role-guard と同じ isAdmin）。
 * ADMIN 以外には共通の「見つかりません」だけを出し、タブを描かない（＝ Webhook の API を呼ばない）。
 */
const mocks = vi.hoisted(() => ({
  getTeam: vi.fn(),
  api: vi.fn(),
  route: { path: '/teams/a/webhooks', params: { slug: 'a' }, query: {}, hash: '' },
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useRoute', () => () => mocks.route)
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))

const stub = (testid: string) => defineComponent({ setup: () => () => h('div', { 'data-testid': testid }) })
const PassThrough = defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) })
const ErrorState = defineComponent({
  emits: ['retry'],
  setup: (_, { emit }) => () => h('button', { 'data-testid': 'error', onClick: () => emit('retry') }),
})
function mountPage() {
  return mount(WebhooksPage, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        Tabs: PassThrough, TabList: PassThrough, Tab: stub('tab'), TabPanels: PassThrough, TabPanel: PassThrough,
        WebhookOutgoingTab: stub('body'), WebhookIncomingTab: stub('body'), WebhookApiKeyTab: stub('body'),
        ScopeNotFound: stub('scope-not-found'), DashboardErrorState: ErrorState,
        LoadingBounce: stub('loading'), PageLoading: stub('loading'), PageHeader: true,
      },
    },
  })
}
type Page = ReturnType<typeof mountPage>
const count = (page: Page, id: string) => page.findAll(`[data-testid="${id}"]`).length
/** 出ているのは kind だけで、本文（タブ）は無い。 */
function expectOnly(page: Page, kind: 'loading' | 'scope-not-found' | 'error') {
  expect(count(page, kind)).toBe(1)
  for (const other of ['loading', 'scope-not-found', 'error', 'body', 'tab'].filter((k) => k !== kind)) {
    expect(count(page, other), other).toBe(0)
  }
}
const role = (roleName: string | null) => ({ data: { roleName, permissions: [] } })

beforeEach(() => {
  vi.resetAllMocks()
  setActivePinia(createPinia())
  mocks.route = reactive({ path: '/teams/a/webhooks', params: { slug: 'a' }, query: {}, hash: '' })
  mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 42 } })
})

describe('チームの Webhook 画面の権限', () => {
  it('ADMIN: 3つのタブを出す', async () => {
    mocks.api.mockResolvedValue(role('ADMIN'))
    const page = mountPage()
    await flushPromises()
    expect(count(page, 'tab')).toBe(3)
    expect(count(page, 'body')).toBe(3)
    expect(count(page, 'scope-not-found')).toBe(0)
  })

  it.each([
    ['MEMBER', 'MEMBER'], ['DEPUTY_ADMIN', 'DEPUTY_ADMIN'], ['SUPPORTER', 'SUPPORTER'],
    ['非所属・SYSTEM_ADMIN 単独（ロールなし）', null], ['旧 BE の SYSTEM_ADMIN', 'SYSTEM_ADMIN'],
  ])('%s: 「見つかりません」だけを出す', async (_, roleName) => {
    mocks.api.mockResolvedValue(role(roleName))
    const page = mountPage()
    await flushPromises()
    expectOnly(page, 'scope-not-found')
  })

  it.each([403, 404])('権限の取得が %i: 「見つかりません」を出す', async (status) => {
    mocks.api.mockRejectedValue({ response: { status } })
    const page = mountPage()
    await flushPromises()
    expectOnly(page, 'scope-not-found')
  })

  it.each([
    ['5xx', { response: { status: 503 } }], ['通信断', new TypeError('Failed to fetch')],
  ])('権限の取得が %s: 権限なしに倒さずエラーを出し、再試行で開ける', async (_, error) => {
    mocks.api.mockRejectedValueOnce(error)
    const page = mountPage()
    await flushPromises()
    expectOnly(page, 'error')
    mocks.api.mockResolvedValue(role('ADMIN'))
    await page.get('[data-testid="error"]').trigger('click')
    await flushPromises()
    expect(count(page, 'body')).toBe(3)
    expect(count(page, 'error')).toBe(0)
  })

  it('判定が終わるまでは読み込み中だけを出す', async () => {
    let answer!: (value: unknown) => void
    mocks.api.mockReturnValue(new Promise((resolve) => { answer = resolve }))
    const page = mountPage()
    await flushPromises()
    expectOnly(page, 'loading')
    answer(role('ADMIN'))
    await flushPromises()
    expect(count(page, 'body')).toBe(3)
  })

  it('ADMIN のチームから別のチームへ切り替えると、前の判定を残さず判定し直す', async () => {
    mocks.api.mockResolvedValue(role('ADMIN'))
    const page = mountPage()
    await flushPromises()
    expect(count(page, 'body')).toBe(3)

    let answer!: (value: unknown) => void
    mocks.api.mockReturnValue(new Promise((resolve) => { answer = resolve }))
    mocks.route.params.slug = 'b'
    await flushPromises()
    expectOnly(page, 'loading')
    answer(role('MEMBER'))
    await flushPromises()
    expectOnly(page, 'scope-not-found')
    expect(mocks.api.mock.lastCall![0]).toBe('/api/v1/teams/b/me/permissions')
  })
})
