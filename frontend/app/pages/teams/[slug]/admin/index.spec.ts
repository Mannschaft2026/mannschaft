// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import en from '~/locales/en/admin_console.json'
import { mockComponent, mockNuxtImport } from '@nuxt/test-utils/runtime'
import TeamAdmin from './index.vue'
import OrganizationAdmin from '~/pages/organizations/[slug]/admin/index.vue'
import { createPinia, setActivePinia } from 'pinia'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

// 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開・機能別キーは全 ON にして従来の導線を検証する（閉鎖中は tests/unit/components/scope-admin-closed-links.spec.ts 等で検証）。
beforeEach(() => {
  setActivePinia(createPinia())
  const store = useFeatureFlagStore()
  store.closureState = 'open'
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
})

mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'sample' } }))
// 素の mount では Nuxt のルーターが無いので、数値スコープ ID の解決は差し替える（ダッシュボードのカードは別テスト）
mockNuxtImport('useAlignedScopeNumericId', () => () => ({
  alignedNumericScopeId: ref(null),
  loadError: ref(null),
  ensureLoaded: vi.fn().mockResolvedValue({ ok: true }),
}))
mockComponent('NuxtLink', async () => (await import('vue-router')).RouterLink)

mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(true),
  isAdminOrDeputy: ref(true),
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))
mockNuxtImport('useScopeTabApi', () => () => ({
  getAdminActionRequired: vi.fn().mockResolvedValue({ totalPending: 0, domains: [] }),
}))

const createTestI18n = () => createI18n({
  legacy: false,
  locale: 'en',
  messages: { ja: {}, en, zh: {}, ko: {}, es: {}, de: {} },
})

describe('管理コンソール設定カード', () => {
  it.each([
    ['teams', TeamAdmin],
    ['organizations', OrganizationAdmin],
  ] as const)('%sの設定カードは個別設定ではなく集約ハブを指す', async (scope, component) => {
    const router = createRouter({ history: createMemoryHistory(), routes: [] })
    const wrapper = mount(component, {
      global: {
        plugins: [
          router,
          createTestI18n(),
        ],
      },
    })
    await flushPromises()
    expect(wrapper.find(`a[href="/${scope}/sample/admin/settings"]`).exists()).toBe(true)
    expect(wrapper.find(`a[href="/${scope}/sample/admin/person-reports"]`).exists()).toBe(true)
  })
  it.each(['teams', 'organizations'] as const)('%s hides the person reports link while closed', async (scope) => {
    useFeatureFlagStore().closureState = 'closed'
    const component = scope === 'teams' ? TeamAdmin : OrganizationAdmin
    const router = createRouter({ history: createMemoryHistory(), routes: [] })
    const wrapper = mount(component, { global: { plugins: [router, createTestI18n()] } })
    await flushPromises()
    expect(wrapper.find(`a[href="/${scope}/sample/admin/person-reports"]`).exists()).toBe(false)
    expect(wrapper.find(`a[href="/${scope}/sample/admin/settings"]`).exists()).toBe(true)
  })

})
