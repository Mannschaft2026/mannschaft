import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import EquipmentDetail from '~/components/equipment/EquipmentDetail.vue'

const getEquipment = vi.fn()
const getHistory = vi.fn()
const assignEquipment = vi.fn()
const returnEquipment = vi.fn()
const api = vi.fn()
const getMembers = vi.fn()
mockNuxtImport('useEquipmentApi', () => () => ({ getEquipment, getHistory, assignEquipment, returnEquipment }))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers }))
mockNuxtImport('useApi', () => () => (...args: unknown[]) => api(...args))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 7 }, loadFromStorage: vi.fn() }))

const item = { id: 3, name: 'Ball', availableQuantity: 4, quantity: 4 }
const record = { assignmentId: 11, assignedToUserId: 7, assignedToDisplayName: null, quantity: 1, assignedAt: '2026-01-01', returnedAt: null }
const dialog = { template: '<div><slot /></div>' }
const button = { props: ['label', 'disabled'], template: '<button :disabled="disabled"><slot />{{ label }}</button>' }

async function render(canManage = true, scopeType: 'team' | 'organization' = 'team') {
  return mountSuspended(EquipmentDetail, { props: { scopeType, scopeId: 'alpha', equipmentId: 3, canManage }, global: { stubs: { Dialog: dialog, Button: button } } })
}

describe('備品詳細', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    getEquipment.mockResolvedValue({ data: item })
    getHistory.mockResolvedValue({ data: [record], meta: { total: 21, page: 0, size: 20, totalPages: 2 } })
    api.mockResolvedValue({ data: [{ userId: 7, displayName: 'Member', roleName: 'MEMBER' }, { userId: 8, displayName: 'Supporter', roleName: 'SUPPORTER' }] })
    assignEquipment.mockResolvedValue({})
    returnEquipment.mockResolvedValue({})
  })
  it('正式メンバーを選んで契約どおり貸し出し、在庫と履歴を再取得する', async () => {
    const wrapper = await render()
    await flushPromises()
    expect(wrapper.findAll('#equipment-member option')).toHaveLength(2)
    expect(api).toHaveBeenCalledWith('/api/v1/teams/alpha/members/all')
    await wrapper.find('#equipment-member').setValue('7')
    await wrapper.find('#equipment-quantity').setValue('2')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(assignEquipment).toHaveBeenCalledWith('team', 'alpha', 3, { assignedToUserId: 7, quantity: 2, expectedReturnAt: undefined, note: undefined })
    expect(getEquipment).toHaveBeenCalledTimes(2)
    expect(getHistory).toHaveBeenCalledTimes(2)
  })
  it('組織の直属メンバー全ページを取得し、正式メンバーだけを候補にする', async () => {
    getMembers.mockResolvedValueOnce({ data: [{ userId: 8, displayName: 'Supporter', roleName: 'SUPPORTER' }, { userId: 9, displayName: null, roleName: 'MEMBER' }], meta: { page: 0, totalPages: 2 } })
      .mockResolvedValueOnce({ data: [{ userId: 7, displayName: 'Member', roleName: 'MEMBER' }], meta: { page: 1, totalPages: 2 } })
    const wrapper = await render(true, 'organization')
    await flushPromises()
    expect(getMembers.mock.calls).toEqual([['alpha', { page: 0, size: 100 }], ['alpha', { page: 1, size: 100 }]])
    expect(api).not.toHaveBeenCalled()
    expect(wrapper.findAll('#equipment-member option')).toHaveLength(2)
    await wrapper.find('#equipment-member').setValue('7')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(assignEquipment).toHaveBeenCalledWith('organization', 'alpha', 3, { assignedToUserId: 7, quantity: 1, expectedReturnAt: undefined, note: undefined })
  })
  it('組織メンバー取得途中の失敗では部分的な候補を表示しない', async () => {
    getMembers.mockResolvedValueOnce({ data: [{ userId: 7, displayName: 'Member', roleName: 'MEMBER' }], meta: { page: 0, totalPages: 2 } })
      .mockRejectedValueOnce(new Error('network'))
    const wrapper = await render(true, 'organization')
    await flushPromises()
    expect(wrapper.findAll('#equipment-member option')).toHaveLength(1)
    expect(wrapper.find('[data-testid="equipment-assign"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
  })
  it('本人返却とページ移動は対象IDとページを渡す', async () => {
    const wrapper = await render(false)
    await flushPromises()
    await wrapper.find('[data-testid="equipment-return-11"]').trigger('click')
    await flushPromises()
    expect(returnEquipment).toHaveBeenCalledWith('team', 'alpha', 3, { assignmentId: 11, note: undefined })
    await wrapper.find('[data-testid="equipment-next-page"]').trigger('click')
    await flushPromises()
    expect(getHistory).toHaveBeenLastCalledWith('team', 'alpha', 3, 1)
  })
  it('結果不明の保存は再取得と確認が済むまで再送しない', async () => {
    assignEquipment.mockRejectedValueOnce(new Error('network'))
    const wrapper = await render()
    await flushPromises()
    await wrapper.find('#equipment-member').setValue('7')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    await wrapper.find('form').trigger('submit')
    expect(assignEquipment).toHaveBeenCalledTimes(1)
    await wrapper.find('[data-testid="equipment-refresh"]').trigger('click')
    await flushPromises()
    expect(getEquipment).toHaveBeenCalledTimes(2)
    await wrapper.find('form').trigger('submit')
    expect(assignEquipment).toHaveBeenCalledTimes(1)
  })
})
