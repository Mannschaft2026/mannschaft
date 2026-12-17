// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { computed } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import SpotlightSlot from './SpotlightSlot.vue'
import type { SpotlightItem } from '~/composables/useSpotlightApi'

// 先行リリース A4-5 T2（AC-1b）: 広告のケバブ（広告主の非表示・通報）は範囲外。
// 閉鎖・未取得・取得失敗では出さず、ad-preferences・ad-reports の要求は 0 件。
const h = vi.hoisted(() => ({
  open: true,
  getPreferences: vi.fn(),
  updatePreferences: vi.fn(),
}))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => h.open))
mockNuxtImport('useAdPreferencesApi', () => () => ({ getPreferences: h.getPreferences, updatePreferences: h.updatePreferences }))
mockNuxtImport('useSpotlightApi', () => () => ({ recordView: vi.fn(), recordVisit: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const houseItem = {
  source: 'HOUSE',
  house: {
    creativeId: 1, campaignId: 2, advertiserAccountId: 3, advertiserName: '広告主', title: '広告タイトル',
    destinationUrl: 'https://example.com', imageUrl: null, altText: null,
  },
} as unknown as SpotlightItem

let wrapper: VueWrapper | undefined
function render() {
  wrapper = mount(SpotlightSlot, {
    props: { item: houseItem, placement: 'DASHBOARD_TILE' },
    global: { stubs: { AdReportModal: true, GuardedLink: true } },
  })
  return wrapper
}

beforeEach(() => { h.open = true; h.getPreferences.mockReset(); h.updatePreferences.mockReset() })
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

describe('SpotlightSlot 閉鎖中の広告メニュー（AC-1b）', () => {
  it('閉鎖中は広告本文・広告ラベルを残し、ケバブ・通報モーダルを出さない', () => {
    h.open = false
    const view = render()
    expect(view.find('[data-testid="spotlight-house"]').exists()).toBe(true)
    expect(view.find('[data-testid="spotlight-label"]').exists()).toBe(true)
    expect(view.find('[data-testid="spotlight-menu-button"]').exists()).toBe(false)
    expect(view.find('ad-report-modal-stub').exists()).toBe(false)
    expect(h.getPreferences).toHaveBeenCalledTimes(0)
    expect(h.updatePreferences).toHaveBeenCalledTimes(0)
  })

  it('開放中はケバブと通報モーダルを出す', () => {
    const view = render()
    expect(view.find('[data-testid="spotlight-menu-button"]').exists()).toBe(true)
    expect(view.find('ad-report-modal-stub').exists()).toBe(true)
  })

  it('開放中は広告主の非表示で現在値を取得する（対照）', async () => {
    const view = render()
    await view.get('[data-testid="spotlight-menu-button"]').trigger('click')
    await view.get('[data-testid="spotlight-hide-advertiser"]').trigger('click')
    // 開放中は従来どおり現在値を取得する（対照）
    expect(h.getPreferences).toHaveBeenCalledTimes(1)
  })
})
