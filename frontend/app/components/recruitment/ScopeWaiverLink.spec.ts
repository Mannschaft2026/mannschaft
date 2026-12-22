import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, reactive, unref } from 'vue'
import type { Ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import ScopeWaiverLink from './ScopeWaiverLink.vue'
import NoShowsPage from '~/pages/scopes/[scopeType]/[scopeId]/no-shows.vue'
import PenaltySettingsPage from '~/pages/scopes/[scopeType]/[scopeId]/penalty-settings.vue'

const state = vi.hoisted(() => ({
  system: false, teamFetch: vi.fn(), orgFetch: vi.fn(), api: { getNoShowsByScope: vi.fn(), getPenaltySetting: vi.fn(), getScopePenalties: vi.fn() },
  teams: [{ id: 42, slug: 'team-forty-two' }, { id: 99, slug: '42' }], orgs: [{ id: 42, slug: 'org-forty-two' }],
}))
const data = reactive(state)
const params = reactive({ scopeType: 'TEAM', scopeId: '42' })
mockNuxtImport('useRoute', () => () => ({ params }))
mockNuxtImport('useFeatureFlagStore', () => () => ({ publicLoaded: true, isEnabled: () => true }))
mockNuxtImport('useAuthStore', () => () => ({ get isSystemAdmin() { return data.system }, isAuthenticated: false, loadFromStorage: vi.fn() }))
mockNuxtImport('useTeamStore', () => () => ({ get myTeams() { return data.teams }, fetchMyTeamsWithResult: data.teamFetch }))
mockNuxtImport('useOrganizationStore', () => () => ({ get myOrganizations() { return data.orgs }, fetchMyOrganizations: data.orgFetch }))
mockNuxtImport('useNoShowWaiverHeader', () => (type: string, slug: Ref<string>, enabled: Ref<boolean>) => ({
  allowed: computed(() => unref(enabled) && ((type === 'team' && unref(slug) === 'team-forty-two') || (type === 'organization' && unref(slug) === 'org-forty-two'))),
  moduleState: computed(() => 'off'), retry: vi.fn(),
}))
mockNuxtImport('useRecruitmentApi', () => () => data.api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
const stubs = { PageHeader: true, SectionCard: true, Paginator: true, LoadingBounce: true, Button: true, Dialog: true }
beforeEach(() => {
  data.system = false; params.scopeType = 'TEAM'; params.scopeId = '42'
  data.teams = [{ id: 42, slug: 'team-forty-two' }, { id: 99, slug: '42' }]
  data.orgs = [{ id: 42, slug: 'org-forty-two' }]
  data.teamFetch.mockReset().mockResolvedValue({ ok: true }); data.orgFetch.mockReset().mockResolvedValue(undefined)
  data.api.getNoShowsByScope.mockResolvedValue({ data: [], meta: { total: 0 } })
  data.api.getPenaltySetting.mockResolvedValue({ data: { isEnabled: false, thresholdCount: 3, thresholdPeriodDays: 90, penaltyDurationDays: 30, autoNoShowDetection: false, disputeAllowedDays: 7 } })
  data.api.getScopePenalties.mockResolvedValue({ data: [], meta: { total: 0 } })
})
describe('数値IDからの免除入口', () => {
  it('所属一覧をID一致で引き、同番号の別種別へ切替えても正しい入口になる', async () => {
    const wrapper = await mountSuspended(ScopeWaiverLink, { props: { scopeType: 'TEAM', scopeId: '42' }, global: { stubs } })
    await flushPromises()
    expect(wrapper.find('a[href="/scopes/TEAM/42/no-show-waivers"]').exists()).toBe(true)
    await wrapper.setProps({ scopeType: 'ORGANIZATION', scopeId: '42' })
    await flushPromises()
    expect(wrapper.find('a[href="/scopes/TEAM/42/no-show-waivers"]').exists()).toBe(false)
    expect(wrapper.find('a[href="/scopes/ORGANIZATION/42/no-show-waivers"]').exists()).toBe(true)
  })
  it('未取得の所属一覧を既存取得で読み、該当しないIDには別slugを流用しない', async () => {
    data.teams = []
    data.teamFetch.mockImplementation(async () => { data.teams = [{ id: 42, slug: 'team-forty-two' }]; return { ok: true } })
    const wrapper = await mountSuspended(ScopeWaiverLink, { props: { scopeType: 'TEAM', scopeId: '42' }, global: { stubs } })
    await flushPromises()
    expect(wrapper.find('a[href="/scopes/TEAM/42/no-show-waivers"]').exists()).toBe(true)
    await wrapper.setProps({ scopeId: '99' }); await flushPromises()
    expect(wrapper.find('a[href="/scopes/TEAM/99/no-show-waivers"]').exists()).toBe(false)
  })
  it('非所属SYSTEMはmember APIを呼ばず専用consoleへ案内する', async () => {
    data.system = true; data.teams = []; data.orgs = []
    const wrapper = await mountSuspended(ScopeWaiverLink, { props: { scopeType: 'TEAM', scopeId: '42' }, global: { stubs } })
    await flushPromises()
    expect(data.teamFetch).not.toHaveBeenCalled(); expect(data.orgFetch).not.toHaveBeenCalled()
    expect(wrapper.find('a[href="/system-admin/recruitment-waivers"]').exists()).toBe(true)
  })
  for (const [name, page] of [['欠席一覧', NoShowsPage], ['設定', PenaltySettingsPage]] as const) {
    it(`${name}の数値scope URLから同じ入口に到達する`, async () => {
      const wrapper = await mountSuspended(page, { global: { stubs } })
      await flushPromises()
      expect(wrapper.find('a[href="/scopes/TEAM/42/no-show-waivers"]').exists()).toBe(true)
      params.scopeType = 'ORGANIZATION'; await flushPromises()
      expect(wrapper.find('a[href="/scopes/ORGANIZATION/42/no-show-waivers"]').exists()).toBe(true)
    })
  }
})
