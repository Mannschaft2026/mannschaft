import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ShiftRequestPage from './shift-request.vue'

const mocks = vi.hoisted(() => ({
  listSchedules: vi.fn(),
  fetchMyTeamsWithResult: vi.fn(),
}))
const teamState = vi.hoisted(() => ({
  myTeams: [] as Array<{ id: number, name: string, iconUrl: string | null, nickname1: string | null, role?: string }>,
  query: {} as Record<string, string>,
}))
mockNuxtImport('useRoute', () => () => ({ query: teamState.query, params: {} }))
mockNuxtImport('useShiftApi', () => () => ({ listSchedules: mocks.listSchedules }))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useShiftRequestApi', () => () => ({
  listMyRequests: vi.fn().mockResolvedValue([]),
  submitRequest: vi.fn(),
  updateRequest: vi.fn(),
}))
mockNuxtImport('useShiftAvailabilityDefaultApi', () => () => ({
  getAvailabilityDefaults: vi.fn().mockResolvedValue([]),
}))
mockNuxtImport('useTeamStore', () => () => ({
  get myTeams() { return teamState.myTeams },
  fetchMyTeamsWithResult: mocks.fetchMyTeamsWithResult,
}))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))

beforeEach(() => {
  vi.clearAllMocks()
  mocks.fetchMyTeamsWithResult.mockResolvedValue({ ok: true })
  teamState.myTeams = [{ id: 1, name: 'チームA', iconUrl: null, nickname1: null, role: 'MEMBER' }]
  teamState.query = {}
  mocks.listSchedules.mockResolvedValue([])
})

describe('シフト希望提出ページ: 提出できないチームを出さない（CMP-261125-2114）', () => {
  const memberTeam = { id: 1, name: 'メンバーのチーム', iconUrl: null, nickname1: null, role: 'MEMBER' }
  const supporterTeam = { id: 2, name: 'サポーターのチーム', iconUrl: null, nickname1: null, role: 'SUPPORTER' }
  const guestTeam = { id: 3, name: 'ゲストのチーム', iconUrl: null, nickname1: null, role: 'GUEST' }

  it('サポーター・ゲストのチームは選択肢に出ず、MEMBER のチームは出る', async () => {
    teamState.myTeams = [memberTeam, supporterTeam, guestTeam]
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    // MEMBER が1つだけなので自動選択されるが、選択前の一覧には出ていないことを確かめるため listSchedules の対象で見る
    expect(mocks.listSchedules).toHaveBeenCalledTimes(1)
    expect(mocks.listSchedules).toHaveBeenCalledWith('1')
    expect(wrapper.text()).not.toContain('サポーターのチーム')
    expect(wrapper.text()).not.toContain('ゲストのチーム')
  })

  it('MEMBER のチームが複数あれば一覧に出し、サポーターのチームは出さない', async () => {
    teamState.myTeams = [memberTeam, { ...memberTeam, id: 4, name: 'もう一つのチーム' }, supporterTeam]
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.text()).toContain('メンバーのチーム')
    expect(wrapper.text()).toContain('もう一つのチーム')
    expect(wrapper.text()).not.toContain('サポーターのチーム')
    expect(mocks.listSchedules).not.toHaveBeenCalled()
  })

  it('URL 直打ちで提出できないチームを指定したら、トーストではなく「見つかりません」を出し API も呼ばない', async () => {
    teamState.myTeams = [memberTeam, { ...memberTeam, id: 4, name: 'もう一つのチーム' }, supporterTeam]
    teamState.query = { teamId: '2', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.listSchedules).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('メンバーのチーム')
  })

  it('URL 直打ちで所属していないチームを指定しても同じ「見つかりません」になる', async () => {
    teamState.query = { teamId: '999', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
  })
})

describe('シフト希望提出ページ: シフト表選択', () => {
  it('締切・期間を ISO 文字列のまま（T / Z 付き）で表示しない', async () => {
    mocks.listSchedules.mockResolvedValue([{
      id: 5, teamId: 1,
      content: { title: '12月シフト', periodType: null, note: null },
      period: { startDate: '2026-12-01', endDate: '2026-12-31', requestDeadline: '2099-11-25T14:59:59Z' },
      status: { status: 'COLLECTING', publishedAt: null, publishedBy: null },
      audit: { createdBy: 1, createdAt: '2026-11-01T00:00:00Z', updatedAt: '2026-11-01T00:00:00Z' },
    }])
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('12月シフト')
    expect(text).toMatch(/2099/)
    expect(text).not.toMatch(/\d{4}-\d{2}-\d{2}T/)
    expect(text).not.toMatch(/\d{2}Z/)
    expect(text).not.toContain('2026-12-01')
  })

  it('カード選択後の期間表示も ISO のハイフン表記にしない', async () => {
    mocks.listSchedules.mockResolvedValue([{
      id: 5, teamId: 1,
      content: { title: '12月シフト', periodType: null, note: null },
      period: { startDate: '2026-12-01', endDate: '2026-12-31', requestDeadline: '2099-11-25T14:59:59Z' },
      status: { status: 'COLLECTING', publishedAt: null, publishedBy: null },
      audit: { createdBy: 1, createdAt: '2026-11-01T00:00:00Z', updatedAt: '2026-11-01T00:00:00Z' },
    }])
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    await wrapper.find('.cursor-pointer').trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('12月シフト')
    expect(text).not.toContain('2026-12-01')
    expect(text).not.toContain('2026-12-31')
  })
})
