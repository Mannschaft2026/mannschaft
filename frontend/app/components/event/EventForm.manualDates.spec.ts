import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import EventForm from './EventForm.vue'

const api = vi.hoisted(() => ({ createEvent: vi.fn(), updateEvent: vi.fn(), getEvent: vi.fn() }))
mockNuxtImport('useEventApi', () => () => api)

beforeEach(() => {
  vi.resetAllMocks()
  api.createEvent.mockResolvedValue({})
  api.updateEvent.mockResolvedValue({})
  api.getEvent.mockResolvedValue({ data: { content: { subtitle: '編集対象' } } })
})

describe('イベント受付日時の手入力', () => {
  it.each([
    ['starts', 'team', undefined, 'registrationStartsAt'],
    ['ends', 'organization', 83, 'registrationEndsAt'],
  ] as const)('不正な受付日時 %s を拒み、修正後の日時で保存する', async (field, scopeType, eventId, payloadKey) => {
    const wrapper = await mountSuspended(EventForm, {
      props: { scopeType, scopeId: 'scope-a', eventId, visible: false },
      attachTo: document.body,
      global: {
        stubs: {
          Dialog: { template: '<div><slot /><slot name="footer" /></div>' },
          EventSurveyPicker: true,
        },
      },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    await wrapper.get('input[data-testid="team-event-title-input"]').setValue('受付テスト')
    const input = wrapper.get<HTMLInputElement>(`#event-registration-${field}-at`)
    const submit = wrapper.get('[data-testid="team-event-form-submit"]')
    await input.setValue('2026/12/14 13:25')
    await input.setValue('2026/12/14 99:25')
    await submit.trigger('click')
    await flushPromises()
    expect(api.createEvent).not.toHaveBeenCalled()
    expect(api.updateEvent).not.toHaveBeenCalled()

    await input.setValue('2026/12/15 13:25')
    await submit.trigger('click')
    await flushPromises()
    const request = expect.objectContaining({ [payloadKey]: new Date(2026, 11, 15, 13, 25).toISOString() })
    if (eventId === undefined) {
      expect(api.createEvent).toHaveBeenCalledExactlyOnceWith('team', 'scope-a', request)
    } else {
      expect(api.updateEvent).toHaveBeenCalledExactlyOnceWith('organization', 'scope-a', eventId, request)
    }
  })
})
