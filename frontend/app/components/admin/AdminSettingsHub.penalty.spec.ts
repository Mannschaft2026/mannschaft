// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter, RouterLink } from 'vue-router'
import PrimeVue from 'primevue/config'
import en from '~/locales/en/common.json'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'

/**
 * CMP-261005-2103 I1/I3: スコープの管理メニュー（設定ハブ）から
 * 無断欠席管理（/scopes/{TYPE}/{数値ID}/no-shows）と
 * ペナルティ設定（/scopes/{TYPE}/{数値ID}/penalty-settings）へ到達できること。
 *
 * /scopes/ 配下の scopeId には ScopeSlugIdConverter がかかり、slug は TEAM として解決されるため、
 * 導線は slug ではなく、共通の数値スコープ ID 解決（useAlignedScopeNumericId）が確認済みの数値 ID を渡す。
 * この spec では解決結果（alignedNumericScopeId）を固定して、導線側の条件だけを検証する。
 */
const state = vi.hoisted(() => ({
  role: 'ADMIN',
  permissions: vi.fn(),
  probe: vi.fn(),
  numericId: null as number | null,
  listError: null as unknown,
  recruitmentEnabled: true,
}))

mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref(state.role),
  isScopeAdmin: ref(state.role === 'ADMIN'),
  // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
  canManageConfirmable: ref(state.role === 'ADMIN'),
  can: () => false,
  loadPermissions: state.permissions,
}))
mockNuxtImport('useAlignedScopeNumericId', () => () => ({
  numericScopeId: ref(state.numericId),
  alignedNumericScopeId: ref(state.numericId),
  scopeName: ref(''),
  loadError: ref(state.listError),
  ensureLoaded: vi.fn(),
  align: () => {},
}))
mockNuxtImport('useScopeStore', () => () => ({
  current: { type: 'personal', id: null, name: '' },
  setTeamScope: vi.fn(),
  setOrganizationScope: vi.fn(),
}))
mockNuxtImport('useModuleApi', () => () => ({ getTeamModules: async () => ({ data: [] }) }))
mockNuxtImport('useOrganizationModuleApi', () => () => ({ getOrganizationModules: async () => [] }))
mockNuxtImport('useFeatureFlagStore', () => () => ({
  // 閉鎖状態の取得済み（open）。共通部品 useRouteAvailability が参照する
  closureState: 'open',
  publicLoaded: true,
  isEnabled: (key: string) => key === 'FEATURE_RECRUITMENT_ENABLED' && state.recruitmentEnabled,
  loadPublicFlags: vi.fn(),
}))
mockNuxtImport('useScopeTabApi', () => () => ({ getAdminActionRequired: state.probe }))

const AdminSettingsHub = (await import('./AdminSettingsHub.vue')).default

const NUMERIC_ID = 42

async function mountHub(scopeType: 'team' | 'organization') {
  const router = createRouter({ history: createMemoryHistory(), routes: [] })
  const wrapper = mount(AdminSettingsHub, {
    props: { scopeType, slug: 'sample' },
    global: {
      plugins: [
        router,
        PrimeVue,
        createI18n({
          legacy: false,
          locale: 'en',
          missingWarn: false,
          fallbackWarn: false,
          messages: { ja: {}, en, zh: {}, ko: {}, es: {}, de: {} },
        }),
      ],
      stubs: { NuxtLink: RouterLink, PageHeader: true },
    },
  })
  await flushPromises()
  return wrapper
}

const cases = [
  ['team', 'TEAM', NUMERIC_ID],
  ['organization', 'ORGANIZATION', NUMERIC_ID],
] as const

describe('無断欠席・ペナルティ管理への導線（CMP-261005-2103）', () => {
  beforeEach(() => {
    state.role = 'ADMIN'
    state.recruitmentEnabled = true
    state.permissions.mockReset().mockResolvedValue({ ok: true })
    state.probe.mockReset().mockRejectedValue({ statusCode: 403 })
    state.numericId = NUMERIC_ID
    state.listError = null
  })

  describe.each(['ADMIN', 'DEPUTY_ADMIN'])('I1: %s', (role) => {
    it.each(cases)(
      'I1: %s の管理メニューに無断欠席管理とペナルティ設定へのリンクが数値IDで出る',
      async (scopeType, apiScopeType, numericId) => {
        state.role = role
        const wrapper = await mountHub(scopeType)
        // 前提: 管理メニュー自体は描画されている（既存の公開設定リンク）
        const scopePath = scopeType === 'team' ? 'teams' : 'organizations'
        expect(wrapper.find(`a[href="/${scopePath}/sample/settings/public-settings"]`).exists()).toBe(true)
        expect(
          wrapper.find(`a[href="/scopes/${apiScopeType}/${numericId}/no-shows"]`).exists(),
        ).toBe(true)
        expect(
          wrapper.find(`a[href="/scopes/${apiScopeType}/${numericId}/penalty-settings"]`).exists(),
        ).toBe(true)
        // slug を /scopes/ 配下へ渡すと ScopeSlugIdConverter が TEAM として解決し別スコープを誤照会しうる
        expect(wrapper.find('a[href^="/scopes/"][href*="/sample/"]').exists()).toBe(false)
      },
    )
  })

  describe.each(['MEMBER', 'SUPPORTER', 'GUEST'])('I3: %s', (role) => {
    it.each(cases)('I3: %s の管理メニューに無断欠席・ペナルティ管理の導線を出さない', async (scopeType) => {
      state.role = role
      const wrapper = await mountHub(scopeType)
      expect(wrapper.find('a[href$="/no-shows"]').exists()).toBe(false)
      expect(wrapper.find('a[href$="/penalty-settings"]').exists()).toBe(false)
    })
  })

  describe('機能ゲート・失敗の局所化', () => {
    it.each(cases)('%s: 募集機能フラグ OFF では ADMIN でも導線を出さない', async (scopeType) => {
      state.recruitmentEnabled = false
      const wrapper = await mountHub(scopeType)
      const scopePath = scopeType === 'team' ? 'teams' : 'organizations'
      expect(wrapper.find(`a[href="/${scopePath}/sample/settings/public-settings"]`).exists()).toBe(true)
      expect(wrapper.find('a[href$="/no-shows"]').exists()).toBe(false)
      expect(wrapper.find('a[href$="/penalty-settings"]').exists()).toBe(false)
    })

    it.each(cases)('%s: 数値 ID を確認できない間（所属一覧の取得失敗）も既存リンクは残り、導線だけ消えてエラーが出る', async (scopeType) => {
      state.numericId = null
      state.listError = { statusCode: 500 }
      const wrapper = await mountHub(scopeType)
      const scopePath = scopeType === 'team' ? 'teams' : 'organizations'
      expect(wrapper.find(`a[href="/${scopePath}/sample/settings/public-settings"]`).exists()).toBe(true)
      expect(wrapper.find('a[href$="/no-shows"]').exists()).toBe(false)
      expect(wrapper.find('a[href$="/penalty-settings"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="admin-settings-hub-scope-list-error"]').exists()).toBe(true)
    })

    it.each(cases)('%s: 純 SYSTEM_ADMIN（スコープ管理権なし）には導線を出さない', async (scopeType) => {
      state.role = 'SYSTEM_ADMIN'
      const wrapper = await mountHub(scopeType)
      expect(wrapper.find('a[href$="/no-shows"]').exists()).toBe(false)
      expect(wrapper.find('a[href$="/penalty-settings"]').exists()).toBe(false)
    })
  })
})
