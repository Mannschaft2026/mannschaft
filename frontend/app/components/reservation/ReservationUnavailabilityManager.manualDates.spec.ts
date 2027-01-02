import { afterEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ReservationUnavailabilityManager from './ReservationUnavailabilityManager.vue'

const api = vi.hoisted(() => ({
  createBlockedTime: vi.fn(), getBlockedTimeImpact: vi.fn(), listBlockedTimes: vi.fn(),
  getLines: vi.fn(), getBusinessHours: vi.fn(),
}))
mockNuxtImport('useReservationApi', () => () => api)
mockNuxtImport('useResourceName', () => () => ({ resourceName: '担当者', load: async () => undefined }))
mockNuxtImport('useI18n', async () => {
  const { ref } = await import('vue')
  const locale = ref('ja')
  return () => ({ t: (key: string) => key, locale })
})

afterEach(() => vi.useRealTimers())

describe('予約不可日の手入力', () => {
  it('不正日は影響照会も登録も行わず、修正日のみ照会して登録する', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-02T03:00:00Z'))
    api.getBlockedTimeImpact.mockResolvedValue({ data: { affectedCount: 0, reservations: [] } })
    api.listBlockedTimes.mockResolvedValue({ data: [] })
    api.getLines.mockResolvedValue({ data: [] })
    api.getBusinessHours.mockResolvedValue({ data: [] })
    api.createBlockedTime.mockResolvedValue({})
    const wrapper = await mountSuspended(ReservationUnavailabilityManager, {
      props: { teamId: 'team-a', teamTimezone: 'Asia/Tokyo' }, attachTo: document.body,
    })
    await flushPromises()
    const input = wrapper.get<HTMLInputElement>('input[role="combobox"]:not([readonly])')
    const submit = wrapper.findAll('button').find(button => button.text() === 'reservation.unavailability.button.register')!
    expect(api.getBlockedTimeImpact).toHaveBeenCalled()
    api.getBlockedTimeImpact.mockClear()
    await input.setValue('2026/12/32')
    await submit.trigger('click')
    await flushPromises()
    expect(api.createBlockedTime).not.toHaveBeenCalled()
    expect(api.getBlockedTimeImpact).not.toHaveBeenCalled()

    let finishImpact: (value: { data: { affectedCount: number } }) => void = () => undefined
    api.getBlockedTimeImpact.mockReturnValueOnce(new Promise(resolve => { finishImpact = resolve }))
    await input.setValue('2026/12/14')
    await flushPromises()
    expect(api.getBlockedTimeImpact).toHaveBeenCalledExactlyOnceWith('team-a', expect.objectContaining({ date: '2026-12-14' }))
    await input.setValue('2026/12/32')
    await input.trigger('blur')
    await flushPromises()
    finishImpact({ data: { affectedCount: 1 } })
    await flushPromises()
    expect(wrapper.text()).not.toContain('reservation.unavailability.impact.warning')
    expect(input.element.value).toBe('2026/12/32')
    expect(api.getBlockedTimeImpact).toHaveBeenCalledTimes(1)
    api.getBlockedTimeImpact.mockClear()

    await input.setValue('2026/12/15')
    await flushPromises()
    expect(api.getBlockedTimeImpact).toHaveBeenCalledExactlyOnceWith('team-a', expect.objectContaining({ date: '2026-12-15' }))
    await submit.trigger('click')
    await flushPromises()
    expect(api.createBlockedTime).toHaveBeenCalledExactlyOnceWith('team-a', expect.objectContaining({ blockedDate: '2026-12-15' }))
  })
})
