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
  showSuccess: vi.fn(),
  listMyRequests: vi.fn(),
  submitRequest: vi.fn(),
  updateRequest: vi.fn(),
  getAvailabilityDefaults: vi.fn(),
}))
// query はクエリだけが変わる遷移を再現するため、リアクティブなオブジェクトを差し替えて使う
const teamState = vi.hoisted(() => ({
  myTeams: [] as Array<{ id: number, name: string, iconUrl: string | null, nickname1: string | null, role?: string }>,
  route: { query: {} as Record<string, string>, params: {}, matched: [] },
  // 実ストアと同じく変更を検知できるよう、beforeEach でリアクティブなオブジェクトを差し込む
  auth: { user: { id: 1 } as { id: number } | null },
}))
/**
 * ブラウザ履歴の代役。push で進む履歴を分岐させ、replace は現在の項目を差し替え、
 * back / forward は位置だけを動かす（実ブラウザの履歴と同じ振る舞い）。
 */
const history = vi.hoisted(() => ({
  entries: [] as Array<Record<string, string>>,
  index: 0,
  push: vi.fn(),
  replace: vi.fn(),
  back() {
    if (this.index === 0) return
    this.index -= 1
    teamState.route.query = this.entries[this.index]!
  },
  forward() {
    if (this.index >= this.entries.length - 1) return
    this.index += 1
    teamState.route.query = this.entries[this.index]!
  },
}))
function toQuery(location: unknown): Record<string, string> {
  const query = (location as { query?: Record<string, unknown> })?.query ?? {}
  const result: Record<string, string> = {}
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined && value !== null) result[key] = String(value)
  }
  return result
}
mockNuxtImport('useRoute', () => () => teamState.route)
// 段階の移動は useShiftRequestWizardNavigation 経由（実ブラウザでは vue-router の履歴）。ここでは履歴の代役に差し替える
mockNuxtImport('useShiftRequestWizardNavigation', () => () => ({
  push: async (query: Record<string, unknown>) => {
    const next = toQuery({ query })
    history.push(next)
    history.entries = [...history.entries.slice(0, history.index + 1), next]
    history.index = history.entries.length - 1
    teamState.route.query = next
  },
  replace: async (query: Record<string, unknown>) => {
    const next = toQuery({ query })
    history.replace(next)
    history.entries[history.index] = next
    teamState.route.query = next
  },
}))
// 本ページが見るのは user だけ。Nuxt のプラグインが呼ぶ他のメソッド（loadFromStorage 等）は何もしない関数で埋める
mockNuxtImport('useAuthStore', () => () => new Proxy({} as Record<string | symbol, unknown>, {
  get(_target, key) {
    if (key === 'user') return teamState.auth.user
    if (key === 'isAuthenticated') return teamState.auth.user !== null
    if (typeof key === 'symbol' || key === 'then') return undefined
    return () => {}
  },
}))
mockNuxtImport('useShiftApi', () => () => ({ listSchedules: mocks.listSchedules }))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots: mocks.listSlots }))
mockNuxtImport('useShiftRequestApi', () => () => ({
  listMyRequests: mocks.listMyRequests,
  submitRequest: mocks.submitRequest,
  updateRequest: mocks.updateRequest,
}))
mockNuxtImport('useShiftAvailabilityDefaultApi', () => () => ({
  getAvailabilityDefaults: mocks.getAvailabilityDefaults,
}))
mockNuxtImport('useTeamStore', () => () => ({
  get myTeams() { return teamState.myTeams },
  fetchMyTeamsWithResult: mocks.fetchMyTeamsWithResult,
}))
mockNuxtImport('useNotification', () => () => ({ error: mocks.showError, success: mocks.showSuccess }))

beforeEach(() => {
  vi.clearAllMocks()
  mocks.fetchMyTeamsWithResult.mockResolvedValue({ ok: true })
  teamState.myTeams = [{ id: 1, name: 'チームA', iconUrl: null, nickname1: null, role: 'MEMBER' }]
  teamState.route = reactive({ query: {} as Record<string, string>, params: {}, matched: [] })
  teamState.auth = reactive({ user: { id: 1 } as { id: number } | null })
  history.entries = [{}]
  history.index = 0
  mocks.listSchedules.mockResolvedValue([])
  mocks.listSlots.mockResolvedValue([])
  mocks.listMyRequests.mockResolvedValue([])
  mocks.getAvailabilityDefaults.mockResolvedValue([])
})

/** URL の初期状態を設定する（通知リンク等からの直接遷移の再現）。履歴はこの1項目から始まる */
function openWithQuery(query: Record<string, string>) {
  teamState.route.query = query
  history.entries = [query]
  history.index = 0
}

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
    expect(mocks.listSchedules).toHaveBeenCalledWith(1)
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
    openWithQuery({ teamId: '2', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.listSchedules).not.toHaveBeenCalled()
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('メンバーのチーム')
  })

  it('「見つかりません」の状態から、同じページでクエリだけ変えると通常の画面に戻る', async () => {
    teamState.myTeams = [memberTeam, { ...memberTeam, id: 4, name: 'もう一つのチーム' }, supporterTeam]
    openWithQuery({ teamId: '2', scheduleId: '5' })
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
    openWithQuery({ teamId: '2', scheduleId: '5' })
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
    openWithQuery({ teamId: '999', scheduleId: '5' })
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
    openWithQuery({ teamId: '1', scheduleId: '5' })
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
    openWithQuery({ teamId: '1', scheduleId: '5' })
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
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(mocks.listSlots).not.toHaveBeenCalled()
  })

  it('URL 指定の対象のスロット取得が 403 でも、トーストを出さず「見つかりません」に畳む', async () => {
    mocks.listSchedules.mockResolvedValue([collectingSchedule])
    mocks.listSlots.mockRejectedValue(httpError(403))
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('URL 指定でも 5xx は従来どおりエラー表示（トースト）で、「見つかりません」にはしない', async () => {
    teamState.myTeams = [{ ...second, id: 1, name: 'チームA' }, second]
    mocks.listSchedules.mockRejectedValue(httpError(500))
    openWithQuery({ teamId: '1', scheduleId: '5' })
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
    openWithQuery({ teamId: '1', scheduleId: '99' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.listSlots).not.toHaveBeenCalled()
    expect(mocks.showError).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('12月シフト')
  })
})

describe('シフト希望提出ページ: 段階を履歴に積み、入力を保持する（CMP-260905-1631）', () => {
  const teamA = { id: 1, name: 'チームA', iconUrl: null, nickname1: null, role: 'MEMBER' }
  const teamB = { id: 4, name: 'チームB', iconUrl: null, nickname1: null, role: 'MEMBER' }
  const scheduleB = { ...collectingSchedule, id: 6, content: { ...collectingSchedule.content, title: '1月シフト' } }
  /** 同じ日に枠が2つある（CMP-260909-1143 の形） */
  const slotsOf5 = [
    { id: 51, time: { slotDate: '2026-12-07', startTime: '09:00:00', endTime: '12:00:00' }, position: { positionId: null, positionName: null } },
    { id: 52, time: { slotDate: '2026-12-07', startTime: '13:00:00', endTime: '17:00:00' }, position: { positionId: null, positionName: null } },
  ]
  const slotsOf6 = [
    { id: 61, time: { slotDate: '2027-01-04', startTime: '09:00:00', endTime: '12:00:00' }, position: { positionId: null, positionName: null } },
  ]

  beforeEach(() => {
    teamState.myTeams = [teamA, teamB]
    mocks.listSchedules.mockResolvedValue([collectingSchedule, scheduleB])
    mocks.listSlots.mockImplementation(async (id: number) => (id === 5 ? slotsOf5 : slotsOf6))
    mocks.submitRequest.mockImplementation(async (payload: { scheduleId: number, slotId: number, preference: string, note?: string }) => ({
      id: 900 + payload.slotId, scheduleId: payload.scheduleId, slotId: payload.slotId, preference: payload.preference, note: payload.note ?? null,
    }))
  })

  type Wrapper = Awaited<ReturnType<typeof mountSuspended>>
  const step = (wrapper: Wrapper) => wrapper.find('[data-testid="shift-request-step"]').attributes('data-step')
  const radios = (wrapper: Wrapper) => wrapper.findAllComponents({ name: 'ShiftPreferenceRadioCard' })
  async function clickCard(wrapper: Wrapper, text: string) {
    const card = wrapper.findAll('.cursor-pointer').find((c: { text(): string }) => c.text().includes(text))
    expect(card, `カード「${text}」`).toBeTruthy()
    await card!.trigger('click')
    await flushPromises()
  }
  async function choose(wrapper: Wrapper, index: number, pref: string) {
    radios(wrapper)[index]!.vm.$emit('update:modelValue', pref)
    await flushPromises()
  }
  async function goPreview(wrapper: Wrapper) {
    await wrapper.find('[data-testid="shift-request-to-preview"]').trigger('click')
    await flushPromises()
  }
  async function browserBack() {
    history.back()
    await flushPromises()
  }
  async function browserForward() {
    history.forward()
    await flushPromises()
  }
  async function submitFromPreview(wrapper: Wrapper) {
    await wrapper.find('[data-testid="shift-request-submit"]').trigger('click')
    await flushPromises()
    const confirmButton = document.body.querySelector<HTMLButtonElement>('[data-testid="shift-request-confirm-submit"]')
    expect(confirmButton, '送信前確認の送信ボタン').toBeTruthy()
    confirmButton!.click()
    await flushPromises()
  }
  function unloadPrevented(): boolean {
    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    return event.defaultPrevented
  }

  it('AC1 4段階を進むと履歴に1段ずつ積まれ、戻る・進むで1段ずつ移動できる', async () => {
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      expect(step(wrapper)).toBe('team-select')
      await clickCard(wrapper, 'チームA')
      expect(step(wrapper)).toBe('schedule-select')
      await clickCard(wrapper, '12月シフト')
      expect(step(wrapper)).toBe('slot-fill')
      await goPreview(wrapper)
      expect(step(wrapper)).toBe('preview')
      expect(history.entries).toHaveLength(4)

      await browserBack()
      expect(step(wrapper)).toBe('slot-fill')
      await browserBack()
      expect(step(wrapper)).toBe('schedule-select')
      await browserBack()
      expect(step(wrapper)).toBe('team-select')
      await browserForward()
      expect(step(wrapper)).toBe('schedule-select')
      await browserForward()
      expect(step(wrapper)).toBe('slot-fill')
    } finally {
      wrapper.unmount()
    }
  })

  it('AC1 同じシフト表に戻ると、未送信の希望・メモ・明示選択した入力済み表示が（同じ日の2枠それぞれ）復元される', async () => {
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      // 枠2（同じ日の午後）だけ、初期値と同じ値を明示選択する（入力済み扱いになる）
      await choose(wrapper, 1, 'STRONG_REST')
      await wrapper.findAll('[data-testid="shift-request-note-toggle"]')[0]!.trigger('click')
      await flushPromises()
      await wrapper.find('input').setValue('午前だけ')
      await flushPromises()

      await browserBack()
      expect(step(wrapper)).toBe('schedule-select')
      await clickCard(wrapper, '12月シフト')
      expect(radios(wrapper)[0]!.props('modelValue')).toBe('STRONG_REST')
      expect(radios(wrapper)[1]!.props('modelValue')).toBe('STRONG_REST')
      expect((wrapper.find('input').element as HTMLInputElement).value).toBe('午前だけ')
      expect(wrapper.find('[data-testid="shift-request-unsaved-notice"]').exists()).toBe(true)
      // 送信前確認で、その日が「入力済み」に数えられている
      await goPreview(wrapper)
      await wrapper.find('[data-testid="shift-request-submit"]').trigger('click')
      await flushPromises()
      expect(document.body.querySelector('[data-testid="shift-request-filled-count"]')?.textContent).toMatch(/1/)
    } finally {
      wrapper.unmount()
    }
  })

  it('AC1 所属チームが1件の自動選択は履歴を置き換え、戻る操作で自動選択が繰り返されない', async () => {
    teamState.myTeams = [teamA]
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      expect(step(wrapper)).toBe('schedule-select')
      expect(history.entries).toHaveLength(1)
      expect(history.push).not.toHaveBeenCalled()
      await clickCard(wrapper, '12月シフト')
      await browserBack()
      expect(step(wrapper)).toBe('schedule-select')
      expect(mocks.listSchedules).toHaveBeenCalledTimes(1)
    } finally {
      wrapper.unmount()
    }
  })

  it('AC1 戻った先で別のシフト表を選ぶと進む履歴が分岐する', async () => {
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      await browserBack()
      await clickCard(wrapper, '1月シフト')
      expect(history.entries).toHaveLength(3)
      expect(history.entries[2]).toMatchObject({ scheduleId: '6' })
      await browserForward()
      expect(teamState.route.query).toMatchObject({ scheduleId: '6' })
    } finally {
      wrapper.unmount()
    }
  })

  it('AC1 通知から開いたときは訪れていない前段を履歴に足さない', async () => {
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      expect(step(wrapper)).toBe('slot-fill')
      expect(history.entries).toHaveLength(1)
      expect(history.push).not.toHaveBeenCalled()
      expect(history.replace).not.toHaveBeenCalled()
    } finally {
      wrapper.unmount()
    }
  })

  it('AC1 画面内の戻るボタンは1つで、ブラウザの戻ると同じ移動をする', async () => {
    // 画面上部の戻る（PageHeader）は router.back()。ここではブラウザの戻ると同じ代役へつなぐ
    const backSpy = vi.spyOn(useNuxtApp().$router, 'back').mockImplementation(() => history.back())
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      await goPreview(wrapper)
      for (const expected of ['slot-fill', 'schedule-select', 'team-select']) {
        const backButtons = wrapper.findAll('button').filter(b => b.find('.pi-arrow-left').exists())
        expect(backButtons, '戻るボタンは1つ').toHaveLength(1)
        await backButtons[0]!.trigger('click')
        await flushPromises()
        expect(step(wrapper)).toBe(expected)
      }
      expect(backSpy).toHaveBeenCalledTimes(3)
    } finally {
      wrapper.unmount()
      backSpy.mockRestore()
    }
  })

  it('AC2 未変更の初期値・提出済み希望を表示しただけでは未送信表示も離脱警告も出ない', async () => {
    mocks.listMyRequests.mockResolvedValue([{ id: 701, scheduleId: 5, slotId: 51, preference: 'PREFERRED', note: 'x' }])
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      await goPreview(wrapper)
      expect(wrapper.find('[data-testid="shift-request-unsaved-notice"]').exists()).toBe(false)
      expect(unloadPrevented()).toBe(false)
    } finally {
      wrapper.unmount()
    }
  })

  it('AC2 変更後は未送信を表示し、前段に戻っても残る入力は離脱警告の対象。送信成功で解除し、戻っても未送信が復活しない', async () => {
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      await choose(wrapper, 0, 'PREFERRED')
      expect(wrapper.find('[data-testid="shift-request-unsaved-notice"]').exists()).toBe(true)
      expect(unloadPrevented()).toBe(true)

      await browserBack()
      expect(step(wrapper)).toBe('schedule-select')
      expect(unloadPrevented()).toBe(true)
      expect(wrapper.find('[data-testid="shift-request-unsaved-badge"]').exists()).toBe(true)
      await browserForward()

      await goPreview(wrapper)
      mocks.listMyRequests.mockResolvedValue([
        { id: 951, scheduleId: 5, slotId: 51, preference: 'PREFERRED', note: null },
        { id: 952, scheduleId: 5, slotId: 52, preference: 'STRONG_REST', note: null },
      ])
      await submitFromPreview(wrapper)
      expect(mocks.showSuccess).toHaveBeenCalledTimes(1)
      expect(unloadPrevented()).toBe(false)

      // 履歴を戻ると提出済みの内容が初期値として出て、未送信にはならない
      await browserBack()
      expect(step(wrapper)).toBe('slot-fill')
      expect(wrapper.find('[data-testid="shift-request-unsaved-notice"]').exists()).toBe(false)
      expect(radios(wrapper)[0]!.props('modelValue')).toBe('PREFERRED')
      expect(unloadPrevented()).toBe(false)
    } finally {
      wrapper.unmount()
    }
  })

  it('AC3 別のシフト表・別のチームでは他の対象の入力を表示しない', async () => {
    mocks.listSchedules.mockImplementation(async (teamId: number) => (teamId === 1 ? [collectingSchedule] : [scheduleB]))
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      await choose(wrapper, 0, 'PREFERRED')
      await browserBack()
      await browserBack()
      await clickCard(wrapper, 'チームB')
      await clickCard(wrapper, '1月シフト')
      expect(radios(wrapper)).toHaveLength(1)
      expect(radios(wrapper)[0]!.props('modelValue')).toBe('STRONG_REST')
    } finally {
      wrapper.unmount()
    }
  })

  it('AC3 アカウントが切り替わると前の利用者の入力を表示しない', async () => {
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await choose(wrapper, 0, 'PREFERRED')
      teamState.auth.user = { id: 2 }
      await flushPromises()
      expect(radios(wrapper)[0]!.props('modelValue')).toBe('STRONG_REST')
      expect(unloadPrevented()).toBe(false)
    } finally {
      wrapper.unmount()
    }
  })

  it.each([
    [{ step: 'unknown', teamId: '1', scheduleId: '5' }],
    [{ step: 'preview', teamId: '1' }],
  ])('AC3 不明な段階・ID の欠落では確認・送信へ進めない: %o', async (query) => {
    openWithQuery(query)
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      expect(step(wrapper)).not.toBe('preview')
      expect(wrapper.find('[data-testid="shift-request-submit"]').exists()).toBe(false)
      expect(mocks.listSlots).not.toHaveBeenCalled()
    } finally {
      wrapper.unmount()
    }
  })

  it('AC3 枠が0件のシフト表は確認段階へ直接開いても確認・送信へ進めない', async () => {
    mocks.listSlots.mockResolvedValue([])
    openWithQuery({ step: 'preview', teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      expect(step(wrapper)).toBe('slot-fill')
      expect(wrapper.find('[data-testid="shift-request-submit"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="shift-request-to-preview"]').attributes('disabled')).toBeDefined()
    } finally {
      wrapper.unmount()
    }
  })

  it('AC3 入力途中に締切を迎えたら、締切ちょうどから送信しない', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-01T00:00:00Z'))
    const deadline = '2026-12-01T00:10:00Z'
    mocks.listSchedules.mockResolvedValue([{ ...collectingSchedule, period: { ...collectingSchedule.period, requestDeadline: deadline } }])
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await choose(wrapper, 0, 'PREFERRED')
      await goPreview(wrapper)
      vi.setSystemTime(new Date(deadline))
      await submitFromPreview(wrapper)
      expect(mocks.submitRequest).not.toHaveBeenCalled()
      expect(mocks.updateRequest).not.toHaveBeenCalled()
      expect(mocks.showError).toHaveBeenCalled()
      expect(unloadPrevented()).toBe(true)
    } finally {
      wrapper.unmount()
      vi.useRealTimers()
    }
  })

  it('AC4 枠の読み込みに失敗したら失敗を明示し、再試行で開ける', async () => {
    mocks.listSlots.mockRejectedValueOnce(httpError(500))
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      expect(wrapper.find('[data-testid="shift-request-load-error"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="shift-request-to-preview"]').exists()).toBe(false)
      await wrapper.find('[data-testid="shift-request-load-error"] button').trigger('click')
      await flushPromises()
      expect(radios(wrapper)).toHaveLength(2)
    } finally {
      wrapper.unmount()
    }
  })

  it('AC4 遅れて届いた前の対象の応答で、新しい対象の画面・入力を置き換えない', async () => {
    let resolveSlow: (v: unknown) => void = () => {}
    mocks.listSlots.mockImplementation((id: number) => (id === 5
      ? new Promise(resolve => { resolveSlow = resolve })
      : Promise.resolve(slotsOf6)))
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      await browserBack()
      await clickCard(wrapper, '1月シフト')
      expect(radios(wrapper)).toHaveLength(1)
      resolveSlow(slotsOf5)
      await flushPromises()
      expect(teamState.route.query).toMatchObject({ scheduleId: '6' })
      expect(radios(wrapper)).toHaveLength(1)
      expect(wrapper.text()).toContain('1月シフト')
    } finally {
      wrapper.unmount()
    }
  })

  it('AC4 一部の枠の送信が失敗したら入力を保持し、再試行では未完了分だけ送る', async () => {
    mocks.submitRequest.mockImplementation(async (payload: { slotId: number, preference: string }) => {
      if (payload.slotId === 52) throw httpError(500)
      return { id: 951, scheduleId: 5, slotId: 51, preference: payload.preference, note: null }
    })
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await choose(wrapper, 0, 'PREFERRED')
      await choose(wrapper, 1, 'AVAILABLE')
      await goPreview(wrapper)
      mocks.listMyRequests.mockResolvedValue([{ id: 951, scheduleId: 5, slotId: 51, preference: 'PREFERRED', note: null }])
      await submitFromPreview(wrapper)
      expect(mocks.submitRequest).toHaveBeenCalledTimes(2)
      expect(mocks.showSuccess).not.toHaveBeenCalled()
      expect(mocks.showError).toHaveBeenCalledTimes(1)
      expect(step(wrapper)).toBe('preview')
      expect(unloadPrevented()).toBe(true)

      mocks.submitRequest.mockClear()
      mocks.submitRequest.mockResolvedValue({ id: 952, scheduleId: 5, slotId: 52, preference: 'AVAILABLE', note: null })
      await submitFromPreview(wrapper)
      expect(mocks.submitRequest).toHaveBeenCalledTimes(1)
      expect(mocks.submitRequest.mock.calls[0]![0]).toMatchObject({ slotId: 52, preference: 'AVAILABLE' })
      expect(mocks.updateRequest).not.toHaveBeenCalled()
      expect(mocks.showSuccess).toHaveBeenCalledTimes(1)
    } finally {
      wrapper.unmount()
    }
  })

  it.each([false, true])('CMP-261120-1051 再試行で別端末の更新を保ち、失敗枠と送信中の再編集だけ送る（再編集=%s）', async (editDuringSubmit) => {
    const saved = { id: 951, scheduleId: 5, slotId: 51, preference: 'PREFERRED', note: '旧' }
    const latest = { ...saved, preference: 'WEAK_REST', note: '別端末' }
    mocks.listMyRequests.mockResolvedValue([saved])
    let fail = () => {}
    mocks.submitRequest.mockImplementationOnce(() => new Promise((_, reject) => {
      fail = () => reject(httpError(500))
    }))
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await choose(wrapper, 1, 'AVAILABLE')
      await goPreview(wrapper)
      await submitFromPreview(wrapper)
      await browserBack()
      if (editDuringSubmit) await choose(wrapper, 0, 'ABSOLUTE_REST')
      mocks.listMyRequests.mockResolvedValue([latest])
      fail()
      await flushPromises()
      expect(mocks.showError).toHaveBeenCalledTimes(1)
      expect(radios(wrapper)[0]!.props('modelValue')).toBe(editDuringSubmit ? 'ABSOLUTE_REST' : 'WEAK_REST')
      expect(radios(wrapper)[1]!.props('modelValue')).toBe('AVAILABLE')

      if (editDuringSubmit) mocks.updateRequest.mockResolvedValueOnce({ ...latest, preference: 'ABSOLUTE_REST' })
      await goPreview(wrapper)
      await submitFromPreview(wrapper)
      expect(mocks.submitRequest).toHaveBeenCalledTimes(2)
      expect(mocks.submitRequest).toHaveBeenLastCalledWith(expect.objectContaining({ slotId: 52, preference: 'AVAILABLE' }))
      expect(mocks.updateRequest).toHaveBeenCalledTimes(editDuringSubmit ? 1 : 0)
      if (editDuringSubmit) {
        expect(mocks.updateRequest).toHaveBeenCalledWith(951, { preference: 'ABSOLUTE_REST', note: '別端末' })
      }
    } finally {
      wrapper.unmount()
    }
  })

  it.each(['希望', 'メモ'])('CMP-261120-1051 新規提出が別端末と重複したら、未編集枠は再送せず変更した%sだけを反映する', async (field) => {
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      if (field === '希望') {
        await choose(wrapper, 1, 'AVAILABLE')
      } else {
        await wrapper.findAll('[data-testid="shift-request-note-toggle"]')[1]!.trigger('click')
        await flushPromises()
        await wrapper.find('input').setValue('午後だけ')
      }
      await goPreview(wrapper)
      const latest = [
        { id: 951, scheduleId: 5, slotId: 51, preference: 'PREFERRED', note: '午前' },
        { id: 952, scheduleId: 5, slotId: 52, preference: 'WEAK_REST', note: '別端末' },
      ]
      mocks.listMyRequests.mockResolvedValue(latest)
      mocks.submitRequest.mockRejectedValueOnce(httpError(409)).mockRejectedValueOnce(httpError(409))
      await submitFromPreview(wrapper)
      expect(mocks.showError).toHaveBeenCalledTimes(1)
      expect(step(wrapper)).toBe('preview')

      const expected = field === '希望'
        ? { preference: 'AVAILABLE', note: '別端末' }
        : { preference: 'WEAK_REST', note: '午後だけ' }
      mocks.updateRequest.mockResolvedValueOnce({ ...latest[1], ...expected })
      await submitFromPreview(wrapper)
      expect(mocks.submitRequest).toHaveBeenCalledTimes(2)
      expect(mocks.updateRequest).toHaveBeenCalledTimes(1)
      expect(mocks.updateRequest).toHaveBeenCalledWith(952, expected)
    } finally {
      wrapper.unmount()
    }
  })

  it('送信待ちに戻って同じ下書きを編集したら成功後も編集を保持し、次回は既存希望を更新する', async () => {
    let finish: () => void = () => {}
    mocks.submitRequest.mockImplementation((payload: { scheduleId: number, slotId: number, preference: string }) => new Promise((resolve) => {
      finish = () => resolve({ id: 961, scheduleId: payload.scheduleId, slotId: payload.slotId, preference: payload.preference, note: null })
    }))
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '1月シフト')
      await choose(wrapper, 0, 'PREFERRED')
      await goPreview(wrapper)
      await submitFromPreview(wrapper)
      await browserBack()
      await choose(wrapper, 0, 'AVAILABLE')
      finish()
      await flushPromises()
      expect(step(wrapper)).toBe('slot-fill')
      expect(radios(wrapper)[0]!.props('modelValue')).toBe('AVAILABLE')
      expect(unloadPrevented()).toBe(true)
      await goPreview(wrapper)
      mocks.updateRequest.mockResolvedValue({ id: 961, scheduleId: 6, slotId: 61, preference: 'AVAILABLE', note: null })
      await submitFromPreview(wrapper)
      expect(mocks.updateRequest).toHaveBeenCalledWith(961, expect.objectContaining({ preference: 'AVAILABLE' }))
      expect(mocks.submitRequest).toHaveBeenCalledTimes(1)
    } finally {
      wrapper.unmount()
    }
  })

  it('利用者切替のチーム再取得待ちに旧利用者の枠応答を表示しない', async () => {
    let resolveSlots: (value: typeof slotsOf5) => void = () => {}
    let resolveTeams: (value: { ok: boolean }) => void = () => {}
    mocks.listSlots.mockImplementationOnce(() => new Promise(resolve => { resolveSlots = resolve }))
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      mocks.fetchMyTeamsWithResult.mockImplementationOnce(() => new Promise(resolve => { resolveTeams = resolve }))
      teamState.auth.user = { id: 2 }
      await flushPromises()
      resolveSlots(slotsOf5)
      await flushPromises()
      expect(radios(wrapper)).toHaveLength(0)
      resolveTeams({ ok: true })
      await flushPromises()
    } finally {
      wrapper.unmount()
    }
  })

  it('AC4 送信中に別のシフト表へ移っても、送信結果を元の対象にだけ反映する', async () => {
    let finish: () => void = () => {}
    mocks.submitRequest.mockImplementation((payload: { scheduleId: number, slotId: number, preference: string }) => new Promise((resolve) => {
      finish = () => resolve({ id: 900 + payload.slotId, scheduleId: payload.scheduleId, slotId: payload.slotId, preference: payload.preference, note: null })
    }))
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '1月シフト')
      await choose(wrapper, 0, 'PREFERRED')
      await goPreview(wrapper)
      await submitFromPreview(wrapper)
      // 送信の応答待ちの間に、別のシフト表へ移って入力する
      await browserBack()
      await browserBack()
      await clickCard(wrapper, '12月シフト')
      await choose(wrapper, 1, 'ABSOLUTE_REST')
      finish()
      await flushPromises()
      expect(teamState.route.query).toMatchObject({ scheduleId: '5' })
      expect(step(wrapper)).toBe('slot-fill')
      expect(radios(wrapper)[1]!.props('modelValue')).toBe('ABSOLUTE_REST')
      expect(wrapper.find('[data-testid="shift-request-unsaved-notice"]').exists()).toBe(true)
      expect(mocks.submitRequest).toHaveBeenCalledTimes(1)
      expect(mocks.submitRequest.mock.calls[0]![0]).toMatchObject({ scheduleId: 6, slotId: 61 })
    } finally {
      wrapper.unmount()
    }
  })

  it('AC5 希望入力と確認を往復しても API の書き込みや同じ一覧の再取得が増えず、入力で履歴が増えない', async () => {
    const wrapper = await mountSuspended(ShiftRequestPage)
    try {
      await flushPromises()
      await clickCard(wrapper, 'チームA')
      await clickCard(wrapper, '12月シフト')
      await choose(wrapper, 0, 'PREFERRED')
      await choose(wrapper, 1, 'AVAILABLE')
      expect(history.entries).toHaveLength(3)
      for (let i = 0; i < 3; i++) {
        await goPreview(wrapper)
        await browserBack()
      }
      expect(mocks.listSchedules).toHaveBeenCalledTimes(1)
      expect(mocks.listSlots).toHaveBeenCalledTimes(1)
      expect(mocks.listMyRequests).toHaveBeenCalledTimes(1)
      expect(mocks.getAvailabilityDefaults).toHaveBeenCalledTimes(1)
      expect(mocks.submitRequest).not.toHaveBeenCalled()
      expect(mocks.updateRequest).not.toHaveBeenCalled()
      expect(JSON.stringify(history.entries)).not.toContain('PREFERRED')
    } finally {
      wrapper.unmount()
    }
  })

  it('AC5 ページを離れたら離脱警告のリスナーを解除する', async () => {
    openWithQuery({ teamId: '1', scheduleId: '5' })
    const wrapper = await mountSuspended(ShiftRequestPage)
    await flushPromises()
    await choose(wrapper, 0, 'PREFERRED')
    expect(unloadPrevented()).toBe(true)
    wrapper.unmount()
    expect(unloadPrevented()).toBe(false)
  })
})
