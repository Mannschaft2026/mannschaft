// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import AllocationsPage from './allocations.vue'
import type { AllocationResponse } from '~/types/shiftBudget'

/**
 * CMP-260910-1558: 確定済み消化が残る割当の削除導線。
 * 削除の拒否理由（409 SHIFT_BUDGET_013）を汎用文言に丸めずに示し、確定済み消化の一覧・解除へ誘導する。
 */
const api = vi.hoisted(() => ({
  listAllocations: vi.fn(),
  createAllocation: vi.fn(),
  updateAllocation: vi.fn(),
  deleteAllocation: vi.fn(),
  listConfirmedConsumptions: vi.fn(),
  releaseConfirmedConsumptions: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget: ref(true), ensureLoaded: vi.fn() }),
}))
mockNuxtImport('useRoute', () => () => ({ query: {} }))
mockNuxtImport('useScopeStore', () => () => ({ current: { type: 'organization', id: '10' } }))
mockNuxtImport('useNotification', () => () => notify)
vi.mock('~/composables/shift/useShiftBudgetViewGuard', async () => {
  const { ref } = await import('vue')
  return { useShiftBudgetViewGuard: () => ({ ready: ref(true) }) }
})
mockNuxtImport('useShiftBudgetApi', () => () => api)

const DialogStub = defineComponent({
  name: 'Dialog',
  props: { visible: Boolean },
  setup(p, { slots }) {
    return () => (p.visible ? h('div', { 'data-test': 'dialog' }, [slots.default?.(), slots.footer?.()]) : null)
  },
})

const ButtonStub = defineComponent({
  name: 'Button',
  props: { label: String },
  emits: ['click'],
  setup(p, { emit, attrs }) {
    return () => h('button', { 'data-testid': attrs['data-testid'], onClick: () => emit('click') }, p.label)
  },
})

const MessageStub = defineComponent({
  name: 'Message',
  setup(_, { slots, attrs }) {
    return () => h('div', { 'data-testid': attrs['data-testid'] }, slots.default?.())
  },
})

const ConfirmedDialogStub = defineComponent({
  name: 'ConfirmedConsumptionsDialog',
  props: { visible: Boolean, allocation: null, organizationId: null },
  setup(p) {
    return () => h('div', {
      'data-test': 'confirmed-dialog',
      'data-visible': String(p.visible),
      'data-allocation': (p.allocation as AllocationResponse | null)?.id ?? '',
    })
  },
})

const broken = {
  id: 4,
  currency: 'JPY',
  confirmed_amount: 9600,
  confirmed_consumption_count: 2,
} as AllocationResponse

function mountPage() {
  return mount(AllocationsPage, {
    global: {
      stubs: {
        AllocationFormModal: true,
        ConfirmedConsumptionsDialog: ConfirmedDialogStub,
        PageHeader: true,
        PageLoading: true,
        Message: MessageStub,
        DataTable: true,
        Column: true,
        Dialog: DialogStub,
        Button: ButtonStub,
        ConsumptionRateBadge: true,
      },
    },
  })
}

type PageVm = { openDelete: (a: AllocationResponse) => void }

describe('予算割当ページ 確定済み消化が残る割当の削除', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    api.listAllocations.mockResolvedValue({ items: [broken], total: 1 })
  })

  it('削除確認で確定済み消化の残存を示し、一覧・解除ダイアログへ誘導する', async () => {
    const wrapper = mountPage()
    await flushPromises()
    ;(wrapper.vm as unknown as PageVm).openDelete(broken)
    await flushPromises()

    expect(wrapper.find('[data-testid="allocation-delete-blocked"]').text())
      .toBe('shiftBudget.confirmedConsumption.deleteBlocked')
    await wrapper.find('[data-testid="allocation-delete-open-confirmed"]').trigger('click')
    await flushPromises()
    const dialog = wrapper.find('[data-test="confirmed-dialog"]')
    expect(dialog.attributes('data-visible')).toBe('true')
    expect(dialog.attributes('data-allocation')).toBe('4')
  })

  it('削除が 409 で拒否されたら、BE の理由を汎用文言に丸めずに示す', async () => {
    api.deleteAllocation.mockRejectedValue({
      status: 409,
      data: { error: { code: 'SHIFT_BUDGET_013', message: '確定済みの消化レコードが残存しているため割当を削除できません' } },
    })
    const wrapper = mountPage()
    await flushPromises()
    ;(wrapper.vm as unknown as PageVm).openDelete(broken)
    await flushPromises()
    const buttons = wrapper.findAll('button').filter(b => b.text() === 'shiftBudget.allocation.delete')
    await buttons.at(-1)!.trigger('click')
    await flushPromises()

    expect(notify.error).toHaveBeenCalledWith('確定済みの消化レコードが残存しているため割当を削除できません')
    expect(wrapper.find('[data-testid="allocation-delete-error"]').text())
      .toBe('確定済みの消化レコードが残存しているため割当を削除できません')
  })
})
