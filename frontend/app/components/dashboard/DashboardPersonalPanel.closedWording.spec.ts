// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount, type VueWrapper } from '@vue/test-utils'
import { computed, reactive, ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import DashboardPersonalPanel from './DashboardPersonalPanel.vue'

// 陣 A4-7 T5（CMP-261217-2355）: 「チーム・組織を見つける」の説明は、閉鎖中・未取得・失敗では
// サポーター申請（範囲外）に触れない `_closed` の文言にする。
const h = vi.hoisted(() => ({ open: { value: false } }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => h.open.value))
mockNuxtImport('useSpotlightApi', () => () => ({ fetchContent: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { fullName: 'テスト' } }))
mockNuxtImport('useTeamStore', () => () => reactive({ myTeams: [], fetchMyTeams: vi.fn() }))
mockNuxtImport('useOrganizationStore', () => () => ({ fetchMyOrganizations: vi.fn() }))
mockNuxtImport('provideInitialPersonalActionRequired', () => () => vi.fn())
mockNuxtImport('useGreeting', () => () => 'こんにちは')
mockNuxtImport('useTimedMessage', () => () => '')
mockNuxtImport('useDashboardWidgets', () => () => ({
  sortedWidgets: computed(() => []), visibleWidgets: computed(() => []), isVisible: vi.fn(),
  toggleWidget: vi.fn(), reorder: vi.fn(), ready: ref(true),
}))

let wrapper: VueWrapper | undefined
async function render() {
  wrapper = shallowMount(DashboardPersonalPanel, { global: { mocks: { $t: (k: string) => k } } })
  await flushPromises()
  return wrapper
}
beforeEach(() => { h.open.value = false })
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

describe('DashboardPersonalPanel の find_team_description', () => {
  it('開放していない間は _closed の文言を出す', async () => {
    const text = (await render()).text()
    expect(text).toContain('dashboard.personal.find_team_description_closed')
  })

  it('開放中は従来の文言を出す', async () => {
    h.open.value = true
    const text = (await render()).text()
    expect(text).toContain('dashboard.personal.find_team_description')
    expect(text).not.toContain('find_team_description_closed')
  })
})
