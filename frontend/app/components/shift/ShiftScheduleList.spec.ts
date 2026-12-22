import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import ShiftScheduleList from './ShiftScheduleList.vue'
import ShiftScheduleCard from './ShiftScheduleCard.vue'
import type { ShiftScheduleResponse } from '~/types/shift'
import jaShift from '~/locales/ja/shift.json'

const mockListSchedules = vi.fn()
const mockRemindUnsubmitted = vi.fn()
const mockTransitionStatus = vi.fn()
const mockGetStatusImpact = vi.fn()
const mockListSlots = vi.fn()
const mockHandleApiError = vi.fn()
const mockNotifySuccess = vi.fn()
const mockNotifyInfo = vi.fn()
const mockNotifyError = vi.fn()
const mockNavigateTo = vi.hoisted(() => vi.fn())
let confirmAcceptCallback: (() => void | Promise<void>) | null = null

mockNuxtImport('useShiftApi', () => () => ({
  listSchedules: mockListSchedules,
  remindUnsubmitted: mockRemindUnsubmitted,
  transitionStatus: mockTransitionStatus,
  getStatusImpact: mockGetStatusImpact,
}))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots: mockListSlots }))
mockNuxtImport('useNotification', () => () => ({
  success: mockNotifySuccess,
  info: mockNotifyInfo,
  error: mockNotifyError,
}))
mockNuxtImport('useConfirm', () => () => ({
  require: (options: { accept: () => void | Promise<void> }) => {
    confirmAcceptCallback = options.accept
  },
}))
mockNuxtImport('navigateTo', () => mockNavigateTo)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mockHandleApiError }))

function schedule(status = 'COLLECTING'): ShiftScheduleResponse {
  return {
    id: 399,
    teamId: 12,
    content: { title: '10月第1週', periodType: 'WEEKLY', note: null },
    period: { startDate: '2026-10-01', endDate: '2026-10-07', requestDeadline: null },
    status: { status: status as ShiftScheduleResponse['status']['status'], publishedAt: null, publishedBy: null },
    audit: { createdBy: 1, createdAt: '', updatedAt: '' },
  }
}

async function mountList(canManage: boolean, schedules = [schedule()]) {
  mockListSchedules.mockResolvedValue(schedules)
  mockRemindUnsubmitted.mockResolvedValue({
    scheduleId: 399,
    remindedCount: 2,
    remindedUserIds: [23, 24],
  })
  const wrapper = await mountSuspended(ShiftScheduleList, {
    props: { teamId: 12, teamSlug: 'team-12', canManage, canManageBoard: canManage },
    // 文言を検査するため、Nuxtテスト環境のlazy locale初期状態へ依存せず
    // 正本の日本語辞書を実vue-i18nへ明示する（画面の分岐や文言はmockしない）。
    global: {
      plugins: [createI18n<[typeof jaShift], 'ja', false>({ legacy: false, locale: 'ja', fallbackLocale: false, messages: { ja: jaShift } })],
    },
  })
  await new Promise(resolve => setTimeout(resolve, 0))
  return wrapper
}

beforeEach(() => {
  mockListSchedules.mockReset()
  mockRemindUnsubmitted.mockReset()
  mockTransitionStatus.mockReset()
  mockGetStatusImpact.mockReset()
  mockListSlots.mockReset()
  mockHandleApiError.mockReset()
  mockNotifySuccess.mockReset()
  mockNotifyInfo.mockReset()
  mockNotifyError.mockReset()
  confirmAcceptCallback = null
})

async function mountListWith(
  props: { canManage: boolean; canManageBoard: boolean; canRequestChange: boolean },
  schedules = [schedule()],
) {
  mockListSchedules.mockResolvedValue(schedules)
  const wrapper = await mountSuspended(ShiftScheduleList, {
    props: { teamId: 12, teamSlug: 'team-12', ...props },
  })
  await new Promise(resolve => setTimeout(resolve, 0))
  return wrapper
}

describe('ShiftScheduleList 変更依頼ボタン（CMP-261010-1432 AC-J1 / J2 / J4）', () => {
  it('AC-J1: 変更依頼を出せる利用者は行の「変更依頼」ボタンから change-requests へ遷移する', async () => {
    const wrapper = await mountListWith({ canManage: false, canManageBoard: false, canRequestChange: true })
    const button = wrapper.find('[data-testid="shift-change-request-399"]')
    expect(button.exists()).toBe(true)
    await button.trigger('click')
    expect(mockNavigateTo).toHaveBeenCalledWith('/teams/team-12/shifts/399/change-requests')
  })

  it('AC-J1: 変更依頼を出せない利用者（SUPPORTER 等）には行の変更依頼ボタンを出さない', async () => {
    const wrapper = await mountListWith({ canManage: false, canManageBoard: false, canRequestChange: false })
    expect(wrapper.find('[data-testid="shift-change-request-399"]').exists()).toBe(false)
  })

  it('AC-J2: ボードへのボタンは canManageBoard のときだけ（一般メンバーには変更依頼だけ）', async () => {
    const member = await mountListWith({ canManage: false, canManageBoard: false, canRequestChange: true })
    expect(member.find('[data-testid="shift-board-399"]').exists()).toBe(false)
    expect(member.find('[data-testid="shift-change-request-399"]').exists()).toBe(true)
    member.unmount()

    const admin = await mountListWith({ canManage: true, canManageBoard: true, canRequestChange: true })
    expect(admin.find('[data-testid="shift-board-399"]').exists()).toBe(true)
  })

  it('AC-J4: シフト表が0件のときは空状態だけを描画し、変更依頼ボタンを出さない', async () => {
    const wrapper = await mountListWith({ canManage: false, canManageBoard: false, canRequestChange: true }, [])
    expect(wrapper.find('[data-testid="shift-change-request-399"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('Change request')
  })
})

describe('ShiftScheduleList 手動リマインド', () => {
  it('管理者に受付中の操作を表示し、確認後に送信件数を表示する', async () => {
    const wrapper = await mountList(true)

    const button = wrapper.find('[data-testid="shift-reminder-399"]')
    expect(button.exists()).toBe(true)
    await button.trigger('click')
    expect(mockRemindUnsubmitted).not.toHaveBeenCalled()
    expect(confirmAcceptCallback).toBeTypeOf('function')

    await confirmAcceptCallback?.()

    expect(mockRemindUnsubmitted).toHaveBeenCalledWith(399)
    expect(mockNotifySuccess).toHaveBeenCalledWith(
      expect.any(String),
      expect.stringContaining('2'),
    )
  })

  it('対象が0人の場合は送信件数と区別して表示する', async () => {
    const wrapper = await mountList(true)
    await wrapper.find('[data-testid="shift-reminder-399"]').trigger('click')
    mockRemindUnsubmitted.mockResolvedValue({ scheduleId: 399, remindedCount: 0, remindedUserIds: [] })
    await confirmAcceptCallback?.()

    expect(mockNotifyInfo).toHaveBeenCalledTimes(1)
    expect(mockNotifySuccess).not.toHaveBeenCalled()
  })

  it('API失敗を送信失敗として表示する', async () => {
    const wrapper = await mountList(true)
    await wrapper.find('[data-testid="shift-reminder-399"]').trigger('click')
    mockRemindUnsubmitted.mockRejectedValue(new Error('request failed'))
    await confirmAcceptCallback?.()

    expect(mockNotifyError).toHaveBeenCalledTimes(1)
    expect(mockNotifySuccess).not.toHaveBeenCalled()
  })

  it('管理権限のない利用者と受付終了のシフトには督促操作を表示しない', async () => {
    const memberView = await mountList(false)
    expect(memberView.find('[data-testid="shift-reminder-399"]').exists()).toBe(false)
    memberView.unmount()

    const closedView = await mountList(true, [schedule('ADJUSTING')])
    expect(closedView.find('[data-testid="shift-reminder-399"]').exists()).toBe(false)
  })
})

describe('期間の日付書式', () => {
  const period = { startDate: '2026-09-30', endDate: '2026-10-02', requestDeadline: '2026-10-02T19:00:00Z' }

  it('月末をまたぐ期間の暦日を日本語の数値書式で表示する', async () => {
    const wrapper = await mountList(false, [{ ...schedule(), period }])
    expect(wrapper.text()).toContain('2026/09/30 〜 2026/10/02')
    wrapper.unmount()
  })

  it('カードでは期間の暦日とプロフィールTZで整形する締切を区別する', async () => {
    const wrapper = await mountSuspended(ShiftScheduleCard, {
      props: { schedule: { ...schedule(), period } },
    })
    expect(wrapper.text()).toContain('09/30/2026 〜 10/02/2026')
    expect(wrapper.text()).toContain('10/03/2026')
    wrapper.unmount()
  })
})

describe('CMP-260910-1609 AC7: 希望受付の案内と入力導線', () => {
  beforeEach(() => {
    // Dateだけを差し替え、mountListのsetTimeoutやNuxtの非同期描画は止めない。
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-10-01T03:00:00Z'))
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  const cases: Array<{
    name: string
    status: ShiftScheduleResponse['status']['status']
    deadline: string | null
    accepting: boolean
  }> = [
    { name: 'DRAFT/nullは未開始で終了案内を出さない', status: 'DRAFT', deadline: null, accepting: false },
    { name: 'COLLECTING/nullは期限未設定として受付可能', status: 'COLLECTING', deadline: null, accepting: true },
    { name: 'COLLECTING/1秒後の締切は受付可能', status: 'COLLECTING', deadline: '2026-10-01T12:00:01+09:00', accepting: true },
    // 既存isAcceptingShiftRequestsのisBefore契約を保持する。同時刻は受付不可。
    { name: 'COLLECTING/締切と同時刻は終了', status: 'COLLECTING', deadline: '2026-10-01T12:00:00+09:00', accepting: false },
    { name: 'COLLECTING/1秒前の締切は終了', status: 'COLLECTING', deadline: '2026-10-01T11:59:59+09:00', accepting: false },
    { name: 'ADJUSTING/nullは受付終了', status: 'ADJUSTING', deadline: null, accepting: false },
    { name: 'PUBLISHED/nullは受付終了', status: 'PUBLISHED', deadline: null, accepting: false },
    { name: 'ARCHIVED/nullは受付終了', status: 'ARCHIVED', deadline: null, accepting: false },
  ]

  it.each(cases)('$name', async ({ status, deadline, accepting }) => {
    const target = schedule(status)
    target.period.requestDeadline = deadline
    const wrapper = await mountList(true, [target])
    const text = wrapper.text()
    const closedMessage = wrapper.vm.$t('shift.entry.closed')
    // importした辞書がmessage ASTでも、実composerは可読の正本文言を返す必要がある。
    expect(closedMessage).toBe('希望の受付は終了しました')
    const renderedContext = JSON.stringify({ locale: 'ja', text })
    const bulkInput = wrapper.findAll('button').filter(button => button.find('.pi-list-check').exists())

    if (status === 'DRAFT') {
      // 未存在の翻訳キーを型参照せず、利用者へ見える未開始案内を検査する。
      expect(text, renderedContext).not.toContain(closedMessage)
      expect(text, renderedContext).toMatch(/受付.*(?:開始前|まだ開始|未開始)/)
    }
    else if (accepting) {
      expect(text, renderedContext).not.toContain(closedMessage)
    }
    else {
      expect(text, renderedContext).toContain(closedMessage)
    }
    expect(bulkInput).toHaveLength(accepting ? 1 : 0)

    // 案内の見た目だけでなく、実際に希望ダイアログを開くイベントも照合する。
    await wrapper.get('.space-y-2 > div').trigger('click')
    expect(wrapper.emitted('select')).toEqual(accepting ? [[399]] : undefined)
  })
})

describe('CMP-260910-1605: チーム画面の一覧から枠編集への導線', () => {
  beforeEach(() => mockNavigateTo.mockReset())

  it('編集権限ありなら全ステータスで編集導線を表示し /shift/{id}/edit へ遷移する', async () => {
    for (const status of ['DRAFT', 'COLLECTING', 'ADJUSTING', 'PUBLISHED', 'ARCHIVED']) {
      const wrapper = await mountList(true, [schedule(status)])
      const link = wrapper.find('[data-testid="shift-edit-399"]')
      expect(link.exists(), status).toBe(true)
      await link.trigger('click')
      expect(mockNavigateTo).toHaveBeenLastCalledWith('/shift/399/edit')
      // 行クリック（希望ダイアログ）へ伝播しない。
      expect(wrapper.emitted('select')).toBeUndefined()
      wrapper.unmount()
    }
  })

  it('編集権限なしでは編集導線を表示しない', async () => {
    const wrapper = await mountList(false)
    expect(wrapper.find('[data-testid="shift-edit-399"]').exists()).toBe(false)
  })
})

describe('ShiftScheduleList CMP-261010-1814 一覧取得の 403/404', () => {
  async function mountRejected(statusCode: number) {
    mockListSchedules.mockRejectedValue(Object.assign(new Error('x'), { statusCode }))
    const wrapper = await mountSuspended(ShiftScheduleList, {
      props: { teamId: 12, teamSlug: 'team-12', canManage: false, canManageBoard: false },
      global: {
        plugins: [createI18n<[typeof jaShift], 'ja', false>({ legacy: false, locale: 'ja', fallbackLocale: false, messages: { ja: jaShift } })],
      },
    })
    await new Promise(resolve => setTimeout(resolve, 0))
    return wrapper
  }

  beforeEach(() => {
    mockHandleApiError.mockReset()
    useScopeNotFound().reset()
  })

  it.each([403, 404])('%i は共通の「見つかりません」へ渡し、トーストと再試行を出さない', async (statusCode) => {
    const wrapper = await mountRejected(statusCode)
    expect(useScopeNotFound().notFound.value).toBe(true)
    expect(mockHandleApiError).not.toHaveBeenCalled()
    expect(wrapper.find('button').exists()).toBe(false)
  })

  it('5xx は従来どおりエラー通知と再試行を出し、「見つかりません」にはしない', async () => {
    const wrapper = await mountRejected(500)
    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(mockHandleApiError).toHaveBeenCalledTimes(1)
    expect(wrapper.find('button').exists()).toBe(true)
  })
})

/**
 * CMP-261203-1211 / 1212: 一覧の公開・アーカイブも詳細画面と同じ確認を通り、失敗は利用者に見せる。
 * テスト環境の表示言語は en。
 */
describe('公開・アーカイブの確認とエラー表示', () => {
  const tooltipPublishIcon = '.pi-send'
  const archiveIcon = '.pi-box'

  /** 確認ダイアログの承認。承認後の遷移・再読込（非同期）が終わるまで待つ。 */
  async function acceptConfirm() {
    confirmAcceptCallback?.()
    for (let i = 0; i < 10; i++) await Promise.resolve()
  }

  async function clickAndSettle(wrapper: Awaited<ReturnType<typeof mountList>>, selector: string) {
    await wrapper.get(selector).trigger('click')
    for (let i = 0; i < 10; i++) await Promise.resolve()
  }

  it('アーカイブは影響件数の確認を出し、承認するまで遷移 API を呼ばない', async () => {
    mockGetStatusImpact.mockResolvedValue({ action: 'ARCHIVE', todoCancelCount: 2, todoReopenCount: 0 })
    mockTransitionStatus.mockResolvedValue(schedule('ARCHIVED'))
    const wrapper = await mountList(true, [schedule('PUBLISHED')])

    await clickAndSettle(wrapper, archiveIcon)

    expect(mockGetStatusImpact).toHaveBeenCalledWith(399, 'ARCHIVE')
    expect(mockTransitionStatus).not.toHaveBeenCalled()
    await acceptConfirm()
    expect(mockTransitionStatus).toHaveBeenCalledWith(399, 'ARCHIVED')
    expect(mockNotifySuccess).toHaveBeenCalled()
  })

  it('アーカイブの遷移 API が失敗したらエラーを見せる（握りつぶさない）', async () => {
    const error = { statusCode: 409, data: { error: { code: 'SHIFT_012' } } }
    mockGetStatusImpact.mockResolvedValue({ action: 'ARCHIVE', todoCancelCount: 0, todoReopenCount: 0 })
    mockTransitionStatus.mockRejectedValue(error)
    const wrapper = await mountList(true, [schedule('PUBLISHED')])

    await clickAndSettle(wrapper, archiveIcon)
    await acceptConfirm()

    expect(mockHandleApiError).toHaveBeenCalledWith(error, expect.any(String))
    expect(mockNotifySuccess).not.toHaveBeenCalled()
  })

  it('影響件数の取得に失敗したら確認を出さず、エラーを見せる', async () => {
    const error = new Error('boom')
    mockGetStatusImpact.mockRejectedValue(error)
    const wrapper = await mountList(true, [schedule('PUBLISHED')])

    await clickAndSettle(wrapper, archiveIcon)

    expect(confirmAcceptCallback).toBeNull()
    expect(mockHandleApiError).toHaveBeenCalledWith(error, expect.any(String))
    expect(mockTransitionStatus).not.toHaveBeenCalled()
  })

  it('公開は枠を取得して確認（定員割れの警告つき）を出し、承認で遷移する', async () => {
    mockListSlots.mockResolvedValue([])
    mockTransitionStatus.mockResolvedValue(schedule('PUBLISHED'))
    const wrapper = await mountList(true, [schedule('ADJUSTING')])

    await clickAndSettle(wrapper, tooltipPublishIcon)

    expect(mockListSlots).toHaveBeenCalledWith(399)
    expect(mockTransitionStatus).not.toHaveBeenCalled()
    await acceptConfirm()
    expect(mockTransitionStatus).toHaveBeenCalledWith(399, 'PUBLISHED')
  })
})
