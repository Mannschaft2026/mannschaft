import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import type { components } from '~/types/generated'
import MyShiftsPage from './shifts.vue'

const mocks = vi.hoisted(() => ({ requests: vi.fn(), swaps: vi.fn(), handleApiError: vi.fn() }))
mockNuxtImport('useShiftApi', () => () => ({ getMyShiftRequests: mocks.requests, listMySwapRequests: mocks.swaps }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))

type Swap = components['schemas']['SwapRequestResponse']
const statuses = ['PENDING', 'OPEN_CALL', 'CLAIMED', 'ACCEPTED', 'APPROVED', 'REJECTED', 'CANCELLED'] as const
const statusKeys = ['shift.swap.list.statusPending', 'shift.myShifts.swapStatusOpenCall', 'shift.myShifts.swapStatusClaimed', 'shift.swap.list.statusAccepted', 'shift.swap.list.statusApproved', 'shift.swap.list.statusRejected', 'shift.swap.list.statusCancelled']
const request = { id: 71, scheduleId: 91, slotId: 81, userId: 1, slotDate: '2026-12-01', preference: 'AVAILABLE', note: '本人希望', inputSource: 'ADMIN', scheduleDeleted: true }
function swap(id = 1, overrides: Omit<Partial<Swap>, 'reason'> & { reason?: string | null } = {}) {
  return { id, status: 'PENDING', reason: '保存された理由', createdAt: '2026-12-01T12:34:00+09:00', ...overrides }
}
function pending<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((done) => { resolve = done })
  return { promise, resolve }
}
async function mountPage() {
  const wrapper = await mountSuspended(MyShiftsPage)
  await flushPromises()
  return wrapper
}
beforeEach(async () => {
  vi.clearAllMocks()
  mocks.requests.mockResolvedValue([request])
  mocks.swaps.mockResolvedValue([swap()])
  await useNuxtApp().$i18n.setLocale('en')
})
afterEach(async () => {
  await useNuxtApp().$i18n.setLocale('en')
})

describe('本人希望・交代履歴の独立表示', () => {
  it('両方0件はそれぞれ空表示になり、失敗とは表示しない', async () => {
    mocks.requests.mockResolvedValue([])
    mocks.swaps.mockResolvedValue([])
    const wrapper = await mountPage()
    expect(wrapper.get('[data-testid="my-requests"]').text()).toContain('No shifts found')
    expect(wrapper.get('[data-testid="my-swaps"]').text()).toContain('No swap requests yet')
    expect(wrapper.find('[data-testid="requests-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="swaps-error"]').exists()).toBe(false)
  })
  it('交代失敗時も希望・管理者入力・削除親表示を保ち、再試行は交代だけを再取得する', async () => {
    mocks.swaps.mockRejectedValueOnce(new Error('network'))
    const wrapper = await mountPage()
    expect(wrapper.get('[data-testid="my-shift-request-71"]').text()).toContain('本人希望')
    expect(wrapper.find('[data-testid="my-shift-admin-input-71"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="my-shift-schedule-deleted-71"]').text()).toContain('Shift schedule deleted')
    expect(wrapper.find('a[href="/shift/91"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="swaps-error"]').text()).toContain('Failed to fetch swap request history')
    expect(wrapper.get('[data-testid="my-swaps"]').text()).not.toContain('No swap requests yet')
    await wrapper.get('[data-testid="swaps-error-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="my-swap-request-1"]').text()).toContain('保存された理由')
    expect(mocks.requests).toHaveBeenCalledTimes(1)
    expect(mocks.swaps).toHaveBeenCalledTimes(2)
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
  })
  it('希望失敗時も交代を保ち、再試行は希望だけを再取得する', async () => {
    mocks.requests.mockRejectedValueOnce(new Error('network'))
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="my-swap-request-1"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="my-requests"]').text()).not.toContain('No shifts found')
    await wrapper.get('[data-testid="requests-error-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="my-shift-request-71"]').exists()).toBe(true)
    expect(mocks.requests).toHaveBeenCalledTimes(2)
    expect(mocks.swaps).toHaveBeenCalledTimes(1)
  })
  it.each(['requests', 'swaps'] as const)('%sの読込中も他方の結果を表示する', async (side) => {
    const deferred = pending<never[]>()
    mocks[side].mockReturnValueOnce(deferred.promise)
    const wrapper = await mountPage()
    const loadingSection = wrapper.get(`[data-testid="my-${side}"]`)
    expect(loadingSection.findComponent({ name: 'PageLoading' }).exists()).toBe(true)
    expect(wrapper.find(`[data-testid="${side === 'requests' ? 'my-swap-request-1' : 'my-shift-request-71'}"]`).exists()).toBe(true)
    deferred.resolve([])
    await flushPromises()
    expect(loadingSection.findComponent({ name: 'PageLoading' }).exists()).toBe(false)
  })
  it('多数・長文・null/空理由を保存値のまま扱い、補完情報と親リンクや操作を出さない', async () => {
    const longReason = '<script>private</script>' + '長い理由'.repeat(300)
    mocks.swaps.mockResolvedValue(Array.from({ length: 30 }, (_, i) => swap(i + 1, { reason: i === 0 ? longReason : i === 1 ? null : '', requesterName: '補完氏名', slotDate: '2099-01-01', startTime: '23:59:00' })))
    const wrapper = await mountPage()
    const section = wrapper.get('[data-testid="my-swaps"]')
    expect(section.findAll('[data-testid^="my-swap-request-"]')).toHaveLength(30)
    expect(section.get('[data-testid="my-swap-request-1"]').text()).toContain(longReason)
    expect(section.find('script').exists()).toBe(false)
    expect(section.text()).not.toMatch(/補完氏名|2099-01-01|23:59:00|null|undefined/)
    expect(section.find('a, button').exists()).toBe(false)
    expect(section.find('time').attributes('datetime')).toBe('2026-12-01T12:34:00+09:00')
  })
  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)('%sで入口と7状態を翻訳して表示する', async (locale) => {
    await useNuxtApp().$i18n.setLocale(locale)
    mocks.swaps.mockResolvedValue(statuses.map((status, i) => swap(i + 1, { status })))
    const wrapper = await mountPage()
    const { t } = useNuxtApp().$i18n
    expect(wrapper.text()).toContain(t('shift.myShifts.title'))
    for (const [i, key] of statusKeys.entries()) {
      const text = wrapper.get(`[data-testid="my-swap-request-${i + 1}"]`).text()
      expect(text).toContain(t(key))
      expect(text).not.toContain(statuses[i])
      expect(text).not.toContain('shift.')
    }
  })
})
