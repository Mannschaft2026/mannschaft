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
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 7, fullName: '本人', timezone: 'America/Los_Angeles' }, loadFromStorage: vi.fn() }))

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
    expect(wrapper.emitted('changed')).toHaveLength(1)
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
  it('本人の名前を補い、日時と予定日を各々の意味に沿って表示する', async () => {
    getHistory.mockResolvedValue({ data: [{ ...record, assignedAt: '2026-01-02T01:00:00', expectedReturnAt: '2026-01-02', returnedAt: '2026-01-02T02:00:00' }], meta: { total: 1, page: 0, size: 20, totalPages: 1 } })
    const wrapper = await render(false)
    await flushPromises()
    const text = wrapper.find('[data-testid="equipment-history"]').text()
    expect(text).toContain('本人')
    // JST の 1 月 2 日 01:00 はロサンゼルスでは 1 月 1 日 08:00。
    expect(text).toContain('01/01/2026 08:00')
    expect(text).toContain('01/01/2026 09:00')
    // 予定日は暦日なので、プロフィール TZ によって 1 月 1 日にならない。
    expect(text).toContain('01/02/2026')
    expect(wrapper.find('[data-testid="equipment-next-page"]').exists()).toBe(false)
  })
  it('保存成功後の再取得失敗でも変更通知し、再送を抑止する', async () => {
    getHistory.mockResolvedValueOnce({ data: [record], meta: { total: 1, page: 0, size: 20, totalPages: 1 } }).mockRejectedValueOnce(new Error('network'))
    const wrapper = await render()
    await flushPromises()
    await wrapper.find('#equipment-member').setValue('7')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.emitted('changed')).toHaveLength(1)
    await wrapper.find('form').trigger('submit')
    expect(assignEquipment).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="equipment-refresh"]').exists()).toBe(true)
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
