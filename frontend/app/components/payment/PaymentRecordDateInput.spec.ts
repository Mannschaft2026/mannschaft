import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import DatePicker from 'primevue/datepicker'
import PaymentRecordDialog from './PaymentRecordDialog.vue'
import PaymentBulkRecordDialog from './PaymentBulkRecordDialog.vue'
import type { MemberPaymentResponse } from '~/types/payment'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'

mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
applyDatePickerManualInputFix(DatePicker)

const payments: MemberPaymentResponse[] = [{
  id: 1,
  userId: 100,
  userName: '入金日検証会員',
  paymentItemId: 10,
  paymentMethod: null,
  money: { amountPaid: null, currency: 'JPY' },
  statusInfo: { status: 'UNPAID', validFrom: null, validUntil: null, paidAt: null },
  refund: { stripeRefundId: null, stripeReceiptUrl: null, refundedAt: null },
  audit: { note: null, createdAt: null, updatedAt: null },
}]

beforeEach(() => {
  setActivePinia(createPinia())
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-10-11T03:00:00Z'))
})
afterEach(() => vi.useRealTimers())

async function mountDialog(kind: 'single' | 'bulk') {
  const options = {
    props: { visible: true, defaultAmount: 5000, payments },
    global: { stubs: {
      Dialog: {
        props: ['visible'],
        template: '<section v-if="visible" role="dialog"><slot /><slot name="footer" /></section>',
      },
      teleport: true,
    } },
  }
  const wrapper = kind === 'single'
    ? await mountSuspended(PaymentRecordDialog, options)
    : await mountSuspended(PaymentBulkRecordDialog, options)
  const vm = wrapper.vm as unknown as { userId: number | null; toggle: (id: number) => void; onSubmit: () => void }
  function selectMember() {
    if (kind === 'single') vm.userId = 100
    else vm.toggle(100)
  }
  selectMember()
  await nextTick()
  const picker = wrapper.getComponent(DatePicker)
  const field = picker.get('input')
  const submit = wrapper.get(`[data-testid="payment-${kind === 'single' ? 'record' : 'bulk'}-submit"]`)
  function submitted() {
    const value = wrapper.emitted('submit')?.[0]?.[0]
    return (kind === 'single' ? value : (value as Record<string, unknown>[] | undefined)?.[0]) as Record<string, unknown> | undefined
  }
  return { wrapper, vm, picker, field, submit, selectMember, submitted }
}

describe.each(['single', 'bulk'] as const)('CMP-260910-1557 入金日（%s）', (kind) => {
  it('逐字入力した月末をユーザーTZの午前0時として送る', async () => {
    const { wrapper, field, submit, submitted } = await mountDialog(kind)
    try {
      await field.setValue('')
      const input = field.element as HTMLInputElement
      await field.trigger('focus')
      for (const character of '2026-09-30') {
        const caret = input.selectionStart ?? input.value.length
        input.value = input.value.slice(0, caret) + character + input.value.slice(caret)
        input.setSelectionRange(caret + 1, caret + 1)
        await field.trigger('input')
        await nextTick()
      }
      expect(input.value).toBe('2026-09-30')
      await field.trigger('blur')
      await submit.trigger('click')
      expect(submitted()).toMatchObject({ userId: 100, amountPaid: 5000, paymentMethod: 'CASH', paidAt: '2026-09-30T00:00:00+09:00' })
      expect(wrapper.emitted('submit')).toHaveLength(1)
    } finally { wrapper.unmount() }
  })

  it.each([
    ['2026-09-31', false],
    ['2026-09-31', true],
    ['2026-09-', false],
    ['2026-09-', true],
  ])('有効値から %s に変えた場合は旧入金日を送らない（離脱: %s）', async (text, blur) => {
    const { wrapper, vm, field, submit } = await mountDialog(kind)
    try {
      await field.setValue('2026-09-30')
      await field.setValue(text)
      if (blur) await field.trigger('blur')
      await nextTick()
      expect(field.element.value).toBe(text)
      await submit.trigger('click')
      vm.onSubmit()
      expect(wrapper.emitted('submit')).toBeUndefined()
      expect(wrapper.get('[role="alert"]').text()).toBe('common.dateInputInvalid')
    } finally { wrapper.unmount() }
  })

  it('必須入金日を空にした場合は送信できない', async () => {
    const { wrapper, vm, field, submit } = await mountDialog(kind)
    try {
      await field.setValue('')
      await field.trigger('blur')
      expect(submit.attributes('disabled')).toBeDefined()
      vm.onSubmit()
      expect(wrapper.emitted('submit')).toBeUndefined()
    } finally { wrapper.unmount() }
  })

  it.each(['typing', 'calendar'] as const)('無効入力を%sで訂正すると正常に保存できる', async (method) => {
    const { wrapper, picker, field, submit, submitted } = await mountDialog(kind)
    try {
      await field.setValue('2026-09-30')
      await field.setValue('2026-09-')
      await field.trigger('blur')
      if (method === 'typing') await field.setValue('２０２６年９月１５日')
      else {
        await field.trigger('focus')
        await picker.get('td[aria-label="15"]:not([data-p-other-month="true"]) span').trigger('click')
      }
      await field.trigger('blur')
      expect(wrapper.find('[role="alert"]').exists()).toBe(false)
      await submit.trigger('click')
      expect(submitted()?.paidAt).toBe('2026-09-15T00:00:00+09:00')
    } finally { wrapper.unmount() }
  })

  it('閉じて再表示すると入金日と入力エラーを初期化する', async () => {
    const { wrapper, field, selectMember, submitted } = await mountDialog(kind)
    try {
      await field.setValue('2026-09-30')
      await field.setValue('2026-09-')
      await wrapper.setProps({ visible: false })
      await wrapper.setProps({ visible: true })
      selectMember()
      await nextTick()
      expect(wrapper.find('[role="alert"]').exists()).toBe(false)
      const prefix = kind === 'single' ? 'record' : 'bulk'
      await wrapper.get(`[data-testid="payment-${prefix}-submit"]`).trigger('click')
      expect(submitted()?.paidAt).toBe('2026-10-11T00:00:00+09:00')
    } finally { wrapper.unmount() }
  })
})
