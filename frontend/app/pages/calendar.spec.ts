// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { computed, ref } from 'vue'
import Page from './calendar.vue'
import DashboardErrorState from '~/components/DashboardErrorState.vue'

// 先行リリース A4-2: 範囲外（振り返り）の出し分けはこの spec の関心外なので、開放側に固定する。
mockNuxtImport('useExtendedScopeOpen', () => () => ({ value: true }))

// 先行リリース A4-2: 導線の出し分け（閉鎖状態）はこの spec の関心外なので、常に出せる側に固定する。
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: () => state.available,
  filterAvailable: <T>(items: readonly T[]) => [...items],
}))

// ページ・取得失敗表示は実物。カレンダー取得 composable と通信境界だけ差し替える。
const state = vi.hoisted(() => ({
  push: vi.fn(),
  available: true,
  refresh: vi.fn(),
  initialize: vi.fn().mockResolvedValue(true),
  getMyGantt: vi.fn(),
  getPersonalGantt: vi.fn(),
  captureQuiet: vi.fn(),
}))
const todosFailed = ref(false)
const layersFailed = ref(false)
const loadError = ref(false)
const loading = ref(false)
const calendarLoading = ref(false)

vi.mock('~/composables/useMyCalendarData', () => ({
  PERSONAL_KEY: 'personal',
  layerKey: (type: string, id: number) => `${type}:${id}`,
  useMyCalendarData: () => ({
    currentYear: ref(2026),
    currentMonth: ref(11),
    loading,
    calendarLoading,
    loadError,
    refresh: state.refresh,
    onPrevMonth: vi.fn(),
    onNextMonth: vi.fn(),
    goToToday: vi.fn(),
    navigateTo: vi.fn(),
    extendedEvents: ref([]),
    todosFailed,
    layersFailed,
    layers: ref([]),
    availableScopes: computed(() => []),
    allScopeOptions: computed(() => []),
    selectedScopes: ref(new Set<string>()),
    filteredEvents: computed(() => []),
    toggleScope: vi.fn(),
    initialize: state.initialize,
    view: ref('month'),
    setLayerColor: vi.fn(),
    resetLayerColor: vi.fn(),
  }),
}))
// dayjs の timezone プラグインは Nuxt プラグインで登録されるため、単体では今日の日付だけ固定する。
vi.mock('~/utils/calendarWeek', async (importOriginal) => ({
  ...(await importOriginal<typeof import('~/utils/calendarWeek')>()),
  todayInTimezone: () => '2026-11-21',
}))
// 予定詳細のボタンの権限判定（/me/permissions の取得）はこの spec の関心外（calendar.detail-access.spec.ts）。
vi.mock('~/composables/schedule/useScheduleDetailAccess', () => ({
  useScheduleDetailAccess: () => computed(() => ({
    canAdminister: false, canEdit: false, canDelete: false, canManageCommentSettings: false,
  })),
}))
mockNuxtImport('definePageMeta', () => () => undefined)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useRouter', () => () => ({ push: state.push, replace: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ query: { tab: 'calendar' }, params: {} }))
mockNuxtImport('useScheduleApi', () => () => ({}))
mockNuxtImport('useTodoGantt', () => () => ({
  getMyGanttTodos: state.getMyGantt,
  getPersonalGanttTodos: state.getPersonalGantt,
  getGanttTodos: state.getMyGantt,
}))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: state.captureQuiet }))

const reflectionKind = ref('REFLECTION_RECALL')
let wrapper: VueWrapper | undefined
function renderPage(): VueWrapper {
  wrapper = mount(Page, {
    global: {
      components: { DashboardErrorState },
      stubs: {
        PageLoading: true,
        PageHeader: { template: '<header><slot name="actions" /></header>' },
        DashboardWidgetCard: { template: '<div><slot /></div>' },
        Button: {
          props: ['label'],
          emits: ['click'],
          template: '<button v-bind="$attrs" @click="$emit(\'click\')">{{ label }}</button>',
        },
        CalendarGrid: true,
        CalendarWeekGrid: true,
        ScheduleMobileListView: {
          emits: ['open'],
          template: `<button data-testid="open-reflection" @click="$emit('open', { isReflection: true, referenceUuid: 'u-1', referenceKind: kind })">open</button>`,
          data: () => ({ kind: reflectionKind.value }),
        },
        ScheduleEventForm: true,
        CalendarGuideModal: true,
        EventDetailPanel: true,
        HiddenLayerNotice: true,
        CalendarLayerChips: true,
        TodoGanttView: true,
        Message: { template: '<div><slot /></div>' },
        Dialog: true,
        Select: true,
        Skeleton: true,
      },
    },
  })
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  todosFailed.value = false
  layersFailed.value = false
  loadError.value = false
  loading.value = false
  calendarLoading.value = false
  state.available = true
  reflectionKind.value = 'REFLECTION_RECALL'
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('マイカレンダー: 予定の取得失敗', () => {
  it('取得失敗のとき、予定の無いカレンダーに見せず取得失敗の表示を出す', async () => {
    loadError.value = true
    renderPage()
    await flushPromises()

    expect(wrapper!.find('[data-testid="calendar-load-error-state"]').exists()).toBe(true)
    // カレンダー本体（月グリッドを含む領域）は隠れている
    const body = wrapper!.get('[data-testid="calendar-body"]')
    expect(body.attributes('style')).toContain('display: none')
  })

  it('予定も取得できない間は部分失敗の案内を出さず、レイヤーも再取得する', async () => {
    loadError.value = todosFailed.value = layersFailed.value = true
    renderPage()
    await flushPromises()
    expect(wrapper!.text()).not.toContain('schedule.todo_load_error.detail')
    expect(wrapper!.text()).not.toContain('schedule.calendar.layer.loadError.detail')

    state.initialize.mockClear()
    await wrapper!.get('[data-testid="calendar-load-error-state-retry"]').trigger('click')
    expect(state.initialize).toHaveBeenCalledTimes(1)
    expect(state.refresh).not.toHaveBeenCalled()
  })

  it('予定だけ取得できた場合はTODOとレイヤーの部分失敗を引き続き案内する', async () => {
    todosFailed.value = layersFailed.value = true
    renderPage()
    await flushPromises()
    expect(wrapper!.text()).toContain('schedule.todo_load_error.detail')
    expect(wrapper!.text()).toContain('schedule.calendar.layer.loadError.detail')
  })

  it('取得に成功しているときはカレンダー本体が隠れない', async () => {
    renderPage()
    await flushPromises()

    expect(wrapper!.get('[data-testid="calendar-body"]').attributes('style') ?? '').not.toContain('display: none')
  })

  it('再試行中は取得失敗の表示を出し続けず、読み込み中表示にする', async () => {
    loadError.value = true
    calendarLoading.value = true
    renderPage()
    await flushPromises()

    expect(wrapper!.find('[data-testid="calendar-load-error-state"]').exists()).toBe(false)
    expect(wrapper!.find('[data-testid="calendar-retrying"]').exists()).toBe(true)
    expect(wrapper!.get('[data-testid="calendar-body"]').attributes('style')).toContain('display: none')
  })

  it('再試行を押すと予定を再取得する', async () => {
    loadError.value = true
    renderPage()
    await flushPromises()

    await wrapper!.get('[data-testid="calendar-load-error-state-retry"]').trigger('click')
    expect(state.refresh).toHaveBeenCalledTimes(1)
  })

  it('取得に成功しているときは取得失敗の表示を出さない', async () => {
    renderPage()
    await flushPromises()

    expect(wrapper!.find('[data-testid="calendar-load-error-state"]').exists()).toBe(false)
  })
})

// 先行リリース A4-2: 振り返りの印は遷移先が出せるときだけ遷移する（範囲外）。ページは月移動の `navigateTo` を
// composable から受けているので、Nuxt の navigateTo と取り違えず router.push で遷移することも固める。
describe('マイカレンダー: 振り返りの印のクリック', () => {
  const cases = [
    ['REFLECTION_RECALL', '/reflections/recall?entry=u-1'],
    ['REFLECTION_PRE_EXAM', '/reflections/themes/u-1'],
    ['REFLECTION_ENTRY', '/reflections/entries/u-1'],
  ] as const

  it.each(cases)('%s: 遷移先が出せるなら router.push で遷移する', async (kind, to) => {
    reflectionKind.value = kind
    renderPage()
    await flushPromises()
    await wrapper!.get('[data-testid="open-reflection"]').trigger('click')
    expect(state.push).toHaveBeenCalledWith(to)
  })

  it.each(cases)('%s: 遷移先が出せない（閉鎖中）なら遷移しない', async (kind) => {
    reflectionKind.value = kind
    state.available = false
    renderPage()
    await flushPromises()
    await wrapper!.get('[data-testid="open-reflection"]').trigger('click')
    expect(state.push).not.toHaveBeenCalled()
  })
})
