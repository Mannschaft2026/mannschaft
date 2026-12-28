import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { reactive, ref, nextTick } from 'vue'
import BudgetPage from '~/pages/organizations/[slug]/budget.vue'
const state = vi.hoisted(() => ({ calls: [] as Array<{ slug: string, resolve: (v: unknown) => void }>, slug: 'alpha' }))
const scope = reactive({ current: { type: 'organization', id: '1' } })
const auth = reactive({ user: { id: 1 } })
vi.mock('~/composables/useOrgShellContext', () => ({ useOrgShellContext: () => ({ adminLens: ref(true) }) }))
mockNuxtImport('useScopeStore', () => () => scope)
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('useOrganizationStore', () => () => ({ myOrganizations: [{ id: 1, slug: 'alpha' }, { id: 2, slug: 'beta' }], fetchMyOrganizations: vi.fn() }))
mockNuxtImport('useRoleAccess', () => (_type: string, slug: string) => {
  const permissions = ref<string[]>([])
  return { permissions, loadPermissions: () => new Promise(resolve => state.calls.push({ slug, resolve: value => { permissions.value = value as string[]; resolve({ ok: true }) } })) }
})
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => true }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: state.slug } }))
mockNuxtImport('useBudgetApi', () => () => ({ getFiscalYears: async () => ({ data: [] }), getSummary: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ showError: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: 'ja' }))
const global = { stubs: { PageHeader: true, PageLoading: true, DashboardEmptyState: true, GuardedLink: { props: ['to'], template: '<a :href="to"><slot /></a>' } }, mocks: { $t: (key: string) => key } }
const selector = 'a[href="/admin/shift-budget/dashboard"]'
describe('実際の予算権限状態との連携', () => {
  it('A→B→Aで古い権限応答を捨て、Aの新しい権限だけで表示する', async () => {
    state.calls.length = 0; scope.current.type = 'organization'; scope.current.id = '1'
    const w = await mountSuspended(BudgetPage, { global })
    await vi.waitFor(() => expect(state.calls).toHaveLength(1))
    scope.current.id = '2'; scope.current.id = '1'; await nextTick()
    await vi.waitFor(() => expect(state.calls).toHaveLength(3))
    state.calls[0]!.resolve(['BUDGET_VIEW']); state.calls[1]!.resolve(['BUDGET_VIEW'])
    await nextTick(); expect(w.find(selector).exists()).toBe(false)
    state.calls[2]!.resolve(['BUDGET_VIEW'])
    await vi.waitFor(() => expect(w.find(selector).exists()).toBe(true))
  })
})
