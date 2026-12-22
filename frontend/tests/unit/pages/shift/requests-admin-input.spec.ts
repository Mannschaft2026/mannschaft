import { computed } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import ShiftRequestsPage from '~/pages/shift/[id]/requests.vue'
import type { ShiftRequestResponse, ShiftScheduleResponse, ShiftScheduleStatus, ShiftSlotResponse } from '~/types/shift'

/**
 * CMP-261204-2259: シフト管理者がメンバーの希望を入力・変更・削除する画面（希望一覧）。
 * - 同じ日の2枠を枠ごとの列で出す（日付で潰さない）
 * - 「管理者入力」の印
 * - 受付中・調整中かつ管理権限があるときだけセルから入力ダイアログを開ける
 * - 未入力セルは POST admin-input、入力済みセルは PATCH / DELETE（管理者として）
 */

const getSchedule = vi.fn()
const listSlots = vi.fn()
const listRequests = vi.fn()
const getRequestSummary = vi.fn()
const submitAdminInput = vi.fn()
const updateRequest = vi.fn()
const deleteRequest = vi.fn()
const getAllMembers = vi.fn()
const handleApiError = vi.fn()
const confirmRequire = vi.fn()
let canManage = true

vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({ getAllMembers }),
}))

const teamStore = {
  get myTeams() { return [{ id: 1, role: 'ADMIN', name: 'Alpha', slug: 'alpha' }] },
  fetchMyTeams: vi.fn(async () => {}),
}

mockNuxtImport('useShiftPermission', () => () => ({
  canManageShift: computed(() => canManage),
  canViewShift: computed(() => true),
  canViewHourlyRate: computed(() => canManage),
  isDeputyWithoutManage: computed(() => false),
  isScopeAdmin: computed(() => canManage),
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useConfirm', () => () => ({ require: confirmRequire }))
mockNuxtImport('useRoute', () => () => ({ params: { id: '91' }, path: '/shift/91/requests' }))
mockNuxtImport('useTeamStore', () => () => teamStore)
mockNuxtImport('useShiftApi', () => () => ({ getSchedule }))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots, deleteSlot: vi.fn(), bulkCreateSlots: vi.fn() }))
mockNuxtImport('useShiftRequestApi', () => () => ({
  listRequests, getRequestSummary, submitAdminInput, updateRequest, deleteRequest,
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), warn: vi.fn(), error: vi.fn() }))
mockNuxtImport('navigateTo', () => vi.fn())

function schedule(status: ShiftScheduleStatus): ShiftScheduleResponse {
  return {
    id: 91, teamId: 1,
    content: { title: '管理者入力シフト', periodType: 'WEEKLY', note: null },
    period: { startDate: '2026-12-10', endDate: '2026-12-11', requestDeadline: null },
    status: { status, publishedAt: null, publishedBy: null },
    audit: { createdBy: 3, createdAt: '2026-12-01T00:00:00', updatedAt: '2026-12-01T00:00:00' },
  }
}
function slot(id: number, startTime: string, endTime: string): ShiftSlotResponse {
  return {
    version: 0, id, scheduleId: 91,
    time: { slotDate: '2026-12-10', startTime, endTime, endsNextDay: false },
    position: { positionId: null, positionName: null, requiredCount: 1 },
    assignedUserIds: [], assignmentMasked: false, note: null,
  }
}
function request(id: number, userId: number, slotId: number, extra: Partial<ShiftRequestResponse> = {}): ShiftRequestResponse {
  return {
    id, scheduleId: 91, userId, slotId, slotDate: '2026-12-10', preference: 'PREFERRED', note: null,
    submittedAt: '2026-12-01T00:00:00', inputSource: 'SELF', adminInputBy: null, adminInputAt: null,
    ...extra,
  } as ShiftRequestResponse
}

beforeEach(() => {
  vi.clearAllMocks()
  canManage = true
  getSchedule.mockResolvedValue(schedule('COLLECTING'))
  // 同じ日に午前・午後の2枠（CMP-261204-0812 の潰れ不具合の再現形）
  listSlots.mockResolvedValue([slot(302, '13:00:00', '17:00:00'), slot(301, '09:00:00', '12:00:00')])
  listRequests.mockResolvedValue([
    request(1, 7, 301, { preference: 'PREFERRED' }),
    request(2, 7, 302, { preference: 'ABSOLUTE_REST', inputSource: 'ADMIN', adminInputBy: 3, adminInputAt: '2026-12-02T10:00:00' }),
  ])
  getRequestSummary.mockResolvedValue({
    totalMembers: 2, submittedCount: 1, pendingCount: 1,
    preferredCount: 1, availableCount: 0, weakRestCount: 0, strongRestCount: 0, absoluteRestCount: 1,
    unavailableCount: 1, adminInputCount: 1,
  })
  getAllMembers.mockResolvedValue({ data: [
    { userId: 7, displayName: '山田花子', roleName: 'MEMBER' },
    { userId: 8, displayName: '佐藤太郎', roleName: 'MEMBER' },
    { userId: 9, displayName: '応援者', roleName: 'SUPPORTER' },
  ] })
  submitAdminInput.mockResolvedValue(request(3, 8, 301))
  updateRequest.mockResolvedValue(request(1, 7, 301))
  deleteRequest.mockResolvedValue(undefined)
})

async function mount() {
  const w = await mountSuspended(ShiftRequestsPage)
  await flushPromises()
  return w
}

describe('希望マトリクス（枠ごとの列）', () => {
  it('同じ日の2枠は別々の列になり、それぞれの希望を出す（日付で潰さない）', async () => {
    const w = await mount()
    expect(w.find('[data-testid="shift-requests-col-slot:301"]').exists()).toBe(true)
    expect(w.find('[data-testid="shift-requests-col-slot:302"]').exists()).toBe(true)
    const am = w.find('[data-testid="shift-requests-cell-7-slot:301"]')
    const pm = w.find('[data-testid="shift-requests-cell-7-slot:302"]')
    expect(am.find('[data-testid="shift-requests-admin-badge-7-slot:301"]').exists()).toBe(false)
    expect(pm.find('[data-testid="shift-requests-admin-badge-7-slot:302"]').exists()).toBe(true)
    expect(am.html()).not.toEqual(pm.html())
  })

  it('未提出のメンバーも行に出し、SUPPORTER は出さない', async () => {
    const w = await mount()
    expect(w.find('[data-testid="shift-requests-cell-8-slot:301"]').exists()).toBe(true)
    expect(w.find('[data-testid="shift-requests-cell-9-slot:301"]').exists()).toBe(false)
  })

  it('サマリーに管理者入力の件数を出す', async () => {
    const w = await mount()
    expect(w.find('[data-testid="shift-requests-admin-input-count"]').text()).toContain('1')
  })
})

describe('希望マトリクスのセル要素（D2）', () => {
  it('編集できるときはネイティブ button で、PrimeVue Button（p-button）ではない', async () => {
    const w = await mount()
    const cell = w.find('[data-testid="shift-requests-cell-8-slot:301"]')
    const el = cell.find('button')
    expect(el.exists()).toBe(true)
    expect(el.element.tagName).toBe('BUTTON')
    expect(el.classes()).not.toContain('p-button')
    expect(cell.find('.p-button').exists()).toBe(false)
  })

  it('編集できないときは div で button を含まない', async () => {
    canManage = false
    const w = await mount()
    const cell = w.find('[data-testid="shift-requests-cell-8-slot:301"]')
    expect(cell.find('button').exists()).toBe(false)
    expect(cell.find('div').exists()).toBe(true)
  })
})

describe('管理者入力の導線', () => {
  it('未入力セルを押すとダイアログが開き、保存で admin-input に枠 ID 付きで POST する', async () => {
    const w = await mount()
    await w.find('[data-testid="shift-requests-cell-8-slot:301"] button').trigger('click')
    await flushPromises()
    const save = document.querySelector('[data-testid="shift-admin-request-save"]') as HTMLButtonElement | null
    expect(save).not.toBeNull()
    expect(document.querySelector('[data-testid="shift-admin-request-delete"]')).toBeNull()
    save!.click()
    await flushPromises()
    expect(submitAdminInput).toHaveBeenCalledWith(expect.objectContaining({
      scheduleId: 91, userId: 8, slotId: 301, slotDate: '2026-12-10', preference: 'AVAILABLE',
    }))
    expect(updateRequest).not.toHaveBeenCalled()
    expect(listRequests).toHaveBeenCalledTimes(2)
    w.unmount()
  })

  it('入力済みセルの保存は PATCH、削除は確認のうえ DELETE', async () => {
    const w = await mount()
    await w.find('[data-testid="shift-requests-cell-7-slot:302"] button').trigger('click')
    await flushPromises()
    expect(document.querySelector('[data-testid="shift-admin-request-last-admin-input"]')).not.toBeNull()
    ;(document.querySelector('[data-testid="shift-admin-request-save"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(updateRequest).toHaveBeenCalledWith(2, { preference: 'ABSOLUTE_REST', note: undefined })
    expect(submitAdminInput).not.toHaveBeenCalled()

    await w.find('[data-testid="shift-requests-cell-7-slot:302"] button').trigger('click')
    await flushPromises()
    ;(document.querySelector('[data-testid="shift-admin-request-delete"]') as HTMLButtonElement).click()
    await flushPromises()
    // モーダル on モーダルにせず、ダイアログ内のインライン確認に切り替える
    expect(confirmRequire).not.toHaveBeenCalled()
    expect(document.querySelectorAll('[role="dialog"]').length).toBe(1)
    expect(document.querySelector('[data-testid="shift-admin-request-delete-confirm"]')).not.toBeNull()
    expect(deleteRequest).not.toHaveBeenCalled()
    ;(document.querySelector('[data-testid="shift-admin-request-delete-accept"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(deleteRequest).toHaveBeenCalledWith(2)
    w.unmount()
  })

  it('削除確認で戻るを押すと削除せず通常の入力に戻る', async () => {
    const w = await mount()
    await w.find('[data-testid="shift-requests-cell-7-slot:302"] button').trigger('click')
    await flushPromises()
    ;(document.querySelector('[data-testid="shift-admin-request-delete"]') as HTMLButtonElement).click()
    await flushPromises()
    ;(document.querySelector('[data-testid="shift-admin-request-delete-back"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(deleteRequest).not.toHaveBeenCalled()
    expect(document.querySelector('[data-testid="shift-admin-request-delete-confirm"]')).toBeNull()
    expect(document.querySelector('[data-testid="shift-admin-request-save"]')).not.toBeNull()
    w.unmount()
  })

  it.each<ShiftScheduleStatus>(['DRAFT', 'PUBLISHED', 'ARCHIVED'])('%s ではセルを押せず、入力できない旨を出す', async (status) => {
    getSchedule.mockResolvedValue(schedule(status))
    const w = await mount()
    expect(w.find('[data-testid="shift-requests-cell-8-slot:301"] button').exists()).toBe(false)
    expect(w.find('[data-testid="shift-requests-edit-unavailable"]').exists()).toBe(true)
  })

  it.each<ShiftScheduleStatus>(['COLLECTING', 'ADJUSTING'])('%s では入力できる', async (status) => {
    getSchedule.mockResolvedValue(schedule(status))
    const w = await mount()
    expect(w.find('[data-testid="shift-requests-cell-8-slot:301"] button').exists()).toBe(true)
    expect(w.find('[data-testid="shift-requests-edit-hint"]').exists()).toBe(true)
  })

  it('閲覧だけの権限（MANAGE_SHIFTS 無し）ではセルを押せず、案内も出さない', async () => {
    canManage = false
    const w = await mount()
    expect(w.find('[data-testid="shift-requests-cell-8-slot:301"] button').exists()).toBe(false)
    expect(w.find('[data-testid="shift-requests-edit-hint"]').exists()).toBe(false)
    expect(w.find('[data-testid="shift-requests-edit-unavailable"]').exists()).toBe(false)
  })
})
