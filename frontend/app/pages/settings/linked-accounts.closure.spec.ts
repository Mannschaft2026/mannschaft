// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, ref } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import LinkedAccountsPage from './linked-accounts.vue'

// 先行リリース A4-5 T4（AC-2a〜2e・P2-13）: /settings/linked-accounts。
// 閉鎖・未取得・取得失敗では LINE の節・ヘルプの説明を描かず、状態取得・解除の要求は 0 件。OAuth 一覧は LINE と独立に出す。
const h = vi.hoisted(() => ({
  open: null as unknown as { value: boolean },
  getOAuthProviders: vi.fn(),
  getLineStatus: vi.fn(),
  unlinkLine: vi.fn(),
  error: vi.fn(),
}))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => h.open.value))
mockNuxtImport('useUserSettingsApi', () => () => ({
  getOAuthProviders: h.getOAuthProviders,
  unlinkOAuthProvider: vi.fn(),
  getLineStatus: h.getLineStatus,
  unlinkLine: h.unlinkLine,
  getOAuthLinkAuthUrl: vi.fn(),
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: h.error }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (s: string) => s }))
mockNuxtImport('useRoute', () => () => ({ query: {} }))
mockNuxtImport('useRouter', () => () => ({ replace: vi.fn() }))

const SectionCard = { props: ['title'], template: '<section :data-title="title"><slot /></section>' }
let wrapper: VueWrapper | undefined
async function render() {
  wrapper = mount(LinkedAccountsPage, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        SectionCard,
        PageHeader: true,
        PageLoading: true,
        LinkedAccountsGuideModal: true,
        Button: { template: '<button />' },
        Checkbox: true,
      },
    },
  })
  await flushPromises()
  return wrapper
}
const google = { provider: 'GOOGLE', providerEmail: 'a@example.com', connectedAt: '2026-01-01T00:00:00' }
beforeEach(() => {
  h.open = ref(true)
  for (const fn of [h.getOAuthProviders, h.getLineStatus, h.unlinkLine, h.error]) fn.mockReset()
  h.getOAuthProviders.mockResolvedValue({ data: [google] })
  h.getLineStatus.mockResolvedValue({ data: { isLinked: true, lineUserId: 'U1', displayName: 'taro', pictureUrl: null, statusMessage: null, isActive: true, linkedAt: '2026-01-01T00:00:00' } })
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

describe('linked-accounts の閉鎖中の LINE（AC-2a〜2e）', () => {
  it('閉鎖中は OAuth 一覧だけ出し、LINE の節を描かず状態取得も 0 件', async () => {
    h.open = ref(false)
    const view = await render()
    expect(view.text()).toContain('a@example.com')
    expect(view.find('[data-title="settings.linked_accounts.line_section_title"]').exists()).toBe(false)
    expect(h.getOAuthProviders).toHaveBeenCalledTimes(1)
    expect(h.getLineStatus).toHaveBeenCalledTimes(0)
    expect(h.unlinkLine).toHaveBeenCalledTimes(0)
    expect(h.error).toHaveBeenCalledTimes(0)
  })

  it('LINE の取得が失敗しても OAuth 一覧は残る（AC-2c）', async () => {
    h.getLineStatus.mockRejectedValue(new Error('boom'))
    const view = await render()
    expect(view.text()).toContain('a@example.com')
    expect(h.error).toHaveBeenCalledWith('settings.linked_accounts.toast.line_load_error')
  })

  it('開放中は LINE の節と状態取得がある（対照）', async () => {
    const view = await render()
    expect(view.find('[data-title="settings.linked_accounts.line_section_title"]').exists()).toBe(true)
    expect(h.getLineStatus).toHaveBeenCalledTimes(1)
  })

  it('取得中は未連携の案内を出さない（連携済みの人に誤案内しない）', async () => {
    h.getLineStatus.mockReturnValue(new Promise(() => {}))
    wrapper = mount(LinkedAccountsPage, { global: { mocks: { $t: (key: string) => key }, stubs: { SectionCard, PageHeader: true, PageLoading: true, LinkedAccountsGuideModal: true, Button: { template: '<button />' }, Checkbox: true } } })
    await flushPromises()
    expect(wrapper.text()).not.toContain('settings.linked_accounts.line_not_linked')
  })

  it('LINE の取得失敗では未連携の案内を出さず、失敗の表示にする', async () => {
    h.getLineStatus.mockRejectedValue(new Error('boom'))
    const view = await render()
    expect(view.text()).not.toContain('settings.linked_accounts.line_not_linked')
    expect(view.find('[data-testid="line-load-failed"]').exists()).toBe(true)
  })
})
