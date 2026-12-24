import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import ShiftSwapList from '~/components/shift/ShiftSwapList.vue'

/**
 * ShiftSwapList.vue ユニットテスト — CMP-260908-2116「シフト交代の承諾・却下がUIから永久に押せない」の番人。
 *
 * 観点（受け入れ条件 8〜10 に対応）:
 *   AC-8 : 承諾ボタンが「承諾できる行」に実際に表示される。
 *          旧実装は `accepterId === 自分` を条件にしていたが、`accepterId` は承諾した瞬間に
 *          初めて確定するため承諾前は常に null であり、条件は誰に対しても成立しなかった
 *          （＝承諾ボタンが永久に出なかった）。その回帰防止。
 *   AC-9 : 承認・却下ボタンは「管理者かつ status=ACCEPTED」の行にだけ出る（承認は受諾者が指名内か全体募集のときだけ。CMP-261223-1753）。
 *          旧実装は PENDING 行に却下を出していたが BE は ACCEPTED しか受け付けない矛盾があった。
 *          さらに送信値は BE と同じ**大文字** APPROVE / REJECT であること（旧実装は小文字 'reject'
 *          を送っており、仮に押せても必ず失敗した）。
 *   AC-10: 申請者本人には「却下」ではなく「取り下げ」が出る。
 *
 * 注: テスト環境の既定ロケールは en のため、判定は文言ではなく data-testid で行う。
 */
const mockListSwapRequests = vi.fn()
const mockAcceptSwap = vi.fn()
const mockResolveSwap = vi.fn()
const mockDeleteSwapRequest = vi.fn()

mockNuxtImport('useShiftApi', () => () => ({
  listSwapRequests: mockListSwapRequests,
  acceptSwap: mockAcceptSwap,
  resolveSwap: mockResolveSwap,
  deleteSwapRequest: mockDeleteSwapRequest,
}))

const CURRENT_USER_ID = 20

// useAuthStore は「素の差し替え」にしてはならない。
// app/plugins/auth.client.ts が Nuxt アプリ初期化のたびに `loadFromStorage()` を呼び、
// `isAuthenticated` が真なら `armProactiveRefresh()` がトークン更新を走らせて
// 失敗時に `logout()` を呼ぶ。これらが欠けたスタブを渡すとプラグインが初期化中に落ち、
// その後始末で router のナビゲーションが走って jsdom 破棄後に
// `ReferenceError: history is not defined` の Unhandled Rejection になる
// （テストは全件 green のまま vitest だけが exit 1 になる。#2609 と同種）。
// 既存の金型（tests/unit/components/dashboard/ActionRequiredModalsInitialLoad.spec.ts ほか）に
// 揃え、プラグインが触る API を欠かさずに持つスタブをモジュール単位で差し替える。
// CMP-261223-1753: ログインユーザーが未確定（null）の場合も検査するため、currentUser はテストごとに差し替えられる形にする。
const authState = vi.hoisted(() => ({ currentUser: { id: 20 } as { id: number } | null }))

vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({
    get currentUser() {
      return authState.currentUser
    },
    isAuthenticated: false,
    loadFromStorage: vi.fn(),
    logout: vi.fn(),
  }),
}))

const mockNotifyError = vi.fn()

mockNuxtImport('useNotification', () => () => ({
  success: vi.fn(),
  info: vi.fn(),
  warn: vi.fn(),
  error: mockNotifyError,
}))

async function flush() {
  await new Promise(r => setTimeout(r, 0))
  await new Promise(r => setTimeout(r, 0))
}

function swap(overrides: Record<string, unknown>) {
  return {
    id: 1,
    slotId: 200,
    requesterId: 10,
    accepterId: null,
    status: 'PENDING',
    reason: '体調不良のため',
    adminNote: null,
    resolvedBy: null,
    resolvedAt: null,
    createdAt: '2026-09-08T10:00:00',
    recipientMode: 'SPECIFIC',
    targetUserIds: [CURRENT_USER_ID],
    claimedBy: null,
    claimedAt: null,
    ...overrides,
  }
}

async function mount(swaps: unknown[], canManage = false) {
  mockListSwapRequests.mockResolvedValue(swaps)
  const wrapper = await mountSuspended(ShiftSwapList, {
    props: { teamId: 100, canManage },
  })
  await flush()
  return wrapper
}

describe('ShiftSwapList.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    authState.currentUser = { id: CURRENT_USER_ID }
  })

  /**
   * CMP-261223-1753: 相手を指名した交代依頼（SPECIFIC）は、指名された人しか承諾できない（BE は指名外を 404／閲覧できる人に 403）。
   * 承諾ボタンは BE の承諾資格と同じ条件（PENDING・申請者以外・ログインユーザー確定・OPEN_CALL か宛先に自分）でだけ出す。
   * 募集モードは BE が正規化して返す（isOpenCall=true の旧行も OPEN_CALL）。募集モードが分からない行には出さない。
   */
  describe('CMP-261223-1753: 承諾ボタンは指名された人と全体募集だけ', () => {
    it('指名されていない一般メンバーには承諾ボタンを出さない', async () => {
      const wrapper = await mount([swap({ id: 11, recipientMode: 'SPECIFIC', targetUserIds: [99] })])
      expect(wrapper.find('[data-testid="swap-row-11"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="swap-accept-11"]').exists()).toBe(false)
    })

    it('指名されていない管理者にも承諾ボタンを出さない（管理者でも指名外は BE が 403）', async () => {
      const wrapper = await mount([swap({ id: 12, recipientMode: 'SPECIFIC', targetUserIds: [99, 98] })], true)
      expect(wrapper.find('[data-testid="swap-row-12"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="swap-accept-12"]').exists()).toBe(false)
    })

    it.each([
      ['null', null],
      ['未指定', undefined],
      ['空配列', []],
    ])('宛先が %s の SPECIFIC は誰も承諾できないので承諾ボタンを出さない', async (_label, targetUserIds) => {
      const wrapper = await mount([swap({ id: 13, recipientMode: 'SPECIFIC', targetUserIds })], true)
      expect(wrapper.find('[data-testid="swap-accept-13"]').exists()).toBe(false)
    })

    it('複数指名のうちの 1 人なら承諾ボタンを出す', async () => {
      const wrapper = await mount([swap({ id: 14, recipientMode: 'SPECIFIC', targetUserIds: [99, CURRENT_USER_ID] })])
      expect(wrapper.find('[data-testid="swap-accept-14"]').exists()).toBe(true)
    })

    it.each([false, true])('全体募集（OPEN_CALL）は宛先が無くても承諾ボタンを出す（canManage=%s）', async (canManage) => {
      const wrapper = await mount([swap({ id: 15, recipientMode: 'OPEN_CALL', targetUserIds: undefined })], canManage)
      expect(wrapper.find('[data-testid="swap-accept-15"]').exists()).toBe(true)
    })

    it.each([
      ['null', null],
      ['未指定', undefined],
      ['未知の値', 'TEMPLATE'],
    ])('募集モードが %s の行には承諾ボタンを出さない（宛先に自分がいても）', async (_label, recipientMode) => {
      const wrapper = await mount([swap({ id: 16, recipientMode, targetUserIds: [CURRENT_USER_ID] })])
      expect(wrapper.find('[data-testid="swap-row-16"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="swap-accept-16"]').exists()).toBe(false)
    })

    it('ログインユーザーが未確定のときは、全体募集でも指名でも承諾ボタンを出さない', async () => {
      authState.currentUser = null
      const wrapper = await mount([
        swap({ id: 17, recipientMode: 'OPEN_CALL', targetUserIds: undefined }),
        swap({ id: 18, recipientMode: 'SPECIFIC', targetUserIds: [CURRENT_USER_ID] }),
      ])
      expect(wrapper.find('[data-testid="swap-row-17"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="swap-accept-17"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="swap-accept-18"]').exists()).toBe(false)
    })
  })

  /**
   * CMP-261223-1753: 承認（APPROVE）は BE が指名を確かめ、指名外の受諾者がいる SPECIFIC の依頼は 403 COMMON_002 で拒む
   * （修正前に指名外の人が承諾して ACCEPTED のまま残った依頼）。押しても必ず通らない承認ボタンは出さず、却下ボタンは従来どおり出す。
   */
  describe('CMP-261223-1753: 承認ボタンは指名された受諾者か全体募集だけ', () => {
    it('指名外の人が受諾した ACCEPTED には承認ボタンを出さず、却下ボタンは出す', async () => {
      const wrapper = await mount(
        [swap({ id: 41, status: 'ACCEPTED', recipientMode: 'SPECIFIC', targetUserIds: [99], accepterId: 30 })],
        true,
      )
      expect(wrapper.find('[data-testid="swap-row-41"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="swap-approve-41"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="swap-reject-41"]').exists()).toBe(true)
    })

    it.each([
      ['null', null],
      ['空配列', []],
    ])('宛先が %s の SPECIFIC が ACCEPTED でも承認ボタンは出さず、却下ボタンは出す', async (_label, targetUserIds) => {
      const wrapper = await mount(
        [swap({ id: 42, status: 'ACCEPTED', recipientMode: 'SPECIFIC', targetUserIds, accepterId: 30 })],
        true,
      )
      expect(wrapper.find('[data-testid="swap-approve-42"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="swap-reject-42"]').exists()).toBe(true)
    })

    it('指名された人が受諾した ACCEPTED には承認・却下の両方を出す', async () => {
      const wrapper = await mount(
        [swap({ id: 43, status: 'ACCEPTED', recipientMode: 'SPECIFIC', targetUserIds: [99, 30], accepterId: 30 })],
        true,
      )
      expect(wrapper.find('[data-testid="swap-approve-43"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="swap-reject-43"]').exists()).toBe(true)
    })

    it('全体募集（OPEN_CALL）の ACCEPTED には承認・却下の両方を出す', async () => {
      const wrapper = await mount(
        [swap({ id: 44, status: 'ACCEPTED', recipientMode: 'OPEN_CALL', targetUserIds: undefined, accepterId: 30 })],
        true,
      )
      expect(wrapper.find('[data-testid="swap-approve-44"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="swap-reject-44"]').exists()).toBe(true)
    })

    it.each(['SPECIFIC', 'OPEN_CALL'])('受諾者（accepterId）が未確定の ACCEPTED（%s）には承認ボタンを出さない', async (recipientMode) => {
      const wrapper = await mount(
        [swap({ id: 45, status: 'ACCEPTED', recipientMode, targetUserIds: [30], accepterId: null })],
        true,
      )
      expect(wrapper.find('[data-testid="swap-approve-45"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="swap-reject-45"]').exists()).toBe(true)
    })

    it('募集モードが分からない ACCEPTED には承認ボタンを出さない', async () => {
      const wrapper = await mount(
        [swap({ id: 46, status: 'ACCEPTED', recipientMode: null, targetUserIds: [30], accepterId: 30 })],
        true,
      )
      expect(wrapper.find('[data-testid="swap-approve-46"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="swap-reject-46"]').exists()).toBe(true)
    })
  })

  /**
   * CMP-261223-1753: 宛先（全体募集か指名か、自分宛てか）と、承認できない理由をカードに出す。
   * 探索的テストで、指名の依頼が全体募集と区別できず、承諾・承認ボタンが無い理由も分からなかったため。
   * 注: テスト環境の既定ロケールは en。
   */
  describe('CMP-261223-1753: 宛先と承認できない理由の表示', () => {
    const recipient = (id: number) => `[data-testid="swap-recipient-${id}"]`
    const blocked = (id: number) => `[data-testid="swap-approve-blocked-${id}"]`

    it.each([
      ['全体募集', 'OPEN_CALL', undefined, 'Open to everyone'],
      ['自分宛ての指名', 'SPECIFIC', [99, CURRENT_USER_ID], 'Addressed to you'],
      ['他人宛ての指名', 'SPECIFIC', [99], 'Addressed to specific members'],
    ])('%sの依頼は宛先を表示する', async (_label, recipientMode, targetUserIds, expected) => {
      const wrapper = await mount([swap({ id: 51, recipientMode, targetUserIds })])
      expect(wrapper.find(recipient(51)).exists()).toBe(true)
      expect(wrapper.find(recipient(51)).text()).toBe(expected)
    })

    it.each([
      ['null', null],
      ['未指定', undefined],
      ['未知の値', 'TEMPLATE'],
    ])('募集モードが %s の行には宛先を表示しない', async (_label, recipientMode) => {
      const wrapper = await mount([swap({ id: 52, recipientMode, targetUserIds: [CURRENT_USER_ID] })])
      expect(wrapper.find('[data-testid="swap-row-52"]').exists()).toBe(true)
      expect(wrapper.find(recipient(52)).exists()).toBe(false)
    })

    it('指名外の人が受諾した ACCEPTED は、管理者に承認できない理由を表示する', async () => {
      const wrapper = await mount(
        [swap({ id: 53, status: 'ACCEPTED', targetUserIds: [99], accepterId: 30 })],
        true,
      )
      expect(wrapper.find(blocked(53)).exists()).toBe(true)
      expect(wrapper.find(blocked(53)).text()).toBe(
        'This cannot be approved because someone who was not designated accepted it. Please reject it.',
      )
    })

    it.each([
      ['指名された人が受諾した', { targetUserIds: [30], accepterId: 30 }, true],
      ['全体募集の', { recipientMode: 'OPEN_CALL', targetUserIds: undefined, accepterId: 30 }, true],
      ['受諾者が未確定の', { targetUserIds: [99], accepterId: null }, true],
      ['募集モード不明の', { recipientMode: null, targetUserIds: [99], accepterId: 30 }, true],
      ['指名外受諾でも一般メンバーが見る', { targetUserIds: [99], accepterId: 30 }, false],
    ])('%s ACCEPTED には理由を表示しない', async (_label, overrides, canManage) => {
      const wrapper = await mount([swap({ id: 54, status: 'ACCEPTED', ...overrides })], canManage)
      expect(wrapper.find('[data-testid="swap-row-54"]').exists()).toBe(true)
      expect(wrapper.find(blocked(54)).exists()).toBe(false)
    })
  })

  it('AC-8: 承諾できる PENDING 行には承諾ボタンが実際に表示される', async () => {
    const wrapper = await mount([swap({ id: 1, requesterId: 10, status: 'PENDING' })])

    expect(wrapper.find('[data-testid="swap-row-1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="swap-accept-1"]').exists()).toBe(true)
  })

  it('AC-8: accepterId が null でも承諾ボタンは消えない（旧条件の回帰防止）', async () => {
    const wrapper = await mount([swap({ id: 1, accepterId: null })])
    expect(wrapper.find('[data-testid="swap-accept-1"]').exists()).toBe(true)
  })

  it('AC-8: 承諾ボタンを押すと acceptSwap が呼ばれる', async () => {
    mockAcceptSwap.mockResolvedValue({})
    const wrapper = await mount([swap({ id: 7 })])

    await wrapper.find('[data-testid="swap-accept-7"]').trigger('click')
    await flush()

    expect(mockAcceptSwap).toHaveBeenCalledWith(7)
  })

  it('AC-8/10: 申請者本人の行には承諾ボタンを出さない（BE も自己承諾を拒む）', async () => {
    const wrapper = await mount([swap({ id: 2, requesterId: CURRENT_USER_ID })])
    expect(wrapper.find('[data-testid="swap-accept-2"]').exists()).toBe(false)
  })

  it('AC-9: 管理者かつ ACCEPTED の行にだけ承認・却下ボタンが出る', async () => {
    const wrapper = await mount(
      [
        swap({ id: 3, status: 'ACCEPTED', accepterId: 30, targetUserIds: [30] }),
        swap({ id: 4, status: 'PENDING' }),
      ],
      true,
    )

    expect(wrapper.find('[data-testid="swap-approve-3"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="swap-reject-3"]').exists()).toBe(true)
    // PENDING の行には出ない（BE は ACCEPTED しか受け付けない）
    expect(wrapper.find('[data-testid="swap-approve-4"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="swap-reject-4"]').exists()).toBe(false)
  })

  it('AC-9: 管理者でなければ ACCEPTED でも承認・却下ボタンは出ない', async () => {
    const wrapper = await mount([swap({ id: 3, status: 'ACCEPTED', accepterId: 30, targetUserIds: [30] })], false)
    expect(wrapper.find('[data-testid="swap-approve-3"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="swap-reject-3"]').exists()).toBe(false)
  })

  it('AC-9: 承認・却下は大文字 APPROVE / REJECT を送る', async () => {
    mockResolveSwap.mockResolvedValue({})
    const wrapper = await mount([swap({ id: 5, status: 'ACCEPTED', accepterId: 30, targetUserIds: [30] })], true)

    await wrapper.find('[data-testid="swap-approve-5"]').trigger('click')
    await flush()
    expect(mockResolveSwap).toHaveBeenCalledWith(5, { action: 'APPROVE' })

    await wrapper.find('[data-testid="swap-reject-5"]').trigger('click')
    await flush()
    expect(mockResolveSwap).toHaveBeenCalledWith(5, { action: 'REJECT' })
  })

  it('AC-10: 申請者本人の PENDING 行には取り下げボタンが出て deleteSwapRequest を呼ぶ', async () => {
    mockDeleteSwapRequest.mockResolvedValue(undefined)
    const wrapper = await mount([swap({ id: 6, requesterId: CURRENT_USER_ID, status: 'PENDING' })])

    const cancelButton = wrapper.find('[data-testid="swap-cancel-6"]')
    expect(cancelButton.exists()).toBe(true)

    await cancelButton.trigger('click')
    await flush()
    expect(mockDeleteSwapRequest).toHaveBeenCalledWith(6)
  })

  it('AC-10: 申請者でない行には取り下げボタンを出さない', async () => {
    const wrapper = await mount([swap({ id: 8, requesterId: 10, status: 'PENDING' })])
    expect(wrapper.find('[data-testid="swap-cancel-8"]').exists()).toBe(false)
  })

  describe('CMP-261021-0650: 依頼者・相手・シフトの詳細表示', () => {
    it('名前がある場合は内部IDでなく依頼者名と確定した交代相手名を表示する', async () => {
      const wrapper = await mount([
        swap({
          id: 31,
          requesterId: 10,
          requesterName: '依頼者さん',
          accepterId: 30,
          accepterName: '交代相手さん',
          status: 'ACCEPTED',
        }),
      ])

      const text = wrapper.find('[data-testid="swap-row-31"]').text()
      expect(text).toContain('依頼者さん')
      expect(text).toContain('交代相手さん')
      expect(text).not.toContain('10')
      expect(text).not.toContain('30')
    })

    it('名前やslot詳細が欠落した場合は翻訳済み代替を出し、未承諾相手は未定のままにする', async () => {
      const wrapper = await mount([
        swap({
          id: 32,
          requesterName: null,
          accepterId: null,
          accepterName: 'まだ承諾していない人',
          slotDate: null,
          startTime: null,
          endTime: null,
        }),
      ])

      const text = wrapper.find('[data-testid="swap-row-32"]').text()
      expect(text).toContain('Requester unavailable')
      expect(text).toContain('Partner not decided')
      expect(text).toContain('Shift details unavailable')
      expect(text).not.toContain('10')
      expect(text).not.toContain('200')
      expect(text).not.toContain('まだ承諾していない人')
    })

    it('確定相手名が欠落した場合は内部IDの代わりに翻訳済み代替を表示する', async () => {
      const wrapper = await mount([
        swap({ id: 34, accepterId: 30, accepterName: null, status: 'ACCEPTED' }),
      ])

      const text = wrapper.find('[data-testid="swap-row-34"]').text()
      expect(text).toContain('Partner unavailable')
      expect(text).not.toContain('30')
    })

    it('日付・時刻を表示し、日跨ぎフラグがあると翌日終了を明示する', async () => {
      const wrapper = await mount([
        swap({
          id: 33,
          slotDate: '2026-10-21',
          startTime: '22:30',
          endTime: '01:00',
          endsNextDay: true,
        }),
      ])

      const text = wrapper.find('[data-testid="swap-row-33"]').text()
      expect(text).toContain('2026')
      expect(text).toContain('22:30')
      expect(text).toContain('01:00')
      expect(text).toContain('ends the next day')
    })
  })

  // CMP-261125-2115: 重なり拒否（409 SHIFT_042）の理由を、汎用の失敗文言ではなく日時入りで出す
  describe('SHIFT_042（時間の重なり）', () => {
    const overlapError = {
      statusCode: 409,
      data: {
        error: {
          code: 'SHIFT_042',
          message: 'overlap',
          fieldErrors: [],
          details: {
            conflicts: [
              { userId: 9, slotId: 11, slotDate: '2027-03-09', startTime: '12:00:00', endTime: '15:00:00', endsNextDay: false },
            ],
          },
        },
      },
    }

    it('承認が SHIFT_042 で失敗したら、重なる枠の日時入りの理由を出し、一覧を取り直す', async () => {
      mockResolveSwap.mockRejectedValue(overlapError)
      const wrapper = await mount([swap({ id: 5, status: 'ACCEPTED', accepterId: 30, targetUserIds: [30] })], true)
      mockListSwapRequests.mockClear()

      await wrapper.find('[data-testid="swap-approve-5"]').trigger('click')
      await flush()

      expect(mockNotifyError).toHaveBeenCalledTimes(1)
      const message = String(mockNotifyError.mock.calls[0]![0])
      expect(message).toContain('2027')
      expect(message).toContain('12:00')
      expect(message).toContain('15:00')
      expect(message).not.toContain('{slots}')
      expect(mockListSwapRequests).toHaveBeenCalled()
    })

    it('承諾が SHIFT_042 で失敗したときも日時入りの理由を出す', async () => {
      mockAcceptSwap.mockRejectedValue(overlapError)
      const wrapper = await mount([swap({ id: 7 })])

      await wrapper.find('[data-testid="swap-accept-7"]').trigger('click')
      await flush()

      expect(String(mockNotifyError.mock.calls[0]![0])).toContain('12:00')
    })

    it('SHIFT_042 以外の失敗は従来の汎用文言のまま', async () => {
      mockResolveSwap.mockRejectedValue({ statusCode: 500, data: { error: { code: 'COMMON_999' } } })
      const wrapper = await mount([swap({ id: 5, status: 'ACCEPTED', accepterId: 30, targetUserIds: [30] })], true)

      await wrapper.find('[data-testid="swap-approve-5"]').trigger('click')
      await flush()

      expect(String(mockNotifyError.mock.calls[0]![0])).not.toContain('12:00')
    })
  })
})

describe('ShiftSwapList.vue CMP-261010-1814 一覧取得の 403/404', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    useScopeNotFound().reset()
  })

  it.each([403, 404])('%i は共通の「見つかりません」へ渡し、トーストと再試行を出さない', async (statusCode) => {
    mockListSwapRequests.mockRejectedValue(Object.assign(new Error('denied'), { statusCode }))
    const wrapper = await mountSuspended(ShiftSwapList, { props: { teamId: 100, canManage: false } })
    await flush()
    expect(useScopeNotFound().notFound.value).toBe(true)
    expect(mockNotifyError).not.toHaveBeenCalled()
    expect(wrapper.find('button').exists()).toBe(false)
  })

  it('5xx は従来どおりトーストを出し、「見つかりません」にはしない', async () => {
    mockListSwapRequests.mockRejectedValue(Object.assign(new Error('boom'), { statusCode: 500 }))
    await mountSuspended(ShiftSwapList, { props: { teamId: 100, canManage: false } })
    await flush()
    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(mockNotifyError).toHaveBeenCalledTimes(1)
  })
})
