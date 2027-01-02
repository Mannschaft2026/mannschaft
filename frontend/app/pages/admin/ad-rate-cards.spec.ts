import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import RateCards from './ad-rate-cards.vue'

const { getCards, deleteCard, requireConfirm } = vi.hoisted(() => ({
  getCards: vi.fn(), deleteCard: vi.fn(), requireConfirm: vi.fn(),
}))

mockNuxtImport('useAdvertiserApi', () => () => ({ adminGetRateCards: getCards, adminDeleteRateCard: deleteCard }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useConfirm', () => () => ({ require: requireConfirm }))

const ButtonStub = defineComponent({ props: ['icon'], template: '<button :data-icon="icon"><slot /></button>' })
const ColumnStub = defineComponent({ template: '<div><slot name="body" :data="{ id: 7, minDailyBudget: 500 }" /></div>' })

function confirmationOptions() {
  expect(requireConfirm).toHaveBeenCalledOnce()
  const options = requireConfirm.mock.calls[0]?.[0]
  if (!options) throw new Error('削除確認が要求されていません')
  return options
}

async function setup() {
  const wrapper = mount(RateCards, { global: { mocks: { $t: (key: string) => key }, stubs: {
    Button: ButtonStub, DataTable: { template: '<div><slot /></div>' }, Column: ColumnStub,
    PageHeader: true, LoadingBounce: true, DashboardErrorState: true, Dialog: true,
    InputText: true, InputNumber: true, Select: true,
  } } })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  getCards.mockResolvedValue({ data: [{ id: 7 }] })
  deleteCard.mockResolvedValue(undefined)
})

describe('料金カードの削除', () => {
  it('削除の確認を取り消すと削除要求を送らない', async () => {
    const wrapper = await setup()
    await wrapper.get('[data-icon="pi pi-trash"]').trigger('click')
    expect(deleteCard).not.toHaveBeenCalled()
    const options = confirmationOptions()
    expect(options.message).toBe('dialog.confirm_delete')
    options.reject?.()
    await options.accept()
    await flushPromises()
    expect(deleteCard).not.toHaveBeenCalled()
  })

  it('削除を承認すると対象に一度だけ削除要求を送る', async () => {
    const wrapper = await setup()
    await wrapper.get('[data-icon="pi pi-trash"]').trigger('click')
    expect(deleteCard).not.toHaveBeenCalled()
    const options = confirmationOptions()
    await options.accept()
    await options.accept()
    expect(deleteCard).toHaveBeenCalledOnce()
    expect(deleteCard).toHaveBeenCalledWith(7)
  })
})
