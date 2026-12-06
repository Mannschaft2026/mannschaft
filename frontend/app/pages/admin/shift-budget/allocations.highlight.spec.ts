// @vitest-environment happy-dom
import { existsSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import AllocationsPage from './allocations.vue'

/**
 * CMP-260909-0542: 閾値超過通知の遷移先（/admin/shift-budget/allocations?allocationId={id}）で、
 * 一覧が当該割当の行を強調する。クエリが無い・該当が無いときも一覧は普通に表示する。
 */
const api = vi.hoisted(() => ({
  listAllocations: vi.fn(),
  createAllocation: vi.fn(),
  updateAllocation: vi.fn(),
  deleteAllocation: vi.fn(),
}))
const route = vi.hoisted(() => ({ query: {} as Record<string, unknown> }))

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget: ref(true), ensureLoaded: vi.fn() }),
}))
vi.mock('~/composables/shift/useShiftBudgetViewGuard', async () => {
  const { ref } = await import('vue')
  return { useShiftBudgetViewGuard: () => ({ ready: ref(true) }) }
})
mockNuxtImport('useScopeStore', () => () => ({ current: { type: 'organization', id: '10' } }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useShiftBudgetApi', () => () => api)
mockNuxtImport('useRoute', () => () => route)

/** DataTable の rowClass を各行に適用して描画するスタブ。 */
const DataTableStub = defineComponent({
  name: 'DataTable',
  props: { value: { type: Array, default: () => [] }, rowClass: { type: Function, default: null } },
  setup(p) {
    return () => h('div', (p.value as { id: number }[]).map(row =>
      h('div', { 'data-row': row.id, class: p.rowClass ? (p.rowClass as (r: unknown) => string)(row) : '' })))
  },
})

function mountPage() {
  return mount(AllocationsPage, {
    global: {
      stubs: {
        AllocationFormModal: true, PageHeader: true, PageLoading: true, Message: true,
        DataTable: DataTableStub, Column: true, Dialog: true, Button: true, ConsumptionRateBadge: true,
        // 確定済み消化ダイアログは子部品の spec（ConfirmedConsumptionsDialog.spec.ts）で検査する。ここではページ側だけを見る
        ConfirmedConsumptionsDialog: true,
      },
    },
  })
}

const items = [{ id: 1 }, { id: 42 }, { id: 7 }]

describe('予算割当ページ 通知遷移先の行強調', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    route.query = {}
    api.listAllocations.mockResolvedValue({ items, total: 3 })
  })

  it('allocationId に一致する行だけを強調する', async () => {
    route.query = { allocationId: '42' }
    const wrapper = mountPage()
    await flushPromises()
    expect(wrapper.find('[data-row="42"]').classes()).toContain('allocation-row-highlight')
    expect(wrapper.find('[data-row="1"]').classes()).not.toContain('allocation-row-highlight')
  })

  it('クエリが無くても一覧は表示され、強調は無い', async () => {
    const wrapper = mountPage()
    await flushPromises()
    expect(wrapper.findAll('[data-row]')).toHaveLength(3)
    expect(wrapper.find('.allocation-row-highlight').exists()).toBe(false)
  })

  it('該当の無い allocationId でも一覧は普通に表示される', async () => {
    route.query = { allocationId: '999' }
    const wrapper = mountPage()
    await flushPromises()
    expect(wrapper.findAll('[data-row]')).toHaveLength(3)
    expect(wrapper.find('.allocation-row-highlight').exists()).toBe(false)
  })
})

describe('通知 actionUrl の遷移先ページの実在', () => {
  it('/admin/shift-budget/allocations は FE に実在するページ', () => {
    expect(existsSync(resolve(__dirname, 'allocations.vue'))).toBe(true)
  })
})
