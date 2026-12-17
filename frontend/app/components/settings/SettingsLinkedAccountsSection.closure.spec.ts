// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, ref } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import SettingsLinkedAccountsSection from './SettingsLinkedAccountsSection.vue'

// 先行リリース A4-5 T4（AC-2a・2e）: account.vue の連携節。閉鎖・未取得・取得失敗では LINE の節を描かず、OAuth 一覧は残す。
const h = vi.hoisted(() => ({ open: null as unknown as { value: boolean } }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => h.open.value))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (s: string) => s }))

const SectionCard = { props: ['title'], template: '<section :data-title="title"><slot /></section>' }
let wrapper: VueWrapper | undefined
function render() {
  wrapper = mount(SettingsLinkedAccountsSection, {
    props: {
      oauthProviders: [{ provider: 'GOOGLE', providerEmail: 'a@example.com', connectedAt: '2026-01-01T00:00:00' }],
      lineStatus: { isLinked: true, lineUserId: 'U1', displayName: 'taro', pictureUrl: null, linkedAt: '2026-01-01T00:00:00' },
    },
    global: { mocks: { $t: (key: string) => key }, stubs: { SectionCard, Button: { template: '<button />' } } },
  })
  return wrapper
}
beforeEach(() => { h.open = ref(true) })
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

describe('SettingsLinkedAccountsSection の LINE 節（AC-2a・2e）', () => {
  it('閉鎖中は LINE の節を描かず、OAuth 一覧は残す', () => {
    h.open = ref(false)
    const view = render()
    expect(view.find('[data-title="settings.linked_accounts.line_section_title"]').exists()).toBe(false)
    expect(view.find('[data-title="settings.linked_accounts.oauth_section_title"]').exists()).toBe(true)
    expect(view.text()).toContain('a@example.com')
    expect(view.text()).not.toContain('taro')
  })

  it('開放中は LINE の節を描く（対照）', () => {
    const view = render()
    expect(view.find('[data-title="settings.linked_accounts.line_section_title"]').exists()).toBe(true)
    expect(view.text()).toContain('taro')
  })
})
