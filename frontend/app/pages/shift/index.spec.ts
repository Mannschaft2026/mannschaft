import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick } from 'vue'
import PrimeVueDatePicker from 'primevue/datepicker'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import Page from './index.vue'

applyDatePickerManualInputFix(PrimeVueDatePicker)

const { createSchedule, listSchedules } = vi.hoisted(() => ({
  createSchedule: vi.fn(),
  listSchedules: vi.fn(),
}))
mockNuxtImport('useTeamStore', () => () => ({
  myTeams: [{ id: 12, role: 'ADMIN' }],
  fetchMyTeams: vi.fn(),
}))
mockNuxtImport('useShiftApi', () => () => ({ createSchedule, listSchedules }))
mockNuxtImport('useShiftRequestApi', () => () => ({ getRequestSummary: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn() }))

const Dialog = defineComponent({
  props: { visible: Boolean },
  emits: ['update:visible'],
  setup:
    (_, { slots }) =>
    () =>
      h('div', [slots.default?.(), slots.footer?.()]),
})
const DatePicker = defineComponent({
  name: 'DatePicker',
  props: { modelValue: Date, showTime: Boolean, hourFormat: String },
  emits: ['update:modelValue', 'date-select'],
  setup: () => () => h('input'),
})
beforeEach(() => {
  createSchedule.mockReset().mockResolvedValue({})
  listSchedules.mockReset().mockResolvedValue([])
})
interface PageVm {
  selectedTeamId: number
  createForm: { title: string; startDate: string; endDate: string; requestDeadline: Date | null }
  handleCreate: () => Promise<void>
}
async function mountPage(useRealDatePicker = false) {
  const wrapper = await mountSuspended(Page, {
    global: {
      stubs: {
        Dialog,
        PageHeader: true,
        Button: true,
        Select: true,
        InputText: !useRealDatePicker,
        DatePicker: useRealDatePicker ? PrimeVueDatePicker : DatePicker,
        PageLoading: true,
        DashboardEmptyState: true,
        ShiftGuideModal: true,
        ShiftScheduleCard: true,
      },
    },
  })
  const vm = wrapper.vm as unknown as PageVm
  vm.selectedTeamId = 12
  Object.assign(vm.createForm, { title: '10月', startDate: '2026-10-05', endDate: '2026-10-11' })
  return { wrapper, vm }
}
describe('シフト新規作成のAPI契約', () => {
  it('実DatePickerで締切を逐字入力しても先頭桁を保持し、日時を送る', async () => {
    const { wrapper, vm } = await mountPage(true)
    try {
      const field = wrapper.findComponent(PrimeVueDatePicker).get('input')
      const input = field.element as HTMLInputElement
      await field.trigger('focus')
      for (const digit of '2027/09/15 17:30') {
        const pos = input.selectionStart ?? input.value.length
        input.value = input.value.slice(0, pos) + digit + input.value.slice(pos)
        input.setSelectionRange(pos + 1, pos + 1)
        await field.trigger('input')
        await nextTick()
      }
      expect(input.value).toBe('2027/09/15 17:30')
      await field.trigger('blur')
      await vm.handleCreate()
      expect(createSchedule).toHaveBeenCalledExactlyOnceWith(
        '12', expect.objectContaining({ requestDeadline: '2027-09-15T17:30' }),
      )
    } finally {
      wrapper.unmount()
    }
  })

  it('入力した壁時計日時をLocalDateTimeとして送る', async () => {
    const { wrapper, vm } = await mountPage()
    const picker = wrapper.findComponent({ name: 'DatePicker' })
    expect(picker.exists()).toBe(true)
    expect(picker.props('showTime')).toBe(true)
    expect(picker.props('hourFormat')).toBe('24')
    const chosenDate = new Date(2026, 9, 4, 23, 30)
    picker.vm.$emit('update:modelValue', chosenDate)
    await wrapper.vm.$nextTick()
    expect(vm.createForm.requestDeadline).toEqual(chosenDate)
    await vm.handleCreate()
    expect(createSchedule).toHaveBeenCalledWith(
      '12',
      expect.objectContaining({ requestDeadline: '2026-10-04T23:30' }),
    )
    expect(vm.createForm.requestDeadline).toBeNull()
  })
  it('不正・途中の締切は、既存値があっても離脱前後の作成を止める', async () => {
    const { wrapper, vm } = await mountPage(true)
    try {
      const field = wrapper.findComponent(PrimeVueDatePicker).get('input')
      await field.setValue('2026/12/31 23:59')
      for (const text of ['2026/12/31 24:00', '2026/02/30 17:30', '2026/12/31 17:', '2026/12/31 17:301']) {
        await field.setValue(text)
        await vm.handleCreate()
        await field.trigger('blur')
        await nextTick()
        expect(field.element.value).toBe(text)
        await vm.handleCreate()
        expect(wrapper.find('[role="alert"]').exists()).toBe(true)
        expect(createSchedule).not.toHaveBeenCalled()
      }
      await field.setValue('2026/12/31 23:59')
      await field.trigger('blur')
      expect(wrapper.find('[role="alert"]').exists()).toBe(false)
      await vm.handleCreate()
      expect(createSchedule).toHaveBeenCalledExactlyOnceWith(
        '12', expect.objectContaining({ requestDeadline: '2026-12-31T23:59' }),
      )
    } finally {
      wrapper.unmount()
    }
  })

  it('無効な締切を残して閉じたとき、再表示で以前の締切を保存しない', async () => {
    const { wrapper, vm } = await mountPage(true)
    try {
      const dialog = wrapper.getComponent(Dialog)
      dialog.vm.$emit('update:visible', true)
      await nextTick()
      const field = wrapper.findComponent(PrimeVueDatePicker).get('input')
      await field.setValue('2026/12/31 23:59')
      await field.setValue('2026/12/31 17:')
      dialog.vm.$emit('update:visible', false)
      await nextTick()
      dialog.vm.$emit('update:visible', true)
      await nextTick()
      expect(field.element.value).toBe('')
      expect(wrapper.find('[role="alert"]').exists()).toBe(false)
      await vm.handleCreate()
      expect(createSchedule).toHaveBeenCalledTimes(1)
      expect(JSON.parse(JSON.stringify(createSchedule.mock.calls[0]![1]))).not.toHaveProperty('requestDeadline')
    } finally {
      wrapper.unmount()
    }
  })

  it('無効な締切を明示的に消去した場合は、締切なしで保存できる', async () => {
    const { wrapper, vm } = await mountPage(true)
    try {
      const field = wrapper.findComponent(PrimeVueDatePicker).get('input')
      await field.setValue('2026/12/31 23:59')
      await field.setValue('2026/12/31 17:')
      await field.trigger('blur')
      await vm.handleCreate()
      expect(createSchedule).not.toHaveBeenCalled()
      await field.setValue('')
      await field.trigger('blur')
      await vm.handleCreate()
      expect(createSchedule).toHaveBeenCalledTimes(1)
      expect(JSON.parse(JSON.stringify(createSchedule.mock.calls[0]![1]))).not.toHaveProperty('requestDeadline')
    } finally {
      wrapper.unmount()
    }
  })

  it('日付だけ選ぶと時刻は23:59になる', async () => {
    const { wrapper, vm } = await mountPage()
    const picker = wrapper.findComponent({ name: 'DatePicker' })
    const picked = new Date(2026, 11, 31, 9, 17)
    picker.vm.$emit('update:modelValue', picked)
    picker.vm.$emit('date-select', picked)
    await wrapper.vm.$nextTick()
    expect(vm.createForm.requestDeadline).toEqual(new Date(2026, 11, 31, 23, 59))
  })
  it('カレンダー選択後の時刻変更が23:59の初期値に戻らない', async () => {
    const { wrapper, vm } = await mountPage(true)
    try {
      const picker = wrapper.findComponent(PrimeVueDatePicker)
      const picked = new Date(2027, 8, 15, 9, 17)
      picker.vm.$emit('update:modelValue', picked)
      picker.vm.$emit('date-select', picked)
      await nextTick()
      const field = picker.get('input')
      expect(field.element.value).toBe('2027/09/15 23:59')
      await field.setValue('2027/09/15 00:00')
      await field.trigger('blur')
      await vm.handleCreate()
      expect(createSchedule).toHaveBeenCalledExactlyOnceWith(
        '12', expect.objectContaining({ requestDeadline: '2027-09-15T00:00' }),
      )
    } finally {
      wrapper.unmount()
    }
  })

  it('任意締切が未入力ならJSON payloadから省略される', async () => {
    const { vm } = await mountPage()
    vm.createForm.requestDeadline = null
    await vm.handleCreate()
    const body = JSON.parse(JSON.stringify(createSchedule.mock.calls[0]![1])) as Record<
      string,
      unknown
    >
    expect(body).not.toHaveProperty('requestDeadline')
  })
  it('作成CTAは6言語で解決できる既存キーを使う', () => {
    const source = readFileSync(resolve(process.cwd(), 'app/pages/shift/index.vue'), 'utf8')
    const key = source.match(/:label="t\('([^']+)'\)"\s+icon="pi pi-check"/)?.[1]
    expect(key).toBeDefined()
    for (const locale of ['ja', 'en', 'zh', 'ko', 'es', 'de']) {
      const messages: Record<string, unknown> = Object.assign(
        {},
        ...['common', 'shift'].map(
          (file) =>
            JSON.parse(
              readFileSync(resolve(process.cwd(), 'app/locales', locale, `${file}.json`), 'utf8'),
            ) as Record<string, unknown>,
        ),
      )
      const value = key!
        .split('.')
        .reduce<unknown>(
          (node, part) =>
            node && typeof node === 'object' ? (node as Record<string, unknown>)[part] : undefined,
          messages,
        )
      expect(value).toBeTypeOf('string')
      expect(value).not.toBe(key)
      expect(value).not.toBe('')
    }
  })
})
