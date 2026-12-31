import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { reactive, ref } from 'vue'
import TeamPanel from '~/components/dashboard/DashboardTeamPanel.vue'
import OrgPanel from '~/components/dashboard/DashboardOrgPanel.vue'

/**
 * CMP-261230-1248: ダッシュボード本体が取れて TODO の項目だけが無いとき（サポーター）に限り、
 * 「所属メンバーだけが見られる」と出す。本体の読み込み中・取得失敗では出さない。
 */
const state = vi.hoisted(() => ({ dashboard: vi.fn(), store: null as unknown }))
mockNuxtImport('useApi', () => () => vi.fn().mockResolvedValue({ data: { roleName: 'SUPPORTER', permissions: [] } }))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  ready: ref(true), error: ref(undefined), refresh: vi.fn(), isVisible: (key: string) => key === 'todos',
}))
vi.mock('~/stores/useScopeDashboardStore', () => ({ useScopeDashboardStore: () => state.store }))
vi.mock('~/composables/useDashboardApi', () => ({
  useDashboardApi: () => ({ getTeamDashboard: state.dashboard, getOrganizationDashboard: state.dashboard }),
}))

beforeEach(() => {
  state.dashboard.mockReset()
  state.store = reactive({
    selectedTeamId: 'a', selectedOrgId: 'a',
    tabPages: { TEAM: { items: [{ slug: 'a', scopeId: '2' }] }, ORGANIZATION: { items: [{ slug: 'a', scopeId: '2' }] } },
    isAdminLensOn: () => false,
  })
})

describe.each([['チーム', TeamPanel], ['組織', OrgPanel]] as const)('%sパネルの TODO を見られない旨', (_, panel) => {
  it.each([
    ['本体の読み込み中', () => new Promise(() => {}), false],
    ['本体の取得失敗', () => Promise.reject(Object.assign(new Error('x'), { response: { status: 500 } })), false],
    ['本体は取れて TODO の項目が無い', () => Promise.resolve({ data: { viewerRole: 'SUPPORTER' } }), true],
  ] as const)('%s', async (_name, respond, shown) => {
    state.dashboard.mockImplementation(respond)
    const wrapper = await mountSuspended(panel as typeof TeamPanel, {
      global: { stubs: {
        ScopeSearchForm: true, ScopeTabBar: true, DashboardScopeLensToggle: true, PageLoading: true,
        ShiftListShortcut: true, ScopeActionRequiredWidget: true, TimelineFeed: true,
      } },
    })
    try {
      await flushPromises()
      expect(state.dashboard).toHaveBeenCalled()
      expect(wrapper.text().includes(wrapper.vm.$t('schedule.gantt_denied'))).toBe(shown)
    }
    finally {
      wrapper.unmount()
    }
  })
})
