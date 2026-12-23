import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import BillingManagePanel from './BillingManagePanel.vue'

const mockApi = vi.fn()
vi.mock('~/composables/useApi', () => ({ useApi: () => mockApi }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string, params?: unknown) => params ? `${key}:${JSON.stringify(params)}` : key }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))

const pending = { changeId: 'change-1', status: 'REQUIRES_ACTION', toPlanKey: 'PLUS', canCancelPendingChange: true }
function summary(change: unknown = pending, cancellation: unknown = null) {
  return { data: { activePlan: { contractId: 'contract-1', planKey: 'BASIC', version: 3, pendingChange: change, pendingChangeCancellation: cancellation }, activeAddons: [], entitledFeatures: [] } }
}
async function mount(canManage = false) {
  const wrapper = await mountSuspended(BillingManagePanel, {
    props: { scopeKind: 'TEAM', scopeId: 'team', canManage },
    global: { stubs: { BillingPriceReconcileTodo: true } },
  })
  await flushPromises()
  return wrapper
}
beforeEach(() => { mockApi.mockReset(); vi.restoreAllMocks() })

describe('pending plan change cancellation', () => {
  it('distinguishes a paid plan with no listed features from Free', async () => {
    mockApi.mockResolvedValueOnce(summary(null))
    const wrapper = await mount()
    expect(wrapper.text()).toContain('BASIC')
    expect(wrapper.text()).toContain('billing.manage.noEntitledFeatures')
    expect(wrapper.text()).not.toContain('billing.manage.noContract')
  })

  it('does not display Free when the summary is forbidden', async () => {
    mockApi.mockRejectedValueOnce({ statusCode: 403 })
    const wrapper = await mount()
    expect(wrapper.find('[data-testid="billing-summary-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('billing.manage.noContract')
  })

  it('allows an authorized non-admin to identify and confirm the change, then refreshes the result', async () => {
    mockApi.mockResolvedValueOnce(summary()).mockResolvedValueOnce({ data: {} }).mockResolvedValueOnce(summary(null, { changeId: 'change-1', status: 'CANCELLED' }))
    const confirm = vi.fn().mockReturnValue(true)
    vi.stubGlobal('confirm', confirm)
    const wrapper = await mount()
    expect(wrapper.find('[data-testid="billing-change-plan"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="pending-change-target"]').text()).toContain('PLUS')
    await wrapper.get('[data-testid="cancel-pending-change"]').trigger('click')
    await flushPromises()
    expect(confirm).toHaveBeenCalledWith(expect.stringContaining('PLUS'))
    expect(mockApi).toHaveBeenNthCalledWith(2, '/api/v1/me/billing/contracts/contract-1/changes/change-1/cancel', expect.objectContaining({ method: 'POST', body: { version: 3 }, headers: { 'Idempotency-Key': expect.any(String) } }))
    expect(wrapper.get('[data-testid="pending-cancellation-status"]').text()).toContain('CANCELLED')
  })
  it('does not submit when confirmation is declined or permission is absent', async () => {
    mockApi.mockResolvedValueOnce(summary())
    vi.stubGlobal('confirm', vi.fn().mockReturnValue(false))
    const wrapper = await mount()
    await wrapper.get('[data-testid="cancel-pending-change"]').trigger('click')
    expect(mockApi).toHaveBeenCalledTimes(1)
    wrapper.unmount()
    mockApi.mockResolvedValueOnce(summary({ ...pending, canCancelPendingChange: false }))
    const denied = await mount(true)
    expect(denied.find('[data-testid="cancel-pending-change"]').exists()).toBe(false)
    expect(denied.find('[data-testid="billing-change-plan"]').exists()).toBe(true)
  })
  it.each(['PROCESSING', 'CANCELLED', 'PAID', 'EXPIRED'])('blocks cancellation for matching %s but not an earlier change', async (status) => {
    mockApi.mockResolvedValueOnce(summary(pending, { changeId: 'change-1', status }))
    // PROCESSING starts a bounded poll. Supply a terminal response immediately.
    if (status === 'PROCESSING') mockApi.mockResolvedValueOnce(summary(pending, { changeId: 'change-1', status: 'PAID' }))
    const matching = await mount()
    expect(matching.find('[data-testid="cancel-pending-change"]').exists()).toBe(false)
    matching.unmount()
    mockApi.mockResolvedValueOnce(summary(pending, { changeId: 'old-change', status }))
    if (status === 'PROCESSING') mockApi.mockResolvedValueOnce(summary(pending, { changeId: 'old-change', status: 'PAID' }))
    const earlier = await mount()
    expect(earlier.find('[data-testid="cancel-pending-change"]').exists()).toBe(true)
  })
  it('allows a retry when the matching cancellation needs one', async () => {
    mockApi.mockResolvedValueOnce(summary(pending, { changeId: 'change-1', status: 'RETRY_REQUIRED' }))
    const wrapper = await mount()
    expect(wrapper.find('[data-testid="cancel-pending-change"]').exists()).toBe(true)
  })
  it('resumes status checks after reload while cancellation is processing', async () => {
    mockApi.mockResolvedValueOnce(summary(pending, { changeId: 'change-1', status: 'PROCESSING' }))
      .mockResolvedValueOnce(summary(null, { changeId: 'change-1', status: 'EXPIRED' }))
    const wrapper = await mount()
    expect(mockApi).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[data-testid="pending-cancellation-status"]').text()).toContain('EXPIRED')
  })
  it('prevents duplicate submissions and refreshes on conflict', async () => {
    let reject!: (error: unknown) => void
    mockApi.mockResolvedValueOnce(summary()).mockImplementationOnce(() => new Promise((_, r) => { reject = r })).mockResolvedValueOnce(summary(null, { status: 'PAID' }))
    vi.stubGlobal('confirm', vi.fn().mockReturnValue(true))
    const wrapper = await mount()
    const button = wrapper.get('[data-testid="cancel-pending-change"]')
    await button.trigger('click')
    await button.trigger('click')
    expect(mockApi).toHaveBeenCalledTimes(2)
    reject({ statusCode: 409 })
    await flushPromises()
    expect(mockApi).toHaveBeenCalledTimes(3)
    expect(wrapper.get('[data-testid="pending-cancellation-status"]').text()).toContain('PAID')
  })
})
