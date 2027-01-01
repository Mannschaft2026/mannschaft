import { defineComponent, h } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import CalendarPage from '~/pages/calendar.vue'

// 先行リリース A4-2: 範囲外（振り返り）の出し分けはこの spec の関心外なので、開放側に固定する。
mockNuxtImport('useExtendedScopeOpen', () => () => ({ value: true }))

/**
 * F03.19 統合カレンダービュー Wave 2-b の AC-11 回帰テスト。
 *
 * 背景（検分指摘 [1]）: `pages/calendar.vue` の `watch(createScopeKey, ...)` が
 * 依然として `selectedScopes`（表示中のレイヤーチップの選択状態）を上書きしていた。
 * AC-11: 「作成スコープ Select を『個人』から任意のチームへ変更しても、表示中のレイヤー
 * チップの選択状態が一切変化しない」（§5.4/§9）。
 *
 * `selectedScopes` は script setup のクロージャ内にあり外部から直接参照できないため、
 * DOM 上のレイヤーチップの選択状態を通じて間接的に検証する。
 *
 * 【F03.19 W2-d2 での契約変更】レイヤーチップは `CalendarLayerChips` へ移り、選択状態は
 * **`aria-pressed`** が正本になった（旧実装の `border-primary` / `border-surface-300` という
 * CSS クラスは、チップがレイヤー色でインラインに塗られるようになったため存在しない）。
 * 検証手段だけを移し、検証している事実（どのチップが選択されているか）は変えていない。
 */

const scheduleApiMock = {
  listPersonalSchedules: vi.fn(),
  getCalendarRange: vi.fn(),
  getMyScheduleDetail: vi.fn(),
  getSchedule: vi.fn(),
  deleteSchedule: vi.fn(),
  deletePersonalSchedule: vi.fn(),
  getMyCalendarLayers: vi.fn(),
  updateMyCalendarLayer: vi.fn(),
}
/**
 * CMP-260901-1247: チップの表示切替は hidden を PATCH で保存する。応答は「直近のレイヤー一覧の
 * 該当行に、送った hidden を反映した1件」（実 BE の §4.4 応答と同じ形）を返す。
 */
function echoLayerPatch() {
  scheduleApiMock.updateMyCalendarLayer.mockImplementation(
    async (scopeType: string, scopeId: number, body: { hidden?: boolean }) => {
      const latest = await scheduleApiMock.getMyCalendarLayers.mock.results.at(-1)?.value as
        { data: Array<{ scopeType: string, scopeId: number }> }
      const row = latest.data.find(l => l.scopeType === scopeType && l.scopeId === scopeId)
      return { data: { ...row, hidden: body.hidden } }
    },
  )
}
echoLayerPatch()
const ganttApiMock = {
  getMyCalendarTodos: vi.fn(),
  getPersonalGanttTodos: vi.fn(),
  getGanttTodos: vi.fn(),
}
const notificationMock = { success: vi.fn(), error: vi.fn(), warn: vi.fn() }

vi.mock('~/composables/useScheduleApi', () => ({ useScheduleApi: () => scheduleApiMock }))
vi.mock('~/composables/useTodoGantt', () => ({ useTodoGantt: () => ganttApiMock }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMock }))

/**
 * F03.19 W2-a: loadLayers() は作成スコープ選択（availableScopes）の slug 解決に
 * team/organization ストア（useTeamStore/useOrganizationStore）を使う。
 *
 * `mountSuspended` は実 Nuxt アプリ（@pinia/nuxt 経由）の Pinia インスタンスを使う。
 * テスト側で `setActivePinia(createPinia())` して作ったストアはそれとは別物になり、
 * `useTeamStore().myTeams = [...]` で事前投入しても mount 後のコンポーネント側からは
 * 見えない（空のまま）。既存の `useAuthStore` 差し替え例（feature-gate.global.spec.ts）に
 * 倣い、auto-import 自体を `mockNuxtImport` で差し替える。
 */
const teamStoreStub = { myTeams: [] as Array<{ id: number, slug: string, name: string, nickname1: string | null, iconUrl: string | null, role: string, template: string, memberCount: number }>, fetchMyTeams: vi.fn() }
const orgStoreStub = { myOrganizations: [] as Array<{ id: number, slug: string, name: string }>, fetchMyOrganizations: vi.fn() }
mockNuxtImport('useTeamStore', () => () => teamStoreStub)
mockNuxtImport('useOrganizationStore', () => () => orgStoreStub)

/**
 * F03.19 §6.5 週ビューのスタブ。ページ側の関心は「切り替わること」と「同じ予定集合が
 * 再取得なしで渡ること」なので、受け取った props を DOM に出すだけにする。
 */
const CalendarWeekGridStub = defineComponent({
  name: 'CalendarWeekGrid',
  props: { weekStart: String, events: { type: Array, default: () => [] } },
  emits: ['prevWeek', 'nextWeek', 'eventClick', 'reflectionClick', 'today'],
  setup(props) {
    return () => h('div', {
      'data-testid': 'calendar-week-grid-stub',
      'data-week-start': props.weekStart,
      'data-event-count': String(props.events.length),
    })
  },
})

/**
 * `DashboardWidgetCard: true`（既定スタブ）は default スロットを描画しないため、カード内部に
 * 置かれたビュー切替ボタン・カレンダー本体を見るテストではこちらを渡す。
 */
const DashboardWidgetCardSlotStub = defineComponent({
  name: 'DashboardWidgetCard',
  setup(_props, { slots }) {
    return () => h('div', { 'data-testid': 'widget-card' }, slots.default?.())
  },
})

const CalendarGridStub = defineComponent({
  name: 'CalendarGrid',
  props: { year: Number, month: Number, events: Array },
  emits: ['prevMonth', 'nextMonth', 'dateClick', 'eventClick', 'reflectionClick', 'today'],
  setup() {
    return () => h('div', { 'data-testid': 'calendar-grid-stub' })
  },
})

// PrimeVue Select の軽量スタブ。作成スコープ Select の値変更を素の <select> で再現する。
const SelectStub = defineComponent({
  name: 'Select',
  props: {
    modelValue: String,
    options: { type: Array, default: () => [] },
    optionLabel: String,
    optionValue: String,
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h(
        'select',
        {
          'data-testid': 'create-scope-select',
          value: props.modelValue,
          onChange: (e: Event) => emit('update:modelValue', (e.target as HTMLSelectElement).value),
        },
        (props.options as Array<Record<string, unknown>>).map(opt =>
          h('option', { value: opt[props.optionValue as string] as string }, String(opt[props.optionLabel as string])),
        ),
      )
  },
})

const emptyPersonal = { data: [] }
const emptyTodos = { data: [] }

// F03.19 W2-a: 作成スコープ・レイヤーチップは GET /me/calendar-layers 由来。
// scopeId は数値、slug は別経路（team ストア）から補われる（useMyCalendarData.ts 参照）。
const layersFixture = [
  { scopeType: 'PERSONAL', scopeId: 0, scopeName: '個人', scopeNameKey: 'schedule.calendar.layer.personal', scopeIconUrl: null, color: '#059669', colorSource: 'LAYER_AUTO', hidden: false },
  { scopeType: 'TEAM', scopeId: 1, scopeName: 'チームA', scopeNameKey: null, scopeIconUrl: null, color: '#2563eb', colorSource: 'LAYER_AUTO', hidden: false },
]

function presetTeamStore() {
  teamStoreStub.myTeams = [
    { id: 1, slug: 't1', name: 'チームA', nickname1: null, iconUrl: null, role: 'MEMBER', template: 'default', memberCount: 1 },
  ]
  teamStoreStub.fetchMyTeams.mockReset().mockResolvedValue(undefined)
  orgStoreStub.myOrganizations = []
  orgStoreStub.fetchMyOrganizations.mockReset().mockResolvedValue(undefined)
}

function teamCalendarEntry() {
  return {
    id: 5,
    scheduleId: 5,
    content: { title: 'チーム予定', eventType: 'SCHEDULE', status: 'PUBLISHED' },
    time: { startAt: '2026-07-10T10:00:00+09:00', endAt: '2026-07-10T11:00:00+09:00', allDay: false },
    // F03.19 W2-a: scope.scopeId はレイヤーAPIと同じ数値スコープID（文字列化）。
    // slug（画面URL・詳細API用）は別フィールド scopeSlug で渡す（useMyCalendarData.ts 参照）。
    // これを合わせないと、このイベントの eventLayerKey（'TEAM:1'）がレイヤー一覧のキーと
    // 一致せず「フォールバックチップ」として別枠に複製表示されてしまう。
    scope: { scopeType: 'TEAM', scopeId: '1', scopeSlug: 't1', scopeName: 'チームA', scopeIconUrl: null },
    myAttendanceStatus: 'UNDECIDED',
  }
}

async function mountCalendarPage(extraStubs: Record<string, unknown> = {}) {
  const wrapper = await mountSuspended(CalendarPage, {
    global: {
      stubs: {
        CalendarGrid: CalendarGridStub,
        CalendarWeekGrid: CalendarWeekGridStub,
        Select: SelectStub,
        Button: true,
        DashboardWidgetCard: true,
        SectionCard: true,
        DashboardEmptyState: true,
        Message: true,
        Skeleton: true,
        ProgressSpinner: true,
        MultiSelect: true,
        ScheduleEventForm: true,
        EventDetailPanel: true,
        CalendarGuideModal: true,
        TodoGanttView: true,
        // F03.19 §6.8（Wave 3-c）: モバイル用リストは常に DOM 上に存在する（CSS の md:hidden で
        // 出し分けるだけで jsdom 上は非表示にならない）。既存 AC-11 系テストのボタン探索
        // （wrapper.findAll('button')）に無関係な要素が混ざらないようスタブ化する。
        ScheduleMobileListView: true,
        ...extraStubs,
      },
    },
  })
  await flushPromises()
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('pages/calendar.vue: AC-11 作成スコープと表示フィルタの分離', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    // useMyCalendarData の scopeFilter は localStorage に永続化される。jsdom の localStorage は
    // テストファイル内で使い回されるため、前のテストの選択状態が漏れて初期状態が狂わないよう
    // 各テストの開始時に必ずクリアする。
    localStorage.clear()
    scheduleApiMock.listPersonalSchedules.mockReset().mockResolvedValue(emptyPersonal)
    scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({ data: [teamCalendarEntry()] })
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: layersFixture })
    ganttApiMock.getMyCalendarTodos.mockReset().mockResolvedValue(emptyTodos)
    presetTeamStore()
  })

  it('AC-11: 作成スコープ Select を「個人」からチームへ変更しても、表示中のレイヤーチップの選択状態が変化しない', async () => {
    const wrapper = await mountCalendarPage()

    // 初期状態: 個人・チームA の両チップが選択済み（allScopeOptions 初期化ロジックにより全選択）
    const chipFor = (label: string) =>
      wrapper.findAll('button').find(b => b.text() === label)

    const teamChipBefore = chipFor('チームA')
    expect(teamChipBefore).toBeTruthy()
    expect(teamChipBefore!.attributes('aria-pressed')).toBe('true')

    // ユーザーがチームAのレイヤーチップを非表示にする（表示フィルタから外す）
    await teamChipBefore!.trigger('click')
    await wrapper.vm.$nextTick()

    const teamChipAfterToggle = chipFor('チームA')!
    expect(teamChipAfterToggle.attributes('aria-pressed')).toBe('false')
    expect(teamChipAfterToggle.attributes('style')).toContain('background-color: transparent')

    // 作成スコープ Select を「個人」からチームAへ変更する
    const select = wrapper.get('[data-testid="create-scope-select"]')
    await select.setValue('TEAM:t1')
    await wrapper.vm.$nextTick()

    // AC-11: 表示中のレイヤーチップの選択状態（チームAが非選択のまま）は一切変化しない
    const teamChipAfterScopeChange = chipFor('チームA')!
    expect(teamChipAfterScopeChange.attributes('aria-pressed')).toBe('false')
    expect(teamChipAfterScopeChange.attributes('style')).toContain('background-color: transparent')

    // 個人チップも変化しない（選択されたまま）。
    // F03.19 W2-a との統合修繕: 個人レイヤーの表示名は本戦役から `schedule.calendar.layer.personal`
    // 経由の翻訳になった（旧実装は '個人' 直書き）。テスト環境の既定ロケールは en のため 'Personal'。
    const personalChip = chipFor('Personal')!
    expect(personalChip.attributes('aria-pressed')).toBe('true')
  })
})

/**
 * AC-11b（§5.4）回帰テスト。
 *
 * 背景（マスター裁定により本 task に追加）: AC-11 の結合切りにより作成スコープを変えても
 * 表示フィルタは変わらなくなった。その結果、作成先のレイヤーが表示フィルタで非表示のまま
 * 予定を作成すると、作った予定が何の説明も無く現れないという新たな不具合が起こりうる。
 * この案内（「作成先のレイヤーが非表示です」＋「表示する」ボタン）が正しく機能することを検証する。
 */
describe('pages/calendar.vue: AC-11b 作成先レイヤー非表示時の案内', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    scheduleApiMock.listPersonalSchedules.mockReset().mockResolvedValue(emptyPersonal)
    scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({ data: [teamCalendarEntry()] })
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: layersFixture })
    ganttApiMock.getMyCalendarTodos.mockReset().mockResolvedValue(emptyTodos)
    presetTeamStore()
  })

  it('AC-11b: 作成先レイヤーが非表示のまま予定を作成すると案内が出て、押すとそのレイヤーだけ選択状態になる', async () => {
    const wrapper = await mountCalendarPage()
    const chipFor = (label: string) =>
      wrapper.findAll('button').find(b => b.text() === label)

    // チームAのレイヤーチップを非表示にする
    await chipFor('チームA')!.trigger('click')
    await wrapper.vm.$nextTick()
    expect(chipFor('チームA')!.attributes('aria-pressed')).toBe('false')

    // 作成スコープをチームAへ変更してから保存する
    const select = wrapper.get('[data-testid="create-scope-select"]')
    await select.setValue('TEAM:t1')
    await wrapper.vm.$nextTick()

    // 案内はまだ出ていない（保存前）
    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(false)

    // 作成フォームの保存完了を模擬する（実際に保存されたスコープを saved の引数で渡す）
    const createForm = wrapper.findComponent({ name: 'ScheduleEventForm' })
    expect(createForm.exists()).toBe(true)
    createForm.vm.$emit('saved', { isPersonal: false, scopeType: 'team', scopeId: 't1' })
    await flushPromises()
    await wrapper.vm.$nextTick()

    // 案内が現れる。表示フィルタはまだ書き換わっていない（P2: 押すまで変えない）
    const notice = wrapper.get('[data-testid="hidden-layer-notice"]')
    expect(notice.text()).toContain('チームA')
    expect(chipFor('チームA')!.attributes('aria-pressed')).toBe('false')

    // 「表示する」ボタンを押すと、そのレイヤーだけが選択状態になる
    await wrapper.get('[data-testid="hidden-layer-show-button"]').trigger('click')
    await wrapper.vm.$nextTick()

    expect(chipFor('チームA')!.attributes('aria-pressed')).toBe('true')
    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(false)
  })

  it('AC-11b: 作成先レイヤーが既に表示されている場合は案内を出さない', async () => {
    const wrapper = await mountCalendarPage()

    // 初期状態は個人・チームAとも表示済み。個人スコープで保存する
    const createForm = wrapper.findComponent({ name: 'ScheduleEventForm' })
    createForm.vm.$emit('saved', { isPersonal: true, scopeType: 'team', scopeId: '' })
    await flushPromises()
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(false)
  })

  // [P2是正・検分三巡目] ページ上部の作成スコープ Select（selectedCreateScope）と、
  // ScheduleEventForm 内で実際に選ばれ保存されたスコープが食い違う状態を再現する。
  // 以前は上部の値だけを見ていたため、この経路では案内が一切出なかった（無言で消える）。
  it('[P2回帰] 上部は「個人」のまま、フォーム内で非表示のチームを選んで保存すると、そのチームの案内が出る', async () => {
    const wrapper = await mountCalendarPage()
    const chipFor = (label: string) =>
      wrapper.findAll('button').find(b => b.text() === label)

    // チームAのレイヤーチップを非表示にする
    await chipFor('チームA')!.trigger('click')
    await wrapper.vm.$nextTick()
    expect(chipFor('チームA')!.attributes('aria-pressed')).toBe('false')

    // 作成スコープ Select は「個人」のまま変更しない（上部とフォーム内の食い違いを作る）
    expect(wrapper.get<HTMLSelectElement>('[data-testid="create-scope-select"]').element.value).toBe('personal')

    // フォーム内でチームAへ変更して保存した、という結果を saved の引数で再現する
    const createForm = wrapper.findComponent({ name: 'ScheduleEventForm' })
    createForm.vm.$emit('saved', { isPersonal: false, scopeType: 'team', scopeId: 't1' })
    await flushPromises()
    await wrapper.vm.$nextTick()

    // 上部が「個人」のままでも、実際に保存されたチームAの案内が出る（無言で消えない）
    const notice = wrapper.get('[data-testid="hidden-layer-notice"]')
    expect(notice.text()).toContain('チームA')
  })

  // [P3是正・検分三巡目] 案内が出た後、ユーザーが自分でレイヤーチップから表示に戻した場合、
  // 「表示する」ボタンを押していなくても案内は消える（既に見えているのに「見えません」と
  // 言い続けない）。
  it('[P3回帰] 案内が出た後にレイヤーチップで自分で表示に戻すと、案内は自動的に消える', async () => {
    const wrapper = await mountCalendarPage()
    const chipFor = (label: string) =>
      wrapper.findAll('button').find(b => b.text() === label)

    await chipFor('チームA')!.trigger('click')
    await wrapper.vm.$nextTick()

    const createForm = wrapper.findComponent({ name: 'ScheduleEventForm' })
    createForm.vm.$emit('saved', { isPersonal: false, scopeType: 'team', scopeId: 't1' })
    await flushPromises()
    await wrapper.vm.$nextTick()

    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(true)

    // 「表示する」ボタンではなく、レイヤーチップを自分でクリックして表示に戻す
    await chipFor('チームA')!.trigger('click')
    await wrapper.vm.$nextTick()

    expect(chipFor('チームA')!.attributes('aria-pressed')).toBe('true')
    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(false)
  })

  // [P2回帰・検分四巡目] 案内が消えた後（＝対象キーが破棄された後）、同じレイヤーを再び
  // 非表示にしても、何も保存していないのに古い案内が「ゾンビ」として復活してはならない。
  // 前回の修正は computed で表示可否を導出するだけで、対象キー自体（hiddenLayerNoticeScopeKey）
  // を破棄していなかったため、この経路で再現していた。
  it('[P2回帰・ゾンビ案内] 表示に戻した後に再び非表示にしても、保存操作なしで案内は復活しない', async () => {
    const wrapper = await mountCalendarPage()
    const chipFor = (label: string) =>
      wrapper.findAll('button').find(b => b.text() === label)

    // チームAを非表示にしてから作成 → 案内が出る
    await chipFor('チームA')!.trigger('click')
    await wrapper.vm.$nextTick()

    const createForm = wrapper.findComponent({ name: 'ScheduleEventForm' })
    createForm.vm.$emit('saved', { isPersonal: false, scopeType: 'team', scopeId: 't1' })
    await flushPromises()
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(true)

    // 手で表示に戻す（案内は消える）
    await chipFor('チームA')!.trigger('click')
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(false)

    // 再びチームAを非表示にする（保存操作は一切していない）
    await chipFor('チームA')!.trigger('click')
    await wrapper.vm.$nextTick()

    // 案内が復活してはならない（対象キー自体が破棄されているはず）
    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(false)
  })

  /**
   * [P2是正・Codex検分] `savedScopeFilterKey()` が「表示名（label）」でスコープを
   * 突き合わせていたため、`TeamEntity` にチーム名の一意制約が無いこと（一意制約なし。
   * `TeamEntity.java` 参照）と噛み合わさり、同名の別チームに複数所属していると
   * 常に**先頭のチーム**の状態を見てしまっていた（誤対応）。
   *
   * このテストは「チームB」という同名チームが2つ（id=10・id=20）ある状態を再現し、
   * **2つ目（id=20）** を作成先に選んだ場合でも、1つ目（id=10）ではなく正しく
   * 2つ目のレイヤーが判定・表示切り替えされることを検証する。名前が一意という
   * 前提のテストデータでは検出できないため、意図的に同名の2チームを用意している。
   */
  it('[P2回帰・同名チーム] 同名の別チームが複数所属にあっても、実際に保存された方（2つ目）のレイヤーで判定される', async () => {
    const sameNameLayers = [
      { scopeType: 'PERSONAL', scopeId: 0, scopeName: '個人', scopeNameKey: 'schedule.calendar.layer.personal', scopeIconUrl: null, color: '#059669', colorSource: 'LAYER_AUTO', hidden: false },
      { scopeType: 'TEAM', scopeId: 10, scopeName: 'チームB', scopeNameKey: null, scopeIconUrl: null, color: '#2563eb', colorSource: 'LAYER_AUTO', hidden: false },
      { scopeType: 'TEAM', scopeId: 20, scopeName: 'チームB', scopeNameKey: null, scopeIconUrl: null, color: '#dc2626', colorSource: 'LAYER_AUTO', hidden: false },
    ]
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: sameNameLayers })
    scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({ data: [] })
    teamStoreStub.myTeams = [
      { id: 10, slug: 'team-b-first', name: 'チームB', nickname1: null, iconUrl: null, role: 'MEMBER', template: 'default', memberCount: 1 },
      { id: 20, slug: 'team-b-second', name: 'チームB', nickname1: null, iconUrl: null, role: 'MEMBER', template: 'default', memberCount: 1 },
    ]

    const wrapper = await mountCalendarPage()
    // 「チームB」ラベルのチップは2枚存在する（1枚目=id10, 2枚目=id20。allScopeOptions は
    // layers.value の並び順＝レイヤーAPI応答順をそのまま反映するため、この順序で決め打ちできる）。
    // CMP-260901-1247 以降はモバイル側にも同じチップ列があるため、デスクトップ側に絞って数える。
    const chipsFor = (label: string) => wrapper.get('[data-testid="calendar-desktop-layers"]')
      .findAll('button').filter(b => b.text() === label)
    const chips = chipsFor('チームB')
    expect(chips).toHaveLength(2)
    const [firstTeamChip, secondTeamChip] = chips

    // 2つ目（id20）のチップだけを非表示にする。1つ目（id10）は表示したままにしておく
    // （もし誤って1つ目を判定してしまうバグが復活すれば、1つ目は既に表示済みのため
    // 「案内が出ない」という形で検出できる）。
    await secondTeamChip!.trigger('click')
    await wrapper.vm.$nextTick()
    expect(firstTeamChip!.attributes('aria-pressed')).toBe('true')
    expect(secondTeamChip!.attributes('aria-pressed')).toBe('false')

    // 作成スコープ Select で2つ目のチーム（slug=team-b-second）を選ぶ
    const select = wrapper.get('[data-testid="create-scope-select"]')
    await select.setValue('TEAM:team-b-second')
    await wrapper.vm.$nextTick()

    // 実際に2つ目のスコープへ保存された、という結果を saved の引数で再現する
    const createForm = wrapper.findComponent({ name: 'ScheduleEventForm' })
    createForm.vm.$emit('saved', { isPersonal: false, scopeType: 'team', scopeId: 'team-b-second' })
    await flushPromises()
    await wrapper.vm.$nextTick()

    // 案内が出ること（＝2つ目が非表示だと正しく判定できている。表示名だけで
    // 突き合わせる旧実装は常に1つ目＝表示済みを見てしまい、ここで案内が出ない誤りになる）
    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(true)

    // 「表示する」を押すと、2つ目のチップだけが表示状態になる（1つ目は最初から表示のまま不変）
    await wrapper.get('[data-testid="hidden-layer-show-button"]').trigger('click')
    await wrapper.vm.$nextTick()

    const chipsAfter = chipsFor('チームB')
    expect(chipsAfter[0]!.attributes('aria-pressed')).toBe('true')
    expect(chipsAfter[1]!.attributes('aria-pressed')).toBe('true')
    expect(wrapper.find('[data-testid="hidden-layer-notice"]').exists()).toBe(false)
  })
})

/**
 * F03.19 §6.5 / AC-13: 月ビューと週ビューの切替。
 *
 * 「切替でネットワークリクエストが発生しない」ことが本 AC の核心なので、切替の前後で
 * API モックの呼び出し回数が一切増えないことを検証する（レイヤー選択の保持も同時に見る）。
 */
describe('pages/calendar.vue: AC-13 月/週ビュー切替', () => {
  /** 表示中の月（=今月）に必ず入る日付。取得範囲は今月の6週グリッドで決まるため。 */
  function thisMonthEntry() {
    const now = new Date()
    const pad = (n: number) => String(n).padStart(2, '0')
    const day = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`
    return {
      id: 5,
      scheduleId: 5,
      content: { title: 'チーム予定', eventType: 'SCHEDULE', status: 'PUBLISHED' },
      time: { startAt: `${day}T10:00:00+09:00`, endAt: `${day}T11:00:00+09:00`, allDay: false },
      scope: { scopeType: 'TEAM', scopeId: '1', scopeSlug: 't1', scopeName: 'チームA', scopeIconUrl: null },
      myAttendanceStatus: 'UNDECIDED',
    }
  }

  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    scheduleApiMock.listPersonalSchedules.mockReset().mockResolvedValue(emptyPersonal)
    scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({ data: [thisMonthEntry()] })
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: layersFixture })
    ganttApiMock.getMyCalendarTodos.mockReset().mockResolvedValue(emptyTodos)
    presetTeamStore()
  })

  it('AC-13: 週へ切り替えても同じ予定集合が渡り、レイヤー選択が保持され、再取得が起きない', async () => {
    const wrapper = await mountCalendarPage({ DashboardWidgetCard: DashboardWidgetCardSlotStub })

    const monthGrid = wrapper.getComponent(CalendarGridStub)
    const eventsInMonth = monthGrid.props('events') as unknown[]
    expect(eventsInMonth.length).toBe(1)

    const callsBefore = {
      personal: scheduleApiMock.listPersonalSchedules.mock.calls.length,
      range: scheduleApiMock.getCalendarRange.mock.calls.length,
      todos: ganttApiMock.getMyCalendarTodos.mock.calls.length,
      layers: scheduleApiMock.getMyCalendarLayers.mock.calls.length,
    }
    expect(callsBefore.range).toBeGreaterThan(0)

    await wrapper.get('[data-testid="calendar-view-week"]').trigger('click')
    await flushPromises()
    await wrapper.vm.$nextTick()

    // 週ビューへ切り替わり、月ビューは消える
    expect(wrapper.find('[data-testid="calendar-week-grid-stub"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="calendar-grid-stub"]').exists()).toBe(false)

    // 同じ予定集合がそのまま渡る（束ね直すだけ）
    const weekGrid = wrapper.getComponent(CalendarWeekGridStub)
    expect(weekGrid.props('events')).toEqual(eventsInMonth)
    // 週の起点は日曜
    const weekStart = weekGrid.props('weekStart') as string
    expect(new Date(`${weekStart}T00:00:00Z`).getUTCDay()).toBe(0)

    // AC-13: ビュー切替でネットワークリクエストは1本も増えない
    expect(scheduleApiMock.listPersonalSchedules.mock.calls.length).toBe(callsBefore.personal)
    expect(scheduleApiMock.getCalendarRange.mock.calls.length).toBe(callsBefore.range)
    expect(ganttApiMock.getMyCalendarTodos.mock.calls.length).toBe(callsBefore.todos)
    expect(scheduleApiMock.getMyCalendarLayers.mock.calls.length).toBe(callsBefore.layers)

    // レイヤー選択（チップの選択状態）も保持される
    const teamChip = wrapper.findAll('button').find(b => b.text() === 'チームA')!
    expect(teamChip.attributes('aria-pressed')).toBe('true')

    // 月へ戻しても再取得しない
    await wrapper.get('[data-testid="calendar-view-month"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="calendar-grid-stub"]').exists()).toBe(true)
    expect(scheduleApiMock.getCalendarRange.mock.calls.length).toBe(callsBefore.range)
  })

  it('AC-13c: localStorage に view=week が残っていれば週ビューで復帰する', async () => {
    localStorage.setItem('mannschaft:calendar:layerState', JSON.stringify({
      version: 2, selected: ['PERSONAL:0', 'TEAM:1'], view: 'week', knownFallbackKeys: [],
    }))
    const wrapper = await mountCalendarPage({ DashboardWidgetCard: DashboardWidgetCardSlotStub })
    expect(wrapper.find('[data-testid="calendar-week-grid-stub"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="calendar-grid-stub"]').exists()).toBe(false)
  })
})

/**
 * F03.19 §6.6.5 / AC-22c: 週ビューの `rangeSelect` と作成ダイアログの結線。
 *
 * 週ビュー・月ビューのスタブから明示的にイベントを発火させ、作成ダイアログ
 * （ScheduleEventForm）へ渡る props を検証する。
 */
const RangeSelectWeekGridStub = defineComponent({
  name: 'CalendarWeekGrid',
  props: {
    weekStart: String,
    events: { type: Array, default: () => [] },
    createScopeColor: { type: String, default: undefined },
  },
  emits: ['prevWeek', 'nextWeek', 'eventClick', 'reflectionClick', 'today', 'rangeSelect'],
  setup(props, { emit }) {
    return () => h('div', {
      'data-testid': 'calendar-week-grid-stub',
      'data-create-scope-color': props.createScopeColor ?? '',
    }, [
      h('button', {
        'data-testid': 'emit-range-select',
        'onClick': () => emit('rangeSelect', '2026-07-10T09:00:00+09:00', '2026-07-10T10:30:00+09:00'),
      }, 'range'),
    ])
  },
})

const DateClickGridStub = defineComponent({
  name: 'CalendarGrid',
  props: { year: Number, month: Number, events: Array },
  emits: ['prevMonth', 'nextMonth', 'dateClick', 'eventClick', 'reflectionClick', 'today'],
  setup(_props, { emit }) {
    return () => h('div', { 'data-testid': 'calendar-grid-stub' }, [
      h('button', { 'data-testid': 'emit-date-click', 'onClick': () => emit('dateClick', '2026-07-15') }, 'date'),
    ])
  },
})

describe('pages/calendar.vue: 週ビューのグリッド選択と作成ダイアログの結線（F03.19 §6.6.5）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    scheduleApiMock.listPersonalSchedules.mockReset().mockResolvedValue(emptyPersonal)
    scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({ data: [teamCalendarEntry()] })
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: layersFixture })
    ganttApiMock.getMyCalendarTodos.mockReset().mockResolvedValue(emptyTodos)
    presetTeamStore()
  })

  /** PrimeVue Button の軽量スタブ。label をテキストとして描画し、クリックで実 DOM の click を出す。 */
  const LabeledButtonStub = defineComponent({
    name: 'Button',
    props: { label: String, icon: String, size: String, text: Boolean, severity: String },
    emits: ['click'],
    setup(props, { emit }) {
      return () => h('button', { type: 'button', onClick: (e: Event) => emit('click', e) }, props.label ?? props.icon ?? '')
    },
  })

  async function mountWithRangeSelect() {
    return mountCalendarPage({
      DashboardWidgetCard: DashboardWidgetCardSlotStub,
      CalendarWeekGrid: RangeSelectWeekGridStub,
      CalendarGrid: DateClickGridStub,
    })
  }

  async function toWeekView(wrapper: Awaited<ReturnType<typeof mountCalendarPage>>) {
    await wrapper.get('[data-testid="calendar-view-week"]').trigger('click')
    await flushPromises()
    await wrapper.vm.$nextTick()
  }

  it('rangeSelect を受けると作成ダイアログへ initialStartAt / initialEndAt が渡る', async () => {
    const wrapper = await mountWithRangeSelect()
    await toWeekView(wrapper)

    await wrapper.get('[data-testid="emit-range-select"]').trigger('click')
    await flushPromises()

    const form = wrapper.findComponent({ name: 'ScheduleEventForm' })
    expect(form.props('visible')).toBe(true)
    expect(form.props('initialStartAt')).toBe('2026-07-10T09:00:00+09:00')
    expect(form.props('initialEndAt')).toBe('2026-07-10T10:30:00+09:00')
  }, 60000)

  it('AC-22c: 週ビューでドラッグした直後に月ビューの日付をクリックすると、時刻が漏れない', async () => {
    const wrapper = await mountWithRangeSelect()
    await toWeekView(wrapper)

    await wrapper.get('[data-testid="emit-range-select"]').trigger('click')
    await flushPromises()
    const form = wrapper.findComponent({ name: 'ScheduleEventForm' })
    expect(form.props('initialStartAt')).toBe('2026-07-10T09:00:00+09:00')

    // 月ビューへ戻して日付セルをクリックする（既存導線）
    await wrapper.get('[data-testid="calendar-view-month"]').trigger('click')
    await flushPromises()
    await wrapper.get('[data-testid="emit-date-click"]').trigger('click')
    await flushPromises()

    expect(form.props('initialDate')).toBe('2026-07-15')
    expect(form.props('initialStartAt')).toBeUndefined()
    expect(form.props('initialEndAt')).toBeUndefined()
  }, 60000)

  it('AC-22c: 範囲選択のあと「予定を追加」ボタンで開くと、時刻プリセットが漏れない', async () => {
    const wrapper = await mountCalendarPage({
      DashboardWidgetCard: DashboardWidgetCardSlotStub,
      CalendarWeekGrid: RangeSelectWeekGridStub,
      CalendarGrid: DateClickGridStub,
      Button: LabeledButtonStub,
    })
    await toWeekView(wrapper)

    // まず範囲選択で実際に値を入れる（値が入っていない状態から undefined を確かめても
    // 何も検証したことにならないため、ここで「漏れうる状態」を必ず作る）。
    await wrapper.get('[data-testid="emit-range-select"]').trigger('click')
    await flushPromises()
    const form = wrapper.findComponent({ name: 'ScheduleEventForm' })
    expect(form.props('initialStartAt')).toBe('2026-07-10T09:00:00+09:00')
    expect(form.props('initialEndAt')).toBe('2026-07-10T10:30:00+09:00')

    // 保存またはキャンセルでダイアログを閉じる
    form.vm.$emit('update:visible', false)
    await flushPromises()

    // 「予定を追加」ボタン（日付クリックとは別の入口）から開き直す
    // テスト環境の i18n は en を解決するため両方の表記を許容する（t('schedule.event_add')）。
    const addButton = wrapper.findAll('button').find(b => b.text() === 'Add event' || b.text() === '予定を追加')
    expect(addButton).toBeTruthy()
    await addButton!.trigger('click')
    await flushPromises()

    expect(form.props('visible')).toBe(true)
    expect(form.props('initialStartAt')).toBeUndefined()
    expect(form.props('initialEndAt')).toBeUndefined()
  }, 60000)

  it('§6.6.6: 週ビューへ渡すハイライト色は作成スコープのレイヤー色である', async () => {
    const wrapper = await mountWithRangeSelect()
    await toWeekView(wrapper)

    // 既定の作成スコープは「個人」= PERSONAL:0 のレイヤー色
    expect(wrapper.get('[data-testid="calendar-week-grid-stub"]').attributes('data-create-scope-color'))
      .toBe('#059669')

    // 作成スコープをチームAへ変えると、チームAのレイヤー色になる（表示フィルタは参照しない）
    await wrapper.get('[data-testid="create-scope-select"]').setValue('TEAM:t1')
    await flushPromises()
    await wrapper.vm.$nextTick()
    expect(wrapper.get('[data-testid="calendar-week-grid-stub"]').attributes('data-create-scope-color'))
      .toBe('#2563eb')
  }, 60000)
})

describe('pages/calendar.vue: モバイル予定詳細', () => {
  const MobileListOpenStub = defineComponent({
    name: 'ScheduleMobileListView',
    emits: ['open'],
    setup(_props, { emit }) {
      return () => h('button', {
        'data-testid': 'open-mobile-event',
        onClick: () => emit('open', { id: 5, isPersonal: false }),
      }, '予定を開く')
    },
  })

  const DialogSlotStub = defineComponent({
    name: 'Dialog',
    props: { visible: Boolean, header: String },
    setup(props, { slots }) {
      return () => props.visible
        ? h('section', { 'data-testid': 'mobile-detail-dialog' }, slots.default?.())
        : null
    },
  })

  const EventDetailStub = defineComponent({
    name: 'EventDetailPanel',
    props: { event: { type: Object, required: true } },
    setup(props) {
      return () => h('div', { 'data-testid': 'mobile-detail-title' }, String(props.event.title))
    },
  })

  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    vi.stubGlobal('matchMedia', vi.fn().mockReturnValue({
      matches: true,
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    }))
    scheduleApiMock.listPersonalSchedules.mockReset().mockResolvedValue(emptyPersonal)
    scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({ data: [teamCalendarEntry()] })
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: layersFixture })
    scheduleApiMock.getSchedule.mockReset().mockResolvedValue({
      data: {
        id: 5,
        content: { title: 'モバイル予定', description: null, location: null },
        time: { startAt: '2026-07-10T10:00:00+09:00', endAt: '2026-07-10T11:00:00+09:00', allDay: false },
        status: { status: 'PUBLISHED' },
        audit: { createdByDisplayName: '管理者' },
      },
    })
    ganttApiMock.getMyCalendarTodos.mockReset().mockResolvedValue(emptyTodos)
    presetTeamStore()
  })

  it('一覧の予定を押すとモバイル詳細Dialogを表示する', async () => {
    const wrapper = await mountCalendarPage({
      ScheduleMobileListView: MobileListOpenStub,
      Dialog: DialogSlotStub,
      EventDetailPanel: EventDetailStub,
    })

    await wrapper.get('[data-testid="open-mobile-event"]').trigger('click')
    await flushPromises()

    expect(scheduleApiMock.getSchedule).toHaveBeenCalledWith('team', 't1', 5)
    expect(wrapper.find('[data-testid="mobile-detail-dialog"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="mobile-detail-title"]').text()).toBe('モバイル予定')
  }, 60000)
})

/**
 * CMP-260901-1247（実機E2E D1）: スマホ幅（<768px）にもレイヤーチップを出す。
 *
 * 背景: レイヤーの非表示はサーバーに保存され端末間で共有される（#5280）。PC で非表示にした
 * レイヤーは、スマホで開いても非表示のまま一覧から除かれる。以前はモバイル側（md:hidden）に
 * CalendarLayerChips が無く、予定が黙って消えて「この期間に予定はありません」と出るだけで、
 * 戻す手段も注記も無かった。モバイル側にもチップ列と「非表示のレイヤーがある」旨の注記・
 * 「すべて表示」を置くことを検証する。
 */
describe('pages/calendar.vue: モバイルのレイヤーチップ（CMP-260901-1247）', () => {
  const hiddenTeamLayers = [
    layersFixture[0],
    { ...layersFixture[1], hidden: true },
  ]

  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    scheduleApiMock.listPersonalSchedules.mockReset().mockResolvedValue(emptyPersonal)
    scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({ data: [teamCalendarEntry()] })
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: hiddenTeamLayers })
    scheduleApiMock.updateMyCalendarLayer.mockReset()
    echoLayerPatch()
    ganttApiMock.getMyCalendarTodos.mockReset().mockResolvedValue(emptyTodos)
    presetTeamStore()
  })

  it('モバイル領域にレイヤーチップがあり、サーバー保存の非表示レイヤーは非選択で出る', async () => {
    const wrapper = await mountCalendarPage()
    const mobile = wrapper.get('[data-testid="calendar-mobile-layers"]')

    const teamChip = mobile.get('[data-testid="layer-chip-TEAM:1"]')
    expect(teamChip.attributes('aria-pressed')).toBe('false')
    expect(mobile.get('[data-testid="layer-chip-PERSONAL:0"]').attributes('aria-pressed')).toBe('true')
    // タップ対象 44px 以上（Tailwind の min-h-11 = 2.75rem）
    expect(teamChip.classes()).toContain('min-h-11')
  })

  it('非表示のレイヤーがあると件数つきの注記が出て、「すべて表示」で全レイヤーを表示に戻し保存する', async () => {
    const wrapper = await mountCalendarPage()

    const hint = wrapper.get('[data-testid="mobile-hidden-layers-hint"]')
    expect(hint.text()).toContain('1')

    await wrapper.get('[data-testid="mobile-show-all-layers"]').trigger('click')
    await flushPromises()

    const mobile = wrapper.get('[data-testid="calendar-mobile-layers"]')
    expect(mobile.get('[data-testid="layer-chip-TEAM:1"]').attributes('aria-pressed')).toBe('true')
    expect(scheduleApiMock.updateMyCalendarLayer).toHaveBeenCalledWith('TEAM', 1, { hidden: false })
    expect(wrapper.find('[data-testid="mobile-hidden-layers-hint"]').exists()).toBe(false)
  })

  it('モバイルのチップをタップすると表示に切り替わり、hidden=false を保存する', async () => {
    const wrapper = await mountCalendarPage()

    await wrapper.get('[data-testid="calendar-mobile-layers"]').get('[data-testid="layer-chip-TEAM:1"]').trigger('click')
    await flushPromises()

    const mobile = wrapper.get('[data-testid="calendar-mobile-layers"]')
    expect(mobile.get('[data-testid="layer-chip-TEAM:1"]').attributes('aria-pressed')).toBe('true')
    expect(scheduleApiMock.updateMyCalendarLayer).toHaveBeenCalledWith('TEAM', 1, { hidden: false })
  })

  it('全レイヤーが表示中なら注記は出さない', async () => {
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: layersFixture })
    const wrapper = await mountCalendarPage()

    expect(wrapper.find('[data-testid="calendar-mobile-layers"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="mobile-hidden-layers-hint"]').exists()).toBe(false)
  })
})

/** CMP-261230-1248: サポーターはチームの TODO を見られない（BE は 403）。再試行を促す取得失敗とは分けて伝える。 */
describe('pages/calendar.vue: ガントで見られないチームを選んだとき', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    scheduleApiMock.listPersonalSchedules.mockReset().mockResolvedValue(emptyPersonal)
    scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({ data: [teamCalendarEntry()] })
    scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: layersFixture })
    ganttApiMock.getMyCalendarTodos.mockReset().mockResolvedValue(emptyTodos)
    ganttApiMock.getPersonalGanttTodos.mockReset().mockResolvedValue({ data: [] })
    ganttApiMock.getGanttTodos.mockReset()
    presetTeamStore()
  })

  it.each([
    [403, true, 1],
    [500, false, 5],
  ])('%i のとき、所属メンバー専用の案内=%s（前後の月の先読みを含む要求数=%i）', async (status, denied, requests) => {
    ganttApiMock.getGanttTodos.mockRejectedValue(Object.assign(new Error(`HTTP ${status}`), { status, statusCode: status }))
    const wrapper = await mountCalendarPage({ DashboardWidgetCard: { template: '<div><slot /></div>' }, DashboardErrorState: true })
    const ganttTab = wrapper.findAll('button').find(b => b.html().includes('chart') || b.text().toLowerCase().includes('gantt'))
    await ganttTab!.trigger('click')
    await flushPromises()
    await wrapper.get('[data-testid="create-scope-select"]').setValue('TEAM:t1')
    await flushPromises()

    expect(wrapper.find('[data-testid="calendar-gantt-denied"]').exists()).toBe(denied)
    expect(wrapper.find('[testid="calendar-gantt-error-state"]').exists()).toBe(!denied)
    expect(ganttApiMock.getGanttTodos).toHaveBeenCalledTimes(requests)
  })
})
