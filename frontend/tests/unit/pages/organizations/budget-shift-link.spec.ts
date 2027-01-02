import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, reactive, nextTick } from 'vue'
import BudgetPage from '~/pages/organizations/[slug]/budget.vue'
const state = vi.hoisted(() => ({ slug: 'alpha', load: vi.fn() }))
const scope = reactive({ current: { type: 'organization', id: '1' } })
const auth = reactive({ user: { id: 1 } as { id: number } | null })
const resolvedSlug = ref<string | null>('alpha')
const canView = ref(true)
const lens = ref(true)
const available = ref(true)
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({ useShiftBudgetAdminAccess: () => ({ organizationSlug: resolvedSlug, canViewBudget: canView, ensureLoaded: state.load }) }))
vi.mock('~/composables/useOrgShellContext', () => ({ useOrgShellContext: () => ({ adminLens: lens }) }))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => available.value }))
mockNuxtImport('useScopeStore', () => () => scope)
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('useRoute', () => () => ({ params: { slug: state.slug } }))
mockNuxtImport('useBudgetApi', () => () => ({ getFiscalYears: async () => ({ data: [] }), getSummary: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ showError: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: 'ja' }))
const global = { stubs: { PageHeader: true, PageLoading: true, DashboardEmptyState: true, GuardedLink: { props: ['to'], template: '<a :href="to"><slot /></a>' } }, mocks: { $t: (key: string) => key } }
const selector = 'a[href="/admin/shift-budget/dashboard"]'
beforeEach(() => { state.slug = 'alpha'; auth.user = { id: 1 }; scope.current.type = 'organization'; scope.current.id = '1'; resolvedSlug.value = 'alpha'; canView.value = true; lens.value = true; available.value = true; state.load.mockReset().mockResolvedValue(undefined) })
describe('組織予算からシフト予算への入口', () => {
  it('同じ組織の権限があり開放中なら表示する', async () => { const w = await mountSuspended(BudgetPage, { global }); await vi.waitFor(() => expect(w.find(selector).exists()).toBe(true)) })
  it('組織とログイン者の切替中は古い許可を表示しない', async () => {
    const pending: Array<() => void> = []
    state.load.mockImplementation(() => new Promise<void>(resolve => { pending.push(resolve) }))
    const w = await mountSuspended(BudgetPage, { global })
    expect(w.find(selector).exists()).toBe(false)
    pending[0]!(); await vi.waitFor(() => expect(w.find(selector).exists()).toBe(true))
    scope.current.id = '2'; resolvedSlug.value = 'beta'
    scope.current.id = '1'; resolvedSlug.value = 'alpha'
    await nextTick()
    expect(w.find(selector).exists()).toBe(false)
    pending[1]!(); await Promise.resolve(); expect(w.find(selector).exists()).toBe(false)
    pending[2]!(); await vi.waitFor(() => expect(w.find(selector).exists()).toBe(true))
    auth.user = { id: 2 }; await nextTick(); expect(w.find(selector).exists()).toBe(false)
    pending[3]!(); await vi.waitFor(() => expect(w.find(selector).exists()).toBe(true))
    auth.user = null; await nextTick(); expect(w.find(selector).exists()).toBe(false)
  })
  it('権限取得が失敗した場合は表示しない', async () => {
    state.load.mockRejectedValue(new Error('private details'))
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const w = await mountSuspended(BudgetPage, { global })
    await vi.waitFor(() => expect(spy).toHaveBeenCalled())
    expect(w.find(selector).exists()).toBe(false)
    expect(spy).not.toHaveBeenCalledWith(expect.anything(), expect.anything())
    spy.mockRestore()
  })
  it.each(['権限なし', 'メンバーレンズ', '閉鎖', '別組織', 'チーム'])('%s では表示しない', async (reason) => {
    if (reason === '権限なし') canView.value = false
    if (reason === 'メンバーレンズ') lens.value = false
    if (reason === '閉鎖') available.value = false
    if (reason === '別組織') resolvedSlug.value = 'beta'
    if (reason === 'チーム') scope.current.type = 'team'
    const w = await mountSuspended(BudgetPage, { global }); expect(w.find(selector).exists()).toBe(false)
  })
})
