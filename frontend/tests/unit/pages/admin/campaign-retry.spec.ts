import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import CampaignsPage from '~/pages/admin/campaigns.vue'

const mocks = vi.hoisted(() => ({ list: vi.fn(), create: vi.fn(), update: vi.fn(), get: vi.fn() }))
vi.mock('~/composables/useCampaignApi', () => ({ useCampaignApi: () => ({ getCampaigns: mocks.list, createCampaign: mocks.create, updateCampaign: mocks.update, getCampaign: mocks.get }) }))
const settle = () => new Promise(resolve => setTimeout(resolve, 0))

beforeEach(() => {
  useFeatureFlagStore().closureState = 'open'
  mocks.list.mockReset().mockResolvedValue({ data: [], meta: { hasNext: false, nextCursor: null, limit: 20 } })
  mocks.create.mockReset()
  mocks.update.mockReset()
  mocks.get.mockReset()
})

describe('キャンペーンの結果不明', () => {
  it('一覧を読み直しても新規作成を解放せず、同じ本文と冪等キーで再試行する', async () => {
    mocks.create.mockRejectedValueOnce(new Error('connection lost')).mockResolvedValueOnce({ data: { id: 'created', name: 'Spring', version: 1, status: 'DRAFT' } })
    const wrapper = await mountSuspended(CampaignsPage, { global: { stubs: { teleport: true } } })
    await settle()
    const create = wrapper.findAll('button').find(b => b.text() === 'Create')!
    await create.trigger('click')
    const inputs = wrapper.findAll('[role="dialog"] input')
    await inputs[0]!.setValue('Spring')
    await inputs[1]!.setValue('PLAN-A')
    const dates = wrapper.findAll('[role="dialog"] input[type="datetime-local"]')
    await dates[0]!.setValue('2026-04-01T00:00')
    await dates[1]!.setValue('2026-05-01T00:00')
    await wrapper.findAll('[role="dialog"] button').find(b => b.text() === 'Save')!.trigger('click')
    await settle()
    expect(mocks.create).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('Retry same operation')
    await wrapper.findAll('button').find(b => b.text() === 'Retry same operation')!.trigger('click')
    await settle()
    expect(mocks.create).toHaveBeenCalledTimes(2)
    expect(mocks.create.mock.calls[1]).toEqual(mocks.create.mock.calls[0])
    expect(mocks.create.mock.calls[0]![1]).toMatch(/^[0-9a-f-]{36}$/i)
    expect(mocks.create.mock.calls[0]![0]).toMatchObject({ startsAt: '2026-03-31T15:00:00.000Z', endsAt: '2026-04-30T15:00:00.000Z' })
    expect(wrapper.text()).toContain('created')
  }, 30000)
  it('更新応答喪失後の競合は同じ版で再試行し、対象 ID を個別に再取得できる', async () => {
    const draft = { id: 'draft-id', name: 'Original', status: 'DRAFT', version: 3, revision: null, products: [{ productKind: 'PLAN', productKey: 'PLAN-A' }], scopeKinds: ['ORG'], startsAt: '2026-03-31T15:00:22.123456Z', endsAt: '2026-04-30T15:00:44.654321Z', discountBps: 1000, duration: 'FIRST_INVOICE', months: null, usageLimit: null }
    mocks.list.mockResolvedValue({ data: [draft], meta: { hasNext: false, nextCursor: null, limit: 20 } })
    mocks.update.mockRejectedValueOnce(new Error('lost')).mockRejectedValueOnce({ status: 409 })
    mocks.get.mockResolvedValue({ data: { ...draft, version: 4 } })
    const wrapper = await mountSuspended(CampaignsPage, { global: { stubs: { teleport: true } } })
    await settle()
    await wrapper.findAll('button').find(b => b.text() === 'Edit')!.trigger('click')
    await wrapper.findAll('[role="dialog"] button').find(b => b.text() === 'Save')!.trigger('click')
    await settle()
    expect(mocks.update.mock.calls[0]![1]).toMatchObject({ expectedVersion: 3, startsAt: draft.startsAt, endsAt: draft.endsAt })
    await wrapper.findAll('button').find(b => b.text() === 'Retry same operation')!.trigger('click')
    await settle()
    expect(mocks.update.mock.calls[1]).toEqual(mocks.update.mock.calls[0])
    await wrapper.findAll('button').find(b => b.text() === 'Refresh this campaign')!.trigger('click')
    await settle()
    expect(mocks.get).toHaveBeenCalledWith('draft-id')
    expect(wrapper.text()).toContain('v4')
    expect(mocks.create).not.toHaveBeenCalled()
  }, 30000)

})
