import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import BudgetPage from '~/pages/organizations/[slug]/budget.vue'

vi.mock('~/composables/shift/useShiftBudgetAdminAccess', async () => {
  const { ref } = await import('vue')
  return { useShiftBudgetAdminAccess: () => ({ organizationSlug: ref(null), canViewBudget: ref(false), ensureLoaded: async () => {} }) }
})
vi.mock('~/composables/useOrgShellContext', async () => {
  const { ref } = await import('vue')
  return { useOrgShellContext: () => ({ adminLens: ref(true) }) }
})
mockNuxtImport('useScopeStore', () => () => ({ current: { type: 'organization', id: '1' } }))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 1 } }))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => true }))
const state = vi.hoisted(() => ({ slug: 'a', years: vi.fn(), summary: vi.fn(), error: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: state.slug } }))
mockNuxtImport('useBudgetApi', () => () => ({ getFiscalYears: state.years, getSummary: state.summary }))
mockNuxtImport('useNotification', () => () => ({ showError: state.error }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: 'ja' }))
const global = { stubs: { PageHeader: true, PageLoading: true, SectionCard: { template: '<section><slot /></section>' }, DashboardEmptyState: { template: '<div>empty</div>' } }, mocks: { $t: (key: string) => key } }
const summary = (n: number) => ({ data: { totalIncome: n, totalExpense: 0, balance: n } })

describe('組織予算の切替', () => {
  beforeEach(() => { state.slug = 'a'; state.years.mockReset(); state.summary.mockReset(); state.error.mockReset() })
  it('組織AからBへ切替後、Aの遅い年度応答で集計を取得しない', async () => {
    let resolveA!: (value: unknown) => void
    state.years.mockImplementation((_kind: string, slug: string) => slug === 'a' ? new Promise(r => { resolveA = r }) : Promise.resolve({ data: [{ id: 2 }] }))
    state.summary.mockResolvedValue(summary(200))
    const a = await mountSuspended(BudgetPage, { global }); a.unmount()
    state.slug = 'b'
    const b = await mountSuspended(BudgetPage, { global })
    await vi.waitFor(() => expect(b.text()).toContain('200'))
    resolveA({ data: [{ id: 1 }] }); await Promise.resolve(); await Promise.resolve()
    expect(state.summary).toHaveBeenCalledTimes(1)
    expect(state.summary).toHaveBeenCalledWith('organization', 'b', 2)
    expect(b.text()).toContain('200')
  })
  it('破棄後の古い集計失敗は新画面へ通知しない', async () => {
    let rejectA!: (reason: unknown) => void
    state.years.mockResolvedValue({ data: [{ id: 1 }] })
    state.summary.mockImplementation((_kind: string, slug: string) => slug === 'a' ? new Promise((_r, reject) => { rejectA = reject }) : Promise.resolve(summary(300)))
    const a = await mountSuspended(BudgetPage, { global })
    await vi.waitFor(() => expect(state.summary).toHaveBeenCalled())
    a.unmount(); state.slug = 'b'
    const b = await mountSuspended(BudgetPage, { global })
    await vi.waitFor(() => expect(b.text()).toContain('300'))
    rejectA(new Error('old request')); await Promise.resolve(); await Promise.resolve()
    expect(state.error).not.toHaveBeenCalled()
    expect(b.text()).toContain('300')
  })
  it('年度が0件なら集計を取得しない', async () => {
    state.years.mockResolvedValue({ data: [] })
    const w = await mountSuspended(BudgetPage, { global })
    await vi.waitFor(() => expect(w.text()).toContain('empty'))
    expect(state.summary).not.toHaveBeenCalled()
  })
})
