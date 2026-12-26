import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import TeamReservationsPanel from '~/components/reservation/TeamReservationsPanel.vue'
import ReservationForm from '~/components/reservation/ReservationForm.vue'
import ReservationList from '~/components/reservation/ReservationList.vue'
import SlotMatrixPicker from '~/components/reservation/SlotMatrixPicker.vue'
import ReservationUnavailabilityManager from '~/components/reservation/ReservationUnavailabilityManager.vue'
import ReservationResourceNameSettings from '~/components/reservation/ReservationResourceNameSettings.vue'
import LineManager from '~/components/reservation/LineManager.vue'
import MenuManager from '~/components/reservation/MenuManager.vue'
import SlotManager from '~/components/reservation/SlotManager.vue'
import WeeklyScheduleManager from '~/components/reservation/WeeklyScheduleManager.vue'
import EmergencyClosureForm from '~/components/reservation/EmergencyClosureForm.vue'

vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({ team: ref({ timezone: 'America/New_York' }) }),
}))

/**
 * TeamReservationsPanel.vue ユニットテスト — 予約直後の再読込結線ガード（実機E2E発見バグの根治）
 *
 * 背景:
 *   実機E2E（予約v2第一弾）で、予約確定後に一覧・枠の空き状況が更新されない実バグを発見した。
 *   原因は ReservationForm が emit('reserved') する一方、TeamReservationsPanel が
 *   <ReservationForm @reserved="..."> を結線しておらず、ReservationList（一覧）・枠表示
 *   の再読込がトリガーされていなかったこと（再読込＝タブ切替や再訪問まで放置される）。
 *
 * 観点（AC 対応）:
 *   AC-1: reserved emit 後、枠表示（SlotMatrixPicker）の再取得（getSlotGrid）が再実行される
 *   AC-2: reserved emit 後、ReservationList の一覧再取得（listMyReservations）が再実行される
 *   AC-3（F03.4.4 追加 → 旧表示撤去で恒久化）: 予約タブの枠表示は SlotMatrixPicker 一本で、
 *     表示切替 UI（SelectButton）も localStorage の表示選好も存在しない
 *   AC-5（第二弾実機E2E発見バグの根治・#2179逆方向）: ReservationList の changed emit 後、
 *     枠表示（SlotMatrixPicker）の再取得が再実行される。一覧タブでの承認/却下/キャンセルが
 *     予約するタブの空き表示に反映されない実バグ（一覧→枠表示の逆方向が未結線）を根治する。
 *
 * 注: useRoleAccess を isAdmin=false/isAdminOrDeputy=false に固定し、ADMIN限定タブ
 *     （ライン管理・緊急休業）を DOM に出さない（v-if で最初から存在しないため mount 不要）。
 *     旧リスト表示（SlotPicker）・旧staff軸グリッド（SlotGridPicker）はマスター裁可 2026-08-04 で
 *     撤去済みのため、再読込結線の検証対象は SlotMatrixPicker に一本化している。
 */
const mockGetReservationSettings = vi.fn()
const mockGetLines = vi.fn()
const mockGetSlots = vi.fn()
const mockGetSlotGrid = vi.fn()
const mockGetMenus = vi.fn()
const mockListMyReservations = vi.fn()
const mockCreateReservation = vi.fn()
// 検分指摘（軽4）: 週間スケジュールの件数バッジ（枠テンプレ＋定期予約不可の合算）を検証するために追加。
const mockGetSlotTemplates = vi.fn()
const mockListRecurringBlockedTimes = vi.fn()
const mockListBlockedTimes = vi.fn()
const mockGetBusinessHours = vi.fn()
// SlotMatrixPicker が自分のキャンセル待ち集合の取得に使う（#2609是正: 未モックだと
// TypeError: reservationApi.listMyWaitlist is not a function が握りつぶされつつ毎回発生していた）。
const mockListMyWaitlist = vi.fn()

vi.mock('~/composables/useReservationApi', () => ({
  useReservationApi: () => ({
    getReservationSettings: mockGetReservationSettings,
    getLines: mockGetLines,
    getSlots: mockGetSlots,
    getSlotGrid: mockGetSlotGrid,
    getMenus: mockGetMenus,
    listMyReservations: mockListMyReservations,
    createReservation: mockCreateReservation,
    getSlotTemplates: mockGetSlotTemplates,
    listRecurringBlockedTimes: mockListRecurringBlockedTimes,
    listBlockedTimes: mockListBlockedTimes,
    getBusinessHours: mockGetBusinessHours,
    listMyWaitlist: mockListMyWaitlist,
  }),
}))

// 管理タブ（TabPanel value=2）配下の EmergencyClosureForm が実網羅通信を試みないよう最小スタブ化する
// （TabPanels は非 lazy のため isAdmin/isAdminOrDeputy=true では実マウントされる）。
vi.mock('~/composables/useEmergencyClosureApi', () => ({
  useEmergencyClosureApi: () => ({
    resolveTeamId: vi.fn().mockResolvedValue(null),
    previewClosure: vi.fn().mockResolvedValue({ data: [] }),
    sendClosure: vi.fn().mockResolvedValue({ data: {} }),
    listClosures: vi.fn().mockResolvedValue({ data: [] }),
  }),
}))

/** useRoleAccess のロールを動的に切り替えるための可変オブジェクト（AC-6/AC-7 で admin=true に上書きする）。 */
const roleOverride = {
  isAdmin: false,
  isAdminOrDeputy: false,
  roleName: 'MEMBER' as string | null,
  /** /me/permissions の permissions（CMP-261225-0240: 副管理者の MANAGE_RESERVATIONS の有無）。 */
  permissions: [] as string[],
  /** 権限の取得に失敗したか（CMP-261225-0240 AC-10: 失敗は権限なしとして表示する）。 */
  roleLoadFailed: false,
  /** /me/permissions の canManageReservations（BE の門と同じ値。旧 BE は返さない＝undefined）。 */
  canManageReservations: undefined as boolean | undefined,
}

mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(roleOverride.isAdmin),
  isAdminOrDeputy: ref(roleOverride.isAdminOrDeputy),
  isScopeAdmin: ref(roleOverride.roleName === 'ADMIN'),
  isMember: ref(true),
  roleName: ref(roleOverride.roleName),
  permissions: ref([...roleOverride.permissions]),
  roleResolved: ref(true),
  roleLoadFailed: ref(roleOverride.roleLoadFailed),
  canManageReservationsFromApi: ref(roleOverride.canManageReservations ?? null),
  loading: ref(false),
  loadPermissions: vi.fn().mockResolvedValue(
    roleOverride.roleLoadFailed ? { ok: false, error: new Error('load failed') } : { ok: true },
  ),
}))

mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn(), close: vi.fn() }))

const activeLine = { id: 10, meta: { name: 'テスト予約対象', isActive: true } }
const availableSlot = {
  id: 100,
  status: { slotStatus: 'AVAILABLE' },
  basic: { slotDate: '2026-07-10', startTime: '09:00', endTime: '10:00' },
}

beforeEach(() => {
  mockGetReservationSettings.mockReset()
  mockGetLines.mockReset()
  mockGetSlots.mockReset()
  mockGetSlotGrid.mockReset()
  mockGetMenus.mockReset()
  mockListMyReservations.mockReset()
  mockCreateReservation.mockReset()
  mockGetSlotTemplates.mockReset()
  mockListRecurringBlockedTimes.mockReset()
  mockListBlockedTimes.mockReset()
  mockGetBusinessHours.mockReset()
  mockListMyWaitlist.mockReset()
  localStorage.clear()

  mockGetReservationSettings.mockResolvedValue({ data: { allowPublicReservation: true } })
  mockGetLines.mockResolvedValue({ data: [activeLine] })
  mockGetSlots.mockResolvedValue({ data: [availableSlot] })
  mockGetSlotGrid.mockResolvedValue({ data: { days: [] } })
  mockGetMenus.mockResolvedValue({ data: [] })
  mockListMyReservations.mockResolvedValue({ data: [] })
  // 既定は枠テンプレ・定期予約不可とも0件（badge検証テストのみ個別に上書きする）。
  mockGetSlotTemplates.mockResolvedValue({ data: { templates: [], meta: { totalTemplates: 0, limit: 500 } } })
  mockListRecurringBlockedTimes.mockResolvedValue({ data: [] })
  mockListBlockedTimes.mockResolvedValue({ data: [] })
  mockGetBusinessHours.mockResolvedValue({ data: [] })
  // 自分がどの枠のキャンセル待ちにも登録していない既定状態（空配列が自然な初期値）。
  mockListMyWaitlist.mockResolvedValue({ data: [] })

  // 既定は非管理者（MEMBER）。admin タブ構成を検証するテストのみ個別に上書きする。
  roleOverride.isAdmin = false
  roleOverride.isAdminOrDeputy = false
  roleOverride.roleName = 'MEMBER'
  roleOverride.permissions = []
  roleOverride.roleLoadFailed = false
  roleOverride.canManageReservations = undefined
})

describe('TeamReservationsPanel.vue 予約直後の再読込結線', () => {
  it('AC-6: URLのlist指定から自分の予約タブを復元する', async () => {
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug', managementView: false },
      // コンポーネント単体ではページのauth middlewareを経由せず、query復元を検査する。
      route: '/?tab=list',
    })
    await flushPromises()

    expect(wrapper.findAll('[role="tab"]')[1]!.attributes('aria-selected')).toBe('true')
  })

  it('独立管理ページのtimezoneを古いshellより優先し変更も反映する', async () => {
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug', teamTimezone: 'Europe/Berlin' },
    })
    await flushPromises()

    expect(wrapper.findComponent(SlotMatrixPicker).props('teamTimezone')).toBe('Europe/Berlin')
    expect(wrapper.findComponent(ReservationUnavailabilityManager).props('teamTimezone')).toBe('Europe/Berlin')

    await wrapper.setProps({ teamTimezone: 'Pacific/Honolulu' })
    expect(wrapper.findComponent(SlotMatrixPicker).props('teamTimezone')).toBe('Pacific/Honolulu')
    expect(wrapper.findComponent(ReservationUnavailabilityManager).props('teamTimezone')).toBe('Pacific/Honolulu')
  })

  it('SlotMatrixPickerへTeamShellContextのタイムゾーンを渡す', async () => {
    mockGetReservationSettings.mockResolvedValue({ data: { allowPublicReservation: true } })
    mockGetLines.mockResolvedValue({ data: [activeLine] })
    mockGetMenus.mockResolvedValue({ data: [] })
    mockGetSlotGrid.mockResolvedValue({ data: { days: [] } })
    mockListMyWaitlist.mockResolvedValue({ data: [] })

    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug', managementView: false },
    })
    await flushPromises()

    expect(wrapper.findComponent(SlotMatrixPicker).props('teamTimezone')).toBe('America/New_York')
  })

  it('ReservationUnavailabilityManagerへteam timezoneを渡す', async () => {
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'

    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug', managementView: true },
    })
    await flushPromises()

    const manager = wrapper.findComponent(ReservationUnavailabilityManager)
    expect(manager.exists()).toBe(true)
    expect(manager.props('teamTimezone')).toBe('America/New_York')
  })

  it('ReservationUnavailabilityManager取得rangeはteam timezoneの日付を使う', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-08-13T02:00:00.000Z'))
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'

    await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug', managementView: true },
    })
    await flushPromises()

    expect(mockListBlockedTimes).toHaveBeenCalledWith('team-slug', {
      from: '2026-08-12',
      to: '2027-08-12',
    })
    vi.useRealTimers()
  })

  it('AC-1/2: ReservationForm の reserved emit で枠(SlotMatrixPicker)・一覧(ReservationList)が再読込される', async () => {
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    // mount 直後の初回読込回数（マトリックスは週レンジ・呼称ロード等で複数回呼びうるため
    // 絶対値ではなく「emit 前後の差分」で判定する）。
    const gridCallsBefore = mockGetSlotGrid.mock.calls.length
    const listCallsBefore = mockListMyReservations.mock.calls.length
    expect(gridCallsBefore).toBeGreaterThan(0)
    expect(listCallsBefore).toBeGreaterThan(0)

    // ReservationForm は常時 DOM 上に存在する（v-model:visible で開閉するのみ）。
    // 実際のダイアログ操作（Teleport 経由）を介さず、結線対象のイベントを直接発火して
    // 「reserved を受けたら再読込が走る」という結線契約そのものを検証する。
    const form = wrapper.findComponent(ReservationForm)
    expect(form.exists()).toBe(true)
    await form.vm.$emit('reserved')
    await flushPromises()

    // emit 後にそれぞれ最低1回追加で呼ばれていること = @reserved が正しく結線され
    // 枠(SlotMatrixPicker)・一覧(ReservationList)の再読込がトリガーされたことの証跡。
    expect(mockGetSlotGrid.mock.calls.length).toBeGreaterThan(gridCallsBefore)
    expect(mockListMyReservations.mock.calls.length).toBeGreaterThan(listCallsBefore)
  })

  it('AC-3（旧表示撤去）: 予約タブの枠表示は SlotMatrixPicker 一本で、表示切替 UI も表示選好の localStorage 書き込みも存在しない', async () => {
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    expect(wrapper.findComponent(SlotMatrixPicker).exists()).toBe(true)
    // マトリックスは from/to のレンジ呼びでグリッドAPIを叩く（機能C の date 単日呼びとは別経路）
    expect(mockGetSlotGrid).toHaveBeenCalled()
    // 旧リスト表示（SlotPicker）の単日枠API（getSlots）はもう呼ばれない
    expect(mockGetSlots).not.toHaveBeenCalled()
    // 表示切替 SelectButton は撤去済み（選択肢が1つしか残らない切替UIは無意味なため）
    expect(wrapper.findComponent({ name: 'SelectButton' }).exists()).toBe(false)
    // 表示選好の localStorage キーも撤去済み（書き込みが発生しないこと）
    expect(localStorage.getItem('mannschaft.reservation.bookDisplayMode')).toBeNull()
  })

  it('AC-4（F03.4.4）: SlotMatrixPicker の reserved emit で一覧(ReservationList)が再読込される', async () => {
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const listCallsBefore = mockListMyReservations.mock.calls.length
    expect(listCallsBefore).toBeGreaterThan(0)

    const matrix = wrapper.findComponent(SlotMatrixPicker)
    expect(matrix.exists()).toBe(true)
    await matrix.vm.$emit('reserved')
    await flushPromises()

    expect(mockListMyReservations.mock.calls.length).toBeGreaterThan(listCallsBefore)
  })

  it('AC-5: ReservationList の changed emit で枠(SlotMatrixPicker)の再読込が発火する（一覧→枠表示の逆方向結線）', async () => {
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const gridCallsBefore = mockGetSlotGrid.mock.calls.length
    expect(gridCallsBefore).toBeGreaterThan(0)

    // ReservationList は TabPanels 非 lazy のため一覧タブが非アクティブでも実マウント済み。
    const list = wrapper.findComponent(ReservationList)
    expect(list.exists()).toBe(true)
    await list.vm.$emit('changed')
    await flushPromises()

    expect(mockGetSlotGrid.mock.calls.length).toBeGreaterThan(gridCallsBefore)
  })

  it('AC-6（UX改善5点の5）: 非管理者（MEMBER）はタブが「予約する」「自分の予約」の2つのみで、ラベルは自分の予約', async () => {
    // beforeEach 既定（isAdmin=false, isAdminOrDeputy=false, roleName=MEMBER）のまま
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs).toHaveLength(2)
    expect(tabs[0]!.text()).toBe('Book')
    expect(tabs[1]!.text()).toBe('My Reservations')
  })

  it('AC-6b: SUPPORTER も非管理者側としてタブが2つのみ', async () => {
    roleOverride.isAdmin = false
    roleOverride.isAdminOrDeputy = false
    roleOverride.roleName = 'SUPPORTER'
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs).toHaveLength(2)
    expect(tabs[1]!.text()).toBe('My Reservations')
  })

  it('AC-7（UX改善5点の5・認可挙動不変の確認）: 管理者はタブが4つ（予約する/予約一覧/予約対象の管理/緊急休業）で不変', async () => {
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs).toHaveLength(4)
    expect(tabs[0]!.text()).toBe('Book')
    // 管理者/副管理者（mode=team）はラベル改名の対象外で従来の「予約一覧」のまま
    expect(tabs[1]!.text()).toBe('Reservations')
    // F03.4.5 §5.2: 呼称の動的差し込み。resourceNameType 未設定（DEFAULT）は
    // 従来どおり「Bookable Item」相当のフォールバックのため、テキストは実質不変。
    expect(tabs[2]!.text()).toBe('Bookable Item Management')
    expect(tabs[3]!.text()).toBe('Emergency closure')
  })

  it('管理者がメンバー表示へ切り替えた場合は予約と自分の予約だけを表示する', async () => {
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug', managementView: false },
    })
    await flushPromises()

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs).toHaveLength(2)
    expect(tabs[0]!.text()).toBe('Book')
    expect(tabs[1]!.text()).toBe('My Reservations')

    const list = wrapper.findComponent(ReservationList)
    expect(list.props('mode')).toBe('mine')
    expect(list.props('canManage')).toBe(false)
    expect(wrapper.findComponent(LineManager).exists()).toBe(false)
  })

  it('管理タブを開いた状態でメンバー表示へ切り替えた場合は予約タブへ戻る', async () => {
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug', managementView: true },
    })
    await flushPromises()

    await wrapper.findAll('[role="tab"]')[2]!.trigger('click')
    await wrapper.setProps({ managementView: false })
    await flushPromises()

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs).toHaveLength(2)
    expect([undefined, 'book'], 'URLは予約タブの明示値または未指定の既定値である').toContain(wrapper.vm.$route.query.tab)
    expect(wrapper.findComponent({ name: 'Tabs' }).props('value'), '親のmodelは予約タブである').toBe(0)
    expect(tabs[0]!.attributes('aria-selected')).toBe('true')
  })

  it('予約画面には別機能のイベント導線を表示しない', async () => {
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="reservation-event-link"]').exists()).toBe(false)
  })

  it('AC-8（旧表示撤去に伴う置換・UX改善5点の3）: タブ往復（予約する→予約一覧→予約する）でマトリックスは破棄されず再mountしない', async () => {
    // 旧 AC-8 は「表示切替（マトリックス↔リスト）で KeepAlive により破棄されない」ことを検証していたが、
    // 表示切替 UI ごと撤去したため前提が消滅した。状態保持という観点そのものは、TabPanels 非 lazy による
    // 「タブ往復でも破棄されない」（＝スクロール位置・取得済みデータが維持される）で引き継ぐ。
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    expect(wrapper.findComponent(SlotMatrixPicker).exists()).toBe(true)
    // getMenus は SlotMatrixPicker の onMounted のみが呼ぶ → 再mountの検出器として使う
    const menusCallsBefore = mockGetMenus.mock.calls.length
    expect(menusCallsBefore).toBeGreaterThan(0)

    const tabs = wrapper.findAll('[role="tab"]')
    await tabs[1]!.trigger('click')
    await flushPromises()
    await tabs[0]!.trigger('click')
    await flushPromises()

    // 破棄されていない証跡: 再mountなら onMounted の loadMenus が再実行されるはずだが、増えていない
    expect(wrapper.findComponent(SlotMatrixPicker).exists()).toBe(true)
    expect(mockGetMenus.mock.calls.length).toBe(menusCallsBefore)
    // 表示保持＝skeleton へ切り替わらない（loading を立て直さない）
    expect(wrapper.findComponent(SlotMatrixPicker).findAllComponents({ name: 'Skeleton' })).toHaveLength(0)
  })

  it('AC-FE11（F03.4.5 W2-1第二隊の番人）: 管理タブは①営業時間→②予約対象→③メニュー→④週間スケジュール→⑤例外日カレンダー→⑥詳細設定（個別の枠を手動管理）の順で構成される', async () => {
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    // テスト環境の既定ロケールは en（写経元 WeeklyScheduleManager.spec.ts と同じ前提）。
    // F03.4.5 §5.2 により②予約対象の badge とタブ2ラベルが同一文言（"Bookable Item Management"）に
    // なったため、badge を件数サフィックス付きの文字列で特定してタブ位置と誤認しないようにする。
    const cardKeys = wrapper.findAll('[data-testid^="management-card-"]')
      .map(card => card.attributes('data-testid'))
    expect(cardKeys).toEqual([
      'management-card-business_hours',
      'management-card-lines',
      'management-card-menus',
      'management-card-weekly_schedule',
      'management-card-exception_day',
      'management-card-advanced',
    ])
  })

  it('AC-BADGE1（検分指摘・軽4）: 週間スケジュールの件数バッジは枠テンプレ＋定期予約不可ルールの合算になる（定期不可のみ登録時に(0)と誤表示しない）', async () => {
    // 旧実装は `templateCount = slotTemplateManagerRef.value?.items?.length`（枠テンプレのみ参照）だったため、
    // 定期予約不可枠だけ登録したチームで実データがあるのにバッジが (0) と表示され利用者を欺いていた。
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'
    // 枠テンプレは0件のまま、定期予約不可ルールのみ2件登録済みのチームを再現する。
    mockGetSlotTemplates.mockResolvedValue({ data: { templates: [], meta: { totalTemplates: 0, limit: 500 } } })
    mockListRecurringBlockedTimes.mockResolvedValue({
      data: [
        { id: 'rule-1', teamId: 10, lineId: null, lineName: null, dayOfWeek: 'TUE', startTime: '19:00:00', endTime: '20:00:00', reason: 'Training', isPublic: false, isActive: true },
        { id: 'rule-2', teamId: 10, lineId: null, lineName: null, dayOfWeek: 'WED', startTime: '09:00:00', endTime: '12:00:00', reason: 'Cleaning', isPublic: true, isActive: true },
      ],
    })

    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    // 新しいラベル（枠テンプレ限定の「Weekly Templates」ではなく、両方を包含する「Weekly schedule」）に
    // 合算件数(2)が乗ること。旧実装なら templates.length=0 のため "(0)" になっていたはずの箇所。
    const weeklyCard = wrapper.find('[data-testid="management-card-weekly_schedule"]')
    expect(weeklyCard.text(), 'テンプレ0件・定期不可2件でカードに合算値2が出ること').toContain('2')
    expect(weeklyCard.text()).not.toContain('0')
  })

  /** CMP-261225-0240: 副管理者は MANAGE_RESERVATIONS の有無で出し分ける（ADMIN と同じ操作か、呼び方の設定だけか）。 */
  function asDeputy(permissions: string[]) {
    roleOverride.isAdmin = false
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'DEPUTY_ADMIN'
    roleOverride.permissions = permissions
  }

  const DEPUTY_HINT_EN = 'you can only change what bookable items are called'

  it('AC-10（CMP-261225-0240）: 権限のない DEPUTY_ADMIN には緊急休業タブを出さず、予約一覧は自分の予約だけにする', async () => {
    asDeputy([])
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const tabs = wrapper.findAll('[role="tab"]')
    // 予約する / 自分の予約 / 予約対象（呼び方の設定のみ）。緊急休業タブは出さない
    expect(tabs.map(tab => tab.text())).toEqual(['Book', 'My Reservations', 'Bookable Item Management'])
    expect(wrapper.text()).not.toContain('Emergency closure')

    const list = wrapper.findComponent(ReservationList)
    expect(list.props('mode')).toBe('mine')
    expect(list.props('canManage')).toBe(false)
    expect(mockListMyReservations).toHaveBeenCalled()
  })

  it('AC-10（CMP-261225-0240）: 権限のない DEPUTY_ADMIN の予約対象タブは、呼び方の設定と新しい案内文だけになる', async () => {
    asDeputy([])
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const resourceNameSettings = wrapper.findComponent(ReservationResourceNameSettings)
    expect(resourceNameSettings.exists()).toBe(true)
    expect(resourceNameSettings.props('disabled')).toBe(false)
    // ライン・メニュー・枠の管理と詳細設定は描画しない
    expect(wrapper.findComponent(LineManager).exists()).toBe(false)
    expect(wrapper.findComponent(MenuManager).exists()).toBe(false)
    expect(wrapper.findComponent(SlotManager).exists()).toBe(false)
    expect(wrapper.findComponent(WeeklyScheduleManager).exists()).toBe(false)
    expect(wrapper.findComponent(EmergencyClosureForm).exists()).toBe(false)
    expect(wrapper.findAll('[data-testid^="management-card-"]')).toHaveLength(0)
    // 新しい案内文: 権限がないこと・管理者が権限グループで『予約の管理』を付与する必要があることを伝える
    const hint = wrapper.find('[data-testid="reservation-deputy-hint"]')
    expect(hint.exists()).toBe(true)
    expect(hint.text()).toContain(DEPUTY_HINT_EN)
    expect(hint.text()).toContain('Manage reservations')
  })

  it('AC-10（CMP-261225-0240）: MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN には ADMIN と同じ操作を出し、案内文は出さない', async () => {
    asDeputy(['MANAGE_RESERVATIONS'])
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs.map(tab => tab.text())).toEqual(['Book', 'Reservations', 'Bookable Item Management', 'Emergency closure'])
    const list = wrapper.findComponent(ReservationList)
    expect(list.props('mode')).toBe('team')
    expect(list.props('canManage')).toBe(true)
    expect(wrapper.findComponent(LineManager).exists()).toBe(true)
    expect(wrapper.findComponent(MenuManager).exists()).toBe(true)
    expect(wrapper.findComponent(SlotManager).exists()).toBe(true)
    expect(wrapper.findComponent(WeeklyScheduleManager).exists()).toBe(true)
    expect(wrapper.findComponent(EmergencyClosureForm).exists()).toBe(true)
    expect(wrapper.findComponent(SlotMatrixPicker).props('canManageReservation')).toBe(true)
    // 詳細設定（公開・ポリシー・予約不可・通知先）も ADMIN と同じく編集できる（Q2）
    expect(wrapper.findComponent(ReservationUnavailabilityManager).props('disabled')).toBe(false)
    expect(wrapper.find('[data-testid="reservation-deputy-hint"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(DEPUTY_HINT_EN)
  })

  it('AC-10（CMP-261225-0240）: 権限のない DEPUTY_ADMIN は URL の tab=closure を予約タブへ戻し、tab=manage は呼び方の設定を開く', async () => {
    asDeputy([])
    const closure = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
      route: '/?tab=closure',
    })
    await flushPromises()
    expect(closure.findComponent({ name: 'Tabs' }).props('value')).toBe(0)
    expect(closure.findComponent(EmergencyClosureForm).exists()).toBe(false)

    const manage = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
      route: '/?tab=manage',
    })
    await flushPromises()
    expect(manage.findComponent({ name: 'Tabs' }).props('value')).toBe(2)
    expect(manage.findAll('[role="tab"]')[2]!.attributes('aria-selected')).toBe('true')
  })

  it('AC-10（CMP-261225-0240）: 管理者レンズのメンバー表示（managementView=false）では、権限のない DEPUTY_ADMIN にも予約対象タブを出さない', async () => {
    asDeputy([])
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug', managementView: false },
    })
    await flushPromises()

    expect(wrapper.findAll('[role="tab"]').map(tab => tab.text())).toEqual(['Book', 'My Reservations'])
    expect(wrapper.findComponent(ReservationResourceNameSettings).exists()).toBe(false)
    expect(wrapper.find('[data-testid="reservation-deputy-hint"]').exists()).toBe(false)
  })

  it('AC-10（CMP-261225-0240 Q3）: BE の門の値 canManageReservations=false なら ADMIN でも管理タブを出さない', async () => {
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'
    roleOverride.canManageReservations = false
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    expect(wrapper.findAll('[role="tab"]').map(tab => tab.text())).toEqual(['Book', 'My Reservations'])
    expect(wrapper.findComponent(ReservationList).props('mode')).toBe('mine')
    expect(wrapper.findComponent(LineManager).exists()).toBe(false)
  })

  it('AC-10（CMP-261225-0240）: 権限の取得に失敗したら、権限なしとして管理タブを出さない', async () => {
    asDeputy(['MANAGE_RESERVATIONS'])
    roleOverride.roleLoadFailed = true
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs.map(tab => tab.text())).toEqual(['Book', 'My Reservations'])
    expect(wrapper.findComponent(ReservationList).props('mode')).toBe('mine')
    expect(wrapper.findComponent(LineManager).exists()).toBe(false)
  })

  it('AC-DEPUTY-3: ADMIN は従来どおり②タブでライン管理＋呼称設定の両方が編集可（回帰確認）', async () => {
    roleOverride.isAdmin = true
    roleOverride.isAdminOrDeputy = true
    roleOverride.roleName = 'ADMIN'
    const wrapper = await mountSuspended(TeamReservationsPanel, {
      props: { teamId: 'team-slug' },
    })
    await flushPromises()

    // ADMIN はライン管理・呼称設定の両方が存在し、呼称は編集可（disabled=false）
    expect(wrapper.findComponent(LineManager).exists()).toBe(true)
    const resourceNameSettings = wrapper.findComponent(ReservationResourceNameSettings)
    expect(resourceNameSettings.exists()).toBe(true)
    expect(resourceNameSettings.props('disabled')).toBe(false)
    // ADMIN には副管理者向け注意文は出さない（DEPUTY 専用ビューではないため）
    expect(wrapper.find('[data-testid="reservation-deputy-hint"]').exists()).toBe(false)
  })
})
