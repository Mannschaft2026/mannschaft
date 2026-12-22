// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ActivityStatsPage from './activity-stats.vue'

/**
 * 活動統計ページ（CMP-261124-0159 PR-A2 / AC-0159-85・F06.4 §15.6）。
 * 親シェル対象外のため、ページ自身がチーム詳細を取り、403/404 は「見つかりません」、
 * 200 なら numericId（slug ではない）を本体へ渡す。管理者 UI の可否は BE の scopeAdminOrDeputy（canManageScope）で決める。
 */
const mocks = vi.hoisted(() => ({
  getTeam: vi.fn(),
  api: vi.fn(),
  handleApiError: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  permissions: null as null | Record<string, unknown>,
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useRoute', () => () => ({ path: '/teams/a/activity-stats', params: { slug: 'a' }, query: {}, hash: '' }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('navigateTo', () => mocks.navigate)

const PanelStub = defineComponent({
  name: 'ActivityStatsPanel',
  props: { scopeType: String, scopeId: Number, canManage: Boolean },
  setup: () => () => h('div', { 'data-testid': 'panel' }),
})
const NotFound = defineComponent({ setup: () => () => h('div', { 'data-testid': 'scope-not-found' }) })

const errors: unknown[] = []
function mountPage() {
  errors.length = 0
  return mount(ActivityStatsPage, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: { ActivityStatsPanel: PanelStub, ScopeNotFound: NotFound, LoadingBounce: true, DashboardErrorState: true, PageHeader: true },
      config: { errorHandler: (e: unknown) => { errors.push(e) } },
    },
  })
}

beforeEach(() => {
  vi.clearAllMocks()
  setActivePinia(createPinia())
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.permissions = { roleName: 'MEMBER', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false }
  mocks.api.mockImplementation(async (url: string) => {
    if (url.split('?')[0] === '/api/v1/teams/a/me/permissions') return { data: mocks.permissions }
    throw new Error('想定外の API: ' + url)
  })
})

describe('activity-stats.vue のゲート', () => {
  it('200: チーム詳細の numericId（数値）を本体へ渡し、slug を渡さない', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', slug: 'a', numericId: 42 } })
    const wrapper = mountPage()
    await flushPromises()
    expect(errors).toEqual([])
    const panel = wrapper.findComponent(PanelStub)
    expect(panel.exists()).toBe(true)
    expect(panel.props('scopeType')).toBe('TEAM')
    expect(panel.props('scopeId')).toBe(42)
    expect(wrapper.text()).toContain('activity.stats.title')
  })

  it.each([403, 404])('%i: 「見つかりません」を出し、本体（統計 API）を描かない', async (status) => {
    mocks.getTeam.mockRejectedValue({ response: { status } })
    const wrapper = mountPage()
    await flushPromises()
    expect(errors).toEqual([])
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(wrapper.findComponent(PanelStub).exists()).toBe(false)
    expect(mocks.api).not.toHaveBeenCalled()
  })
})

describe('管理者 UI の可否（canManageScope と同じ判定。区分ごとに検証）', () => {
  const cases: Array<[string, Record<string, unknown>, boolean]> = [
    ['MEMBER', { roleName: 'MEMBER', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false }, false],
    ['チームのロール割当の無い SYSTEM_ADMIN', { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false }, false],
    ['ADMIN', { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true }, true],
    ['DEPUTY_ADMIN', { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true }, true],
    ['SYSTEM_ADMIN と ADMIN の兼任者', { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true }, true],
    ['SYSTEM_ADMIN と DEPUTY_ADMIN の兼任者', { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true }, true],
  ]
  it.each(cases)('%s → canManage=%s', async (_label, perms, expected) => {
    mocks.permissions = perms
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', slug: 'a', numericId: 42 } })
    const wrapper = mountPage()
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/teams/a/me/permissions')
    expect(wrapper.findComponent(PanelStub).props('canManage')).toBe(expected)
  })
})
