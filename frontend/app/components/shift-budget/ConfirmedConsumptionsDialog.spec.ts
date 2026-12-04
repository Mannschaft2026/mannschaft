// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import ConfirmedConsumptionsDialog from './ConfirmedConsumptionsDialog.vue'
import type { AllocationResponse, ConfirmedConsumptionListResponse } from '~/types/shiftBudget'

/**
 * CMP-260910-1558: 確定済み消化の一覧・解除ダイアログ。
 * 会計未計上なら理由を入力して解除でき、会計計上済みなら解除の入力を出さずに理由を示す。
 * BE の拒否理由は握りつぶさず表示する。
 */
const api = vi.hoisted(() => ({
  listConfirmedConsumptions: vi.fn(),
  releaseConfirmedConsumptions: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useShiftBudgetApi', () => () => api)

const DialogStub = defineComponent({
  name: 'Dialog',
  props: { visible: Boolean },
  setup(_, { slots }) {
    return () => h('div', { 'data-test': 'dialog' }, [slots.default?.(), slots.footer?.()])
  },
})

const ButtonStub = defineComponent({
  name: 'Button',
  props: { label: String, disabled: Boolean },
  emits: ['click'],
  setup(p, { emit, attrs }) {
    return () => h('button', {
      'data-testid': attrs['data-testid'],
      disabled: p.disabled,
      onClick: () => emit('click'),
    }, p.label)
  },
})

const TextareaStub = defineComponent({
  name: 'Textarea',
  props: { modelValue: String },
  emits: ['update:modelValue'],
  setup(p, { emit, attrs }) {
    return () => h('textarea', {
      'data-testid': attrs['data-testid'],
      value: p.modelValue,
      onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLTextAreaElement).value),
    })
  },
})

const MessageStub = defineComponent({
  name: 'Message',
  setup(_, { slots, attrs }) {
    return () => h('div', { 'data-testid': attrs['data-testid'] }, slots.default?.())
  },
})

const allocation = { id: 4, currency: 'JPY', confirmed_consumption_count: 2 } as AllocationResponse

function listResponse(releasable: boolean): ConfirmedConsumptionListResponse {
  return {
    allocation_id: 4,
    confirmed_count: 2,
    confirmed_amount: 9600,
    posted_amount: releasable ? 0 : 9600,
    releasable,
    items: [
      { id: 11, user_id: 7, hours: 4, amount: 4800, currency: 'JPY', confirmed_at: '2026-07-01T02:00:00' },
      { id: 12, user_id: 8, hours: 4, amount: 4800, currency: 'JPY', confirmed_at: '2026-07-01T02:00:00' },
    ],
  } as ConfirmedConsumptionListResponse
}

function mountDialog() {
  return mount(ConfirmedConsumptionsDialog, {
    props: { visible: true, organizationId: 10, allocation },
    global: {
      stubs: {
        Dialog: DialogStub,
        Button: ButtonStub,
        Textarea: TextareaStub,
        Message: MessageStub,
        PageLoading: true,
        DataTable: true,
        Column: true,
      },
    },
  })
}

describe('確定済み消化ダイアログ', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('会計未計上なら、理由を入れるまで解除できず、入れると解除して released を出す', async () => {
    api.listConfirmedConsumptions.mockResolvedValue(listResponse(true))
    api.releaseConfirmedConsumptions.mockResolvedValue({ allocation_id: 4, released_count: 2, released_amount: 9600 })
    const wrapper = mountDialog()
    await flushPromises()

    expect(api.listConfirmedConsumptions).toHaveBeenCalledWith(10, 4)
    expect(wrapper.find('[data-testid="confirmed-consumptions-count"]').text()).toBe('2')
    expect(wrapper.find('[data-testid="confirmed-consumptions-releasable"]').exists()).toBe(true)
    const releaseButton = wrapper.find('[data-testid="confirmed-consumptions-release"]')
    expect(releaseButton.attributes('disabled')).toBeDefined()

    await wrapper.find('[data-testid="confirmed-consumptions-reason"]').setValue('  月次締め失敗の後始末  ')
    expect(wrapper.find('[data-testid="confirmed-consumptions-release"]').attributes('disabled')).toBeUndefined()
    await wrapper.find('[data-testid="confirmed-consumptions-release"]').trigger('click')
    await flushPromises()

    expect(api.releaseConfirmedConsumptions).toHaveBeenCalledWith(10, 4, '月次締め失敗の後始末')
    expect(notify.success).toHaveBeenCalledWith('shiftBudget.confirmedConsumption.releaseSuccess')
    expect(wrapper.emitted('released')).toHaveLength(1)
    expect(wrapper.emitted('update:visible')?.at(-1)).toEqual([false])
  })

  it('会計計上済みなら、解除の入力もボタンも出さず理由を示す', async () => {
    api.listConfirmedConsumptions.mockResolvedValue(listResponse(false))
    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.find('[data-testid="confirmed-consumptions-posted"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="confirmed-consumptions-reason"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="confirmed-consumptions-release"]').exists()).toBe(false)
  })

  it('解除が拒否されたら、BE の理由をダイアログとトーストに出して閉じない', async () => {
    api.listConfirmedConsumptions.mockResolvedValue(listResponse(true))
    api.releaseConfirmedConsumptions.mockRejectedValue({
      status: 409,
      data: { error: { code: 'SHIFT_BUDGET_034', message: '会計へ計上済みの確定済み消化は解除できません' } },
    })
    const wrapper = mountDialog()
    await flushPromises()
    await wrapper.find('[data-testid="confirmed-consumptions-reason"]').setValue('理由')
    await wrapper.find('[data-testid="confirmed-consumptions-release"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="confirmed-consumptions-release-error"]').text())
      .toBe('会計へ計上済みの確定済み消化は解除できません')
    expect(notify.error).toHaveBeenCalledWith('会計へ計上済みの確定済み消化は解除できません')
    expect(wrapper.emitted('released')).toBeUndefined()
  })

  it('一覧の取得に失敗したら、理由を示す（空表示に化けさせない）', async () => {
    api.listConfirmedConsumptions.mockRejectedValue({
      status: 403,
      data: { error: { code: 'SHIFT_BUDGET_027', message: 'シフト予算管理権限 (BUDGET_ADMIN) が必要です' } },
    })
    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.find('[data-testid="confirmed-consumptions-load-error"]').text())
      .toBe('シフト予算管理権限 (BUDGET_ADMIN) が必要です')
    expect(wrapper.find('[data-testid="confirmed-consumptions-body"]').exists()).toBe(false)
  })
})
