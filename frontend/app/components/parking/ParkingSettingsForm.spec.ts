import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ParkingSettingsForm from './ParkingSettingsForm.vue'

const mockApi = vi.fn()
vi.mock('~/composables/useApi', () => ({ useApi: () => mockApi }))

const notify = { success: vi.fn(), error: vi.fn() }
const handleApiError = vi.fn()
mockNuxtImport('useI18n', () => () => ({ t: (k: string) => k }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))

const current = {
  id: 1,
  scopeType: 'TEAM',
  scopeId: '5',
  maxSpacesPerUser: 2,
  maxVisitorReservationsPerDay: 3,
  visitorReservationMaxDaysAhead: 14,
  visitorReservationRequiresApproval: false,
  visitorSelfCheckInAllowed: true,
}

async function mountForm() {
  const wrapper = await mountSuspended(ParkingSettingsForm, {
    props: { scopeType: 'team', scopeId: '5' },
  })
  await flushPromises()
  return wrapper
}

describe('ParkingSettingsForm（来客予約の本人チェックイン・完了。CMP-261209-0440）', () => {
  beforeEach(() => {
    mockApi.mockReset()
    notify.success.mockReset()
    notify.error.mockReset()
    handleApiError.mockReset()
  })

  it('設定を取得してトグルと説明を表示し、変更がなければ保存できない', async () => {
    mockApi.mockResolvedValueOnce({ data: { ...current } })
    const wrapper = await mountForm()

    expect(mockApi).toHaveBeenCalledWith('/api/v1/teams/5/parking/settings')
    expect(wrapper.text()).toContain('parking.settings.visitorGroup')
    expect(wrapper.text()).toContain('parking.settings.visitorSelfCheckInAllowed')
    expect(wrapper.text()).toContain('parking.settings.visitorSelfCheckInAllowedHint')
    expect(wrapper.find('[data-testid="parking-settings-save"]').attributes('disabled')).toBeDefined()
  })

  it('オフにして保存すると、既存項目の現在値を添えて PUT する', async () => {
    mockApi.mockResolvedValueOnce({ data: { ...current } })
    const wrapper = await mountForm()
    mockApi.mockResolvedValueOnce({ data: { ...current, visitorSelfCheckInAllowed: false } })

    await wrapper.find('[data-testid="parking-visitor-self-check-in"] input').setValue(false)
    await wrapper.find('[data-testid="parking-settings-save"]').trigger('click')
    await flushPromises()

    expect(mockApi).toHaveBeenLastCalledWith('/api/v1/teams/5/parking/settings', {
      method: 'PUT',
      body: {
        maxSpacesPerUser: 2,
        maxVisitorReservationsPerDay: 3,
        visitorReservationMaxDaysAhead: 14,
        visitorReservationRequiresApproval: false,
        visitorSelfCheckInAllowed: false,
      },
    })
    expect(notify.success).toHaveBeenCalledWith('parking.settings.saved')
  })

  it('保存の 403 は利用言語の文言で知らせる（握りつぶさない）', async () => {
    mockApi.mockResolvedValueOnce({ data: { ...current } })
    const wrapper = await mountForm()
    mockApi.mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'COMMON_002' } } })

    await wrapper.find('[data-testid="parking-visitor-self-check-in"] input').setValue(false)
    await wrapper.find('[data-testid="parking-settings-save"]').trigger('click')
    await flushPromises()

    expect(notify.error).toHaveBeenCalledWith('dialog.error', 'parking.errors.forbidden')
  })
})
