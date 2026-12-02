import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { nextTick, ref } from 'vue'
import DatePicker from 'primevue/datepicker'
import BroadcastWizard from './BroadcastWizard.vue'
import BroadcastStep3Content from './BroadcastStep3Content.vue'
import type { WizardFormState } from '~/types/announcement_broadcast'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'

const { broadcast } = vi.hoisted(() => ({ broadcast: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useAnnouncementBroadcast', () => () => ({ broadcast, broadcasting: ref(false), broadcastError: ref(null) }))
mockNuxtImport('useBroadcastAudience', () => () => ({ previewAudience: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))
applyDatePickerManualInputFix(DatePicker)

beforeEach(() => {
  broadcast.mockReset()
  broadcast.mockResolvedValue({ warnings: [] })
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-10-11T03:00:00Z'))
})
afterEach(() => vi.useRealTimers())

async function mountWizard(channel: 'SCHEDULE' | 'SURVEY' | 'BULLETIN_THREAD', allDay = false) {
  const wrapper = await mountSuspended(BroadcastWizard, {
    props: { visible: true, scopeType: 'TEAM', scopeId: '1' },
    global: { stubs: {
      Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /></section>' },
      BroadcastStep1Audience: true,
      BroadcastStep2Channel: true,
      BroadcastGuideModal: true,
      teleport: true,
    } },
  })
  const vm = wrapper.vm as unknown as { currentStep: number; formState: WizardFormState; handleSubmit: () => Promise<void> }
  vm.formState = {
    step: 3, targetRole: 'MEMBERS_AND_ABOVE', targetMode: 'ALL', targetTeamIds: null,
    targetGroupIds: [], targetGroupRange: null, includeUnassigned: false, templateEmptied: false,
    selectedChannel: channel, templateId: null, priority: 'NORMAL', expiresAt: null,
    content: { title: '日付検証', startAt: '2027-09-15T17:30:00Z', allDay },
  }
  vm.currentStep = 3
  await nextTick()
  return { wrapper, vm, step: wrapper.getComponent(BroadcastStep3Content) }
}

const cases = [
  { name: '開始日時', channel: 'SCHEDULE', allDay: false, index: 0, valid: '2027/09/30 17:30', optional: false },
  { name: '終日開始日', channel: 'SCHEDULE', allDay: true, index: 0, valid: '2027/09/30', optional: false },
  { name: '終了日時', channel: 'SCHEDULE', allDay: false, index: 1, valid: '2027/09/30 17:30', optional: true },
  { name: 'アンケート締切', channel: 'SURVEY', allDay: false, index: 0, valid: '2027/09/30 17:30', optional: true },
  { name: '表示期限', channel: 'BULLETIN_THREAD', allDay: false, index: 0, valid: '2027/09/30 17:30', optional: true },
] as const

describe('CMP-260910-1557 配信の実DatePicker', () => {
  it.each(cases)('$nameの途中入力は、親送信入口へ直接通知しても旧値を送らない', async (test) => {
    const { wrapper, vm, step } = await mountWizard(test.channel, test.allDay)
    try {
      const input = step.findAllComponents(DatePicker)[test.index]!.get('input')
      await input.setValue(test.valid)
      await input.setValue('2027/09/')
      await input.trigger('blur')
      await nextTick()
      expect(input.element.value).toBe('2027/09/')
      step.vm.$emit('submit')
      await flushPromises()
      await vm.handleSubmit()
      expect(broadcast).not.toHaveBeenCalled()
      expect(step.find('[role="alert"]').exists()).toBe(true)
    } finally { wrapper.unmount() }
  })

  it.each(cases)('$nameの明示クリアは任意欄だけ受理する', async (test) => {
    const { wrapper, vm, step } = await mountWizard(test.channel, test.allDay)
    try {
      const input = step.findAllComponents(DatePicker)[test.index]!.get('input')
      await input.setValue(test.valid)
      await input.setValue('2027/09/')
      await input.setValue('')
      await input.trigger('blur')
      await vm.handleSubmit()
      expect(broadcast).toHaveBeenCalledTimes(test.optional ? 1 : 0)
    } finally { wrapper.unmount() }
  })

  it('終日開始日の不正入力をカレンダー選択で訂正できる', async () => {
    const { wrapper, vm, step } = await mountWizard('SCHEDULE', true)
    try {
      const picker = step.findAllComponents(DatePicker)[0]!
      const input = picker.get('input')
      await input.setValue('2027/09/30')
      await input.setValue('2027/09/31')
      await input.trigger('blur')
      await input.trigger('focus')
      await picker.get('td[aria-label="15"]:not([data-p-other-month="true"]) span').trigger('click')
      await vm.handleSubmit()
      expect(broadcast).toHaveBeenCalledWith(expect.objectContaining({ content: expect.objectContaining({ startAt: new Date(2027, 8, 15).toISOString() }) }))
    } finally { wrapper.unmount() }
  })
})
