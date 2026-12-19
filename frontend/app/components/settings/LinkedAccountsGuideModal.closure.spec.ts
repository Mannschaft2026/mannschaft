// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, ref } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import LinkedAccountsGuideModal from './LinkedAccountsGuideModal.vue'

// 先行リリース A4-5 T4（AC-2e）: 閉鎖・未取得・取得失敗ではヘルプに LINE を勧める説明を描かない。
const h = vi.hoisted(() => ({ open: null as unknown as { value: boolean } }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => h.open.value))

let wrapper: VueWrapper | undefined
function render() {
  wrapper = mount(LinkedAccountsGuideModal, {
    props: { visible: true },
    global: { mocks: { $t: (key: string) => key }, stubs: { Dialog: { template: '<div><slot /></div>' } } },
  })
  return wrapper
}
beforeEach(() => { h.open = ref(true) })
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

describe('LinkedAccountsGuideModal の LINE 説明（AC-2e）', () => {
  it('閉鎖中は LINE の説明を描かず、Google・Apple は残す', () => {
    h.open = ref(false)
    const text = render().text()
    expect(text).not.toContain('settings.linked_accounts.guide.line_title')
    expect(text).not.toContain('settings.linked_accounts.guide.line_desc')
    expect(text).toContain('settings.linked_accounts.guide.google_title')
    expect(text).toContain('settings.linked_accounts.guide.apple_title')
  })

  it('開放中は LINE の説明を描く（対照）', () => {
    const text = render().text()
    expect(text).toContain('settings.linked_accounts.guide.line_title')
  })
})
