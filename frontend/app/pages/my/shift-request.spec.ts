import { reactive } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ShiftRequestPage from './shift-request.vue'

const mocks = vi.hoisted(() => ({
  listSchedules: vi.fn(),
  fetchMyTeamsWithResult: vi.fn(),
  listSlots: vi.fn(),
  showError: vi.fn(),
}))
// query はクエリだけが変わる遷移を再現するため、リアクティブなオブジェクトを差し替えて使う
const teamState = vi.hoisted(() => ({
  myTeams: [] as Array<{ id: number, name: string, iconUrl: string | null, nickname1: string | null, role?: string }>,
  route: { query: {} as Record<string, string>, params: {} },
}))
mockNuxtImport('useRoute', () => () => teamState.route)
mockNuxtImport('useShiftApi', () => () => ({ listSchedules: mocks.listSchedules }))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots: mocks.listSlots }))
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
mockNuxtImport('useNotification', () => () => ({ error: mocks.showError, success: vi.fn() }))

beforeEach(() => {
  vi.clearAllMocks()
  mocks.fetchMyTeamsWithResult.mockResolvedValue({ ok: true })
  teamState.myTeams = [{ id: 1, name: 'チームA', iconUrl: null, nickname1: null, role: 'MEMBER' }]
  teamState.route = reactive({ query: {} as Record<string, string>, params: {} })
  mocks.listSchedules.mockResolvedValue([])
  mocks.listSlots.mockResolvedValue([])
})

const collectingSchedule = {
  id: 5, teamId: 1,
  content: { title: '12月シフト', periodType: null, note: null },
  period: { startDate: '2026-12-01', endDate: '2026-12-31', requestDeadline: '2099-11-25T14:59:59Z' },
  status: { status: 'COLLECTING', publishedAt: null, publishedBy: null },
  audit: { createdBy: 1, createdAt: '2026-11-01T00:00:00Z', updatedAt: '2026-11-01T00:00:00Z' },
}
function httpError(status: number): Error & { statusCode: number } {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status })
}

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
    teamState.route.query = { teamId: '2', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.listSchedules).not.toHaveBeenCalled()
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('メンバーのチーム')
  })

  it('「見つかりません」の状態から、同じページでクエリだけ変えると通常の画面に戻る', async () => {
    teamState.myTeams = [memberTeam, { ...memberTeam, id: 4, name: 'もう一つのチーム' }, supporterTeam]
    teamState.route.query = { teamId: '2', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)

    teamState.route.query = {}
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('メンバーのチーム')
  })

  it('「見つかりません」の状態から、開ける対象へクエリを変えるとその対象が開く', async () => {
    teamState.myTeams = [memberTeam, { ...memberTeam, id: 4, name: 'もう一つのチーム' }, supporterTeam]
    mocks.listSchedules.mockResolvedValue([collectingSchedule])
    teamState.route.query = { teamId: '2', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)

    teamState.route.query = { teamId: '1', scheduleId: '5' }
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.listSlots).toHaveBeenCalledWith(5)
    expect(wrapper.text()).toContain('12月シフト')
  })

  it('URL 直打ちで所属していないチームを指定しても同じ「見つかりません」になる', async () => {
    teamState.route.query = { teamId: '999', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
  })
})

describe('シフト希望提出ページ: シフト表選択', () => {
  it('選択前と選択後で同じ暦日を表示し、締切はプロフィールTZで表示する', async () => {
    mocks.listSchedules.mockResolvedValue([{
      ...collectingSchedule,
      period: { startDate: '2026-09-30', endDate: '2026-10-02', requestDeadline: '2099-11-25T19:00:00Z' },
    }])
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      expect(wrapper.text()).toContain('09/30/2026 〜 10/02/2026')
      expect(wrapper.text()).toContain('11/26/2099')
      await wrapper.find('.cursor-pointer').trigger('click')
      await flushPromises()
      expect(wrapper.text()).toContain('09/30/2026 〜 10/02/2026')
    } finally {
      wrapper.unmount()
    }
  })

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

describe('シフト希望提出ページ: URL 指定の対象を開く（CMP-261125-2114）', () => {
  const second = { id: 4, name: 'もう一つのチーム', iconUrl: null, nickname1: null, role: 'MEMBER' }

  it('チームが 1 つで URL に有効な teamId と scheduleId があるとき、自動選択を飛ばして対象を開く（一覧取得は 1 回）', async () => {
    mocks.listSchedules.mockResolvedValue([collectingSchedule])
    teamState.route.query = { teamId: '1', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(mocks.listSchedules).toHaveBeenCalledTimes(1)
    expect(mocks.listSlots).toHaveBeenCalledWith(5)
    expect(wrapper.text()).toContain('12月シフト')
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('チーム一覧の読み込みに失敗して再試行すると、成功後に URL 指定の対象が開く', async () => {
    mocks.fetchMyTeamsWithResult.mockResolvedValueOnce({ ok: false })
    mocks.listSchedules.mockResolvedValue([collectingSchedule])
    teamState.route.query = { teamId: '1', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
    expect(mocks.listSchedules).not.toHaveBeenCalled()

    await wrapper.find('[role="alert"] button').trigger('click')
    await flushPromises()
    expect(mocks.listSchedules).toHaveBeenCalledTimes(1)
    expect(mocks.listSlots).toHaveBeenCalledWith(5)
    expect(wrapper.text()).toContain('12月シフト')
  })

  it.each([403, 404])('URL 指定の対象のシフト表一覧取得が %i なら、トーストを出さず「見つかりません」に畳む', async (status) => {
    teamState.myTeams = [{ ...second, id: 1, name: 'チームA' }, second]
    mocks.listSchedules.mockRejectedValue(httpError(status))
    teamState.route.query = { teamId: '1', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(mocks.listSlots).not.toHaveBeenCalled()
  })

  it('URL 指定の対象のスロット取得が 403 でも、トーストを出さず「見つかりません」に畳む', async () => {
    mocks.listSchedules.mockResolvedValue([collectingSchedule])
    mocks.listSlots.mockRejectedValue(httpError(403))
    teamState.route.query = { teamId: '1', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('URL 指定でも 5xx は従来どおりエラー表示（トースト）で、「見つかりません」にはしない', async () => {
    teamState.myTeams = [{ ...second, id: 1, name: 'チームA' }, second]
    mocks.listSchedules.mockRejectedValue(httpError(500))
    teamState.route.query = { teamId: '1', scheduleId: '5' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.showError).toHaveBeenCalledTimes(1)
  })

  it('一覧から普通に選んだチームの取得が 403 のときは、従来どおりエラー表示（トースト）', async () => {
    teamState.myTeams = [{ ...second, id: 1, name: 'チームA' }, second]
    mocks.listSchedules.mockRejectedValue(httpError(403))
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    await wrapper.find('.cursor-pointer').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.showError).toHaveBeenCalledTimes(1)
  })

  it('scheduleId が受付中のシフト表に無いときは、シフト表選択に留めてトーストを出す（現状の挙動）', async () => {
    teamState.myTeams = [{ ...second, id: 1, name: 'チームA' }, second]
    mocks.listSchedules.mockResolvedValue([collectingSchedule])
    teamState.route.query = { teamId: '1', scheduleId: '99' }
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.listSlots).not.toHaveBeenCalled()
    expect(mocks.showError).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('12月シフト')
  })
})
