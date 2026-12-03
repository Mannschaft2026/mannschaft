import { flushPromises } from '@vue/test-utils'
import { computed } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import Dashboard from '~/pages/admin/shift-budget/dashboard.vue'

mockNuxtImport('useScopeStore', () => () => ({ current: { type: 'organization', id: 42 } }))
mockNuxtImport('useShiftBudgetApi', () => () => ({
  listAllocations: vi.fn(async () => ({ items: [], total: 0 })),
  listClosePeriods: vi.fn(async () => []),
  executeMonthlyClose: vi.fn(),
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: 'Asia/Tokyo', formatDateTime: (v: string | null) => v ?? '-' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget: computed(() => true), ensureLoaded: vi.fn() }),
}))
// 入口ガードは別の番人（admin-pages-guard.spec.ts / useShiftBudgetViewGuard.spec.ts）で検査する。ここでは通した状態にする。
vi.mock('~/composables/shift/useShiftBudgetViewGuard', async () => {
  const { ref } = await import('vue')
  return { useShiftBudgetViewGuard: () => ({ ready: ref(true) }) }
})

describe('CMP-260909-2152 ダッシュボード見出しの狭幅レイアウト', () => {
  it('締め日設定リンクと月次締めボタンは PageHeader の actions に置き、狭い幅で折り返せる', async () => {
    const wrapper = await mountSuspended(Dashboard)
    await flushPromises()
    const link = wrapper.find('[data-testid="closing-settings-link"]')
    expect(link.exists()).toBe(true)
    // 見出しと同じ PageHeader の actions グループ（max-md:flex-wrap）の中にいること
    const group = link.element.parentElement as HTMLElement
    expect(group.className).toContain('max-md:flex-wrap')
    expect(group.className).toContain('ml-auto')
    expect(group.textContent).toContain('shiftBudget.monthlyClose.button')
    // 見出し行を justify-between で固定する外側ラッパーを残さない
    expect(wrapper.find('div.mb-4.flex.items-center.justify-between').exists()).toBe(false)
  })
})
