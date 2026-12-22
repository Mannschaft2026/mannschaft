import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DatePicker from 'primevue/datepicker'
import { nextTick, ref } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import Page from './schedule-keeps.vue'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'

applyDatePickerManualInputFix(DatePicker)

const { createScheduleKeep } = vi.hoisted(() => ({ createScheduleKeep: vi.fn() }))
vi.mock('~/composables/schedule/useScheduleKeep', () => ({
  useScheduleKeepApi: () => ({
    listScheduleKeeps: vi.fn().mockResolvedValue({ data: [] }),
    createScheduleKeep,
  }),
}))
mockNuxtImport('useTeamAccessGate', async () => {
  const { ref } = await import('vue')
  return () => ({ team: ref(null), state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => unknown) => { void fn() } })
})
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' } }))
mockNuxtImport('useRoleAccess', () => () => ({
  isMember: ref(true),
  isAdminOrDeputy: ref(true),
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))

async function mountForm() {
  const wrapper = await mountSuspended(Page, {
    attachTo: document.body,
    global: {
      stubs: {
        PageHeader: true,
        SelectButton: true,
        ScheduleKeepGuideModal: true,
        ScheduleKeepConvertDialog: true,
      },
    },
  })
  const form = wrapper.get('form')
  await form.get('[data-testid="schedule-keep-title-input"]').setValue('候補日のあるキープ')
  await form.get('[data-testid="schedule-keep-details-toggle"]').trigger('click')
  const picker = wrapper.getComponent(DatePicker)
  return { wrapper, form, picker, input: picker.get('input') }
}

beforeEach(() => {
  createScheduleKeep.mockReset().mockResolvedValue({})
})

describe('CMP-260910-1557 キープの候補日入力', () => {
  it.each([
    ['2027/09/15, 2027/09/', false],
    ['2027/09/15, 2027/09/31', true],
    ['2027/09/15, 2027/09/29 extra', true],
  ])('無効または途中の候補日 %s を以前の日付で登録しない（離脱: %s）', async (typed, blur) => {
    const { wrapper, form, picker, input } = await mountForm()
    try {
      await input.trigger('focus')
      await input.setValue('2027/09/15, 2027/09/30')
      expect(picker.props('modelValue')).toHaveLength(2)
      await input.setValue(typed)
      if (blur) {
        await input.trigger('blur')
        await nextTick()
      }
      await form.trigger('submit')
      await flushPromises()
      expect(createScheduleKeep).not.toHaveBeenCalled()
      expect(form.get('[role="alert"]').text()).toBe('Enter valid candidate dates.')
      expect(input.element.value).toBe(typed)
    } finally {
      wrapper.unmount()
    }
  })

  it.each([
    { typed: '2027/09/15, 2027/09/28', candidateDates: ['2027-09-15', '2027-09-28'] },
    { typed: '', candidateDates: [] },
  ])('無効な入力を $typed に修正すると登録できる', async ({ typed, candidateDates }) => {
    const { wrapper, form, input } = await mountForm()
    try {
      await input.setValue('2027/09/15, 2027/09/30')
      await input.setValue('2027/09/15, 2027/09/')
      const toggle = form.get('[data-testid="schedule-keep-details-toggle"]')
      await toggle.trigger('click')
      await form.trigger('submit')
      expect(createScheduleKeep).not.toHaveBeenCalled()
      expect(input.element.value).toBe('2027/09/15, 2027/09/')
      expect(form.get('[role="alert"]').isVisible()).toBe(true)
      await input.setValue(typed)
      await input.trigger('blur')
      await form.trigger('submit')
      await flushPromises()
      expect(createScheduleKeep).toHaveBeenCalledExactlyOnceWith(
        'team', 'team-a', expect.objectContaining({ candidateDates }),
      )
    } finally {
      wrapper.unmount()
    }
  })

  it('無効な入力のあとにカレンダーで日付を選ぶと登録できる', async () => {
    const { wrapper, form, picker, input } = await mountForm()
    try {
      await input.setValue('2027/09/15')
      await input.setValue('2027/09/15, 2027/09/')
      await input.trigger('blur')
      await nextTick()
      const button = picker.get('button[aria-haspopup="dialog"]')
      await button.trigger('click')
      expect(button.attributes('aria-expanded')).toBe('true')
      const id = button.attributes('aria-controls')
      expect(id).toBeTruthy()
      const panel = document.getElementById(id ?? '')
      expect(panel).not.toBeNull()
      const day = panel?.querySelector<HTMLElement>('td[aria-label="16"] span')
      expect(day).not.toBeNull()
      day!.click()
      await nextTick()
      await form.trigger('submit')
      await flushPromises()
      expect(createScheduleKeep).toHaveBeenCalledExactlyOnceWith(
        'team', 'team-a', expect.objectContaining({ candidateDates: ['2027-09-15', '2027-09-16'] }),
      )
    } finally {
      wrapper.unmount()
    }
  })
})
