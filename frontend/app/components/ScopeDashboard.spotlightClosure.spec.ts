// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { computed, ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createPinia, setActivePinia } from 'pinia'
import ScopeDashboard from './ScopeDashboard.vue'

// 先行リリース A4-5 T2（AC-1a）: 広告枠 Spotlight は範囲外。閉鎖・未取得・取得失敗では描かず、取得も 0 件。
const h = vi.hoisted(() => ({ open: false, fetchContent: vi.fn() }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => h.open))
mockNuxtImport('useSpotlightApi', () => () => ({ fetchContent: h.fetchContent }))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  isVisible: vi.fn(() => true), ready: ref(true), loading: ref(false), error: ref(null), refresh: vi.fn(),
}))
mockNuxtImport('useDashboardWidgets', () => () => ({
  sortedWidgets: computed(() => []), visibleWidgets: computed(() => []), isVisible: vi.fn(),
  toggleWidget: vi.fn(), reorder: vi.fn(), ready: ref(true),
}))

const item = { source: 'HOUSE', house: { creativeId: 1 } }
let wrapper: VueWrapper | undefined
function render() {
  setActivePinia(createPinia())
  wrapper = mount(ScopeDashboard, {
    shallow: true,
    props: { scopeType: 'team', scopeId: 'slug', scopeNumericId: '12', viewerRole: 'MEMBER' },
    global: { mocks: { $t: (k: string) => k } },
  })
  return wrapper
}
beforeEach(() => { h.open = false; h.fetchContent.mockReset().mockResolvedValue([item, item]) })
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

describe('ScopeDashboard の広告枠（AC-1a）', () => {
  it('閉鎖中は取得せず描かない', async () => {
    const view = render()
    await flushPromises()
    expect(h.fetchContent).toHaveBeenCalledTimes(0)
    expect(view.findComponent({ name: 'WidgetSpotlightPrimary' }).exists()).toBe(false)
    expect(view.findComponent({ name: 'WidgetSpotlightSecondary' }).exists()).toBe(false)
  })

  it('開放中は 1 回取得して 2 枠を描く', async () => {
    h.open = true
    const view = render()
    await flushPromises()
    expect(h.fetchContent).toHaveBeenCalledTimes(1)
    expect(view.findComponent({ name: 'WidgetSpotlightPrimary' }).exists()).toBe(true)
    expect(view.findComponent({ name: 'WidgetSpotlightSecondary' }).exists()).toBe(true)
  })
})
