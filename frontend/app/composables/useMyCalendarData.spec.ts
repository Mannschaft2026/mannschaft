import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h } from 'vue'

// 先行リリース A4-2: 振り返り（範囲外）は閉鎖中・未取得では出さない。既定は開放で、閉鎖側は専用ケースで切り替える。
const closure = vi.hoisted(() => ({ open: true }))
mockNuxtImport('useExtendedScopeOpen', () => () => ({
  get value() {
    return closure.open
  },
}))

/**
 * 色変更・自動色リセットが「チップだけでなく表示中の予定にも」即時反映されることを検証する
 * （F03.19 §10 のキャッシュ方針: 色変更直後に反映されない不整合を害と明記）。
 */

const updateMyCalendarLayer = vi.fn()
const deleteMyCalendarLayer = vi.fn()
const getMyCalendarLayers = vi.fn()
const getCalendarRange = vi.fn()
const listPersonalSchedules = vi.fn()
const getMyCalendarTodos = vi.fn()

vi.mock('~/composables/useScheduleApi', () => ({
  useScheduleApi: () => ({
    updateMyCalendarLayer,
    deleteMyCalendarLayer,
    getMyCalendarLayers,
    getCalendarRange,
    listPersonalSchedules,
  }),
}))
vi.mock('~/composables/useTodoGantt', () => ({
  useTodoGantt: () => ({ getMyCalendarTodos }),
}))
const handleApiError = vi.fn()
vi.mock('~/composables/useErrorHandler', () => ({
  useErrorHandler: () => ({ handleApiError }),
}))
vi.mock('~/composables/useErrorReport', () => ({
  useErrorReport: () => ({ captureQuiet: vi.fn() }),
}))
const notifyError = vi.fn()
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({ error: notifyError, success: vi.fn() }),
}))
vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({ currentUser: { id: 1 } }),
}))
vi.mock('~/stores/useTeamStore', () => ({
  useTeamStore: () => ({ myTeams: [{ id: 42, slug: 'aoba' }], fetchMyTeams: vi.fn() }),
}))
vi.mock('~/stores/useOrganizationStore', () => ({
  useOrganizationStore: () => ({ myOrganizations: [], fetchMyOrganizations: vi.fn() }),
}))

const { useMyCalendarData } = await import('./useMyCalendarData')

// 各テストが mountSuspended で Nuxt 環境を組み立てるため、既定の 5 秒では
// 他ファイルと同時に走らせたときに最初の1件が環境構築だけで超過する
// （単体実行では 4.5 秒、同時実行では超える）。テスト内容の遅さではないので
// 待ち時間だけを広げる。
vi.setConfig({ testTimeout: 60000 })

/** 表示月の中日。events の期間フィルタに確実に入る日時を作る。 */
function midMonth(): string {
  const now = new Date()
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-15T10:00:00`
}

// 期待値が既定値・パレット既定と偶然一致して偽の緑になるのを避けるため、
// 変更前後で明確に異なり、かつ FE 側のどのフォールバック定数とも重ならない色を選ぶ。
const OLD_COLOR = '#123456'
const NEW_COLOR = '#CA8A04'
const RESET_COLOR = '#0D9488'
const NEUTRAL = '#94A3B8'

function sharedEntry(color: string, colorSource: string) {
  const at = midMonth()
  return {
    id: 501,
    scheduleId: 501,
    content: { title: '練習', eventType: 'PRACTICE', status: 'SCHEDULED', color, colorSource },
    time: { startAt: at, endAt: at, allDay: false },
    scope: { scopeType: 'TEAM', scopeId: 42, scopeName: '青葉FC', scopeIconUrl: null, scopeSlug: 'aoba' },
    myAttendanceStatus: 'ATTEND',
  }
}

function teamLayer(color: string, colorSource: string) {
  return {
    scopeType: 'TEAM',
    scopeId: 42,
    scopeName: '青葉FC',
    scopeNameKey: null,
    scopeIconUrl: null,
    color,
    colorSource,
    hidden: false,
  }
}

function personalLayer(color: string) {
  return {
    scopeType: 'PERSONAL',
    scopeId: 0,
    scopeName: 'PERSONAL',
    scopeNameKey: 'schedule.calendar.layer.personal',
    scopeIconUrl: null,
    color,
    colorSource: 'LAYER_AUTO',
    hidden: false,
  }
}

/**
 * `useMyCalendarData` は `useI18n` を使うため setup コンテキストが要る。
 * ダミーコンポーネントの setup で呼び出し、その戻り値をテストへ渡す。
 */
async function boot() {
  let api: ReturnType<typeof useMyCalendarData> | null = null
  const Host = defineComponent({
    setup() {
      api = useMyCalendarData()
      return () => h('div')
    },
  })
  await mountSuspended(Host)
  const cal = api as unknown as ReturnType<typeof useMyCalendarData>
  await cal.initStorage()
  await cal.loadEvents()
  return cal
}

async function setup(entryColorSource = 'CATEGORY') {
  localStorage.clear()
  getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669'), teamLayer(OLD_COLOR, 'LAYER_AUTO')] })
  getCalendarRange.mockResolvedValue({ data: [sharedEntry(OLD_COLOR, entryColorSource)] })
  listPersonalSchedules.mockResolvedValue({ data: [] })
  getMyCalendarTodos.mockResolvedValue({ data: [] })
  return boot()
}

describe('レイヤー色変更の即時反映（§10・P2）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('色を変えると表示中の予定（filteredEvents）の色も同時に変わる', async () => {
    const cal = await setup()
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual([OLD_COLOR])

    updateMyCalendarLayer.mockResolvedValue({ data: teamLayer(NEW_COLOR, 'LAYER_USER') })
    const ok = await cal.setLayerColor('TEAM', 42, NEW_COLOR)

    expect(ok).toBe(true)
    // チップ側
    expect(cal.allScopeOptions.value.find(o => o.value === 'TEAM:42')?.color).toBe(NEW_COLOR)
    // 表示中の予定側（再取得・月移動・リロードを一切していない）
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual([NEW_COLOR])
    expect(getCalendarRange).toHaveBeenCalledTimes(1)
  })

  it('自動色へ戻すと、BE が再解決した色で表示中の予定も塗り替わる', async () => {
    const cal = await setup()
    updateMyCalendarLayer.mockResolvedValue({ data: teamLayer(NEW_COLOR, 'LAYER_USER') })
    await cal.setLayerColor('TEAM', 42, NEW_COLOR)
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual([NEW_COLOR])

    // リセット後の色は §3.4 の優先2〜4 で BE が決める。FE には作れないので取り直す。
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669'), teamLayer(RESET_COLOR, 'LAYER_AUTO')] })
    getCalendarRange.mockResolvedValue({ data: [sharedEntry(RESET_COLOR, 'LAYER_AUTO')] })

    const ok = await cal.resetLayerColor('TEAM', 42)

    expect(ok).toBe(true)
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual([RESET_COLOR])
    expect(cal.allScopeOptions.value.find(o => o.value === 'TEAM:42')?.color).toBe(RESET_COLOR)
  })

  it('レイヤー色の対象外（reflection）は塗り替えない（§3.4.1）', async () => {
    localStorage.clear()
    const at = midMonth()
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669')] })
    getCalendarRange.mockResolvedValue({
      data: [{
        id: null,
        scheduleId: null,
        content: {
          title: '振り返り', eventType: 'REFLECTION_RECALL', status: null,
          referenceUuid: 'u-1', referenceKind: 'REFLECTION_RECALL',
        },
        time: { startAt: at, endAt: at, allDay: true },
        scope: { scopeType: 'PERSONAL', scopeId: 0, scopeName: null, scopeIconUrl: null },
        myAttendanceStatus: 'NONE',
      }],
    })
    listPersonalSchedules.mockResolvedValue({ data: [] })
    getMyCalendarTodos.mockResolvedValue({ data: [] })
    const cal = await boot()
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual(['#f59e0b'])

    updateMyCalendarLayer.mockResolvedValue({ data: { ...personalLayer(NEW_COLOR), colorSource: 'LAYER_USER' } })
    await cal.setLayerColor('PERSONAL', 0, NEW_COLOR)

    // 想起予定の橙は「種別」の意味を担うため、個人レイヤーの色では塗り替えない
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual(['#f59e0b'])
  })
})

describe('自動色リセット時の再取得失敗（P2-③）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  /**
   * refresh() は例外を内部で捕らえて正常に解決するため、Promise.all の完了は
   * 「予定を取り直せた」ことを意味しない。失敗を検知して呼び出し元へ伝えられているか。
   */
  it('予定の再取得が失敗したら false を返し、ユーザーへ通知する', async () => {
    const cal = await setup()
    updateMyCalendarLayer.mockResolvedValue({ data: teamLayer(NEW_COLOR, 'LAYER_USER') })
    await cal.setLayerColor('TEAM', 42, NEW_COLOR)
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual([NEW_COLOR])

    // 設定の削除とレイヤー一覧の取り直しは成功するが、予定の再取得だけが落ちる。
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669'), teamLayer(RESET_COLOR, 'LAYER_AUTO')] })
    getCalendarRange.mockRejectedValue(new Error('boom'))
    notifyError.mockClear()

    const ok = await cal.resetLayerColor('TEAM', 42)

    expect(ok).toBe(false)
    expect(notifyError).toHaveBeenCalled()
  })

  /**
   * 「常に false を返す実装」でも上のテストは緑になるため、成功経路が true を返すことを
   * 同じファイルで押さえる（偽の緑よけ）。
   */
  it('再取得が成功する経路では true を返し、通知を出さない', async () => {
    const cal = await setup()
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669'), teamLayer(RESET_COLOR, 'LAYER_AUTO')] })
    getCalendarRange.mockResolvedValue({ data: [sharedEntry(RESET_COLOR, 'LAYER_AUTO')] })
    notifyError.mockClear()

    const ok = await cal.resetLayerColor('TEAM', 42)

    expect(ok).toBe(true)
    expect(notifyError).not.toHaveBeenCalled()
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual([RESET_COLOR])
  })

  it('レイヤー一覧の取り直しが失敗した場合も false を返す', async () => {
    const cal = await setup()
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    getMyCalendarLayers.mockRejectedValue(new Error('boom'))
    getCalendarRange.mockResolvedValue({ data: [sharedEntry(RESET_COLOR, 'LAYER_AUTO')] })
    notifyError.mockClear()

    const ok = await cal.resetLayerColor('TEAM', 42)

    expect(ok).toBe(false)
  })

  /** 色変更（PATCH のみで完結する経路）には同じ穴が無いことも押さえる。 */
  it('色変更は PATCH が成功すれば true・失敗すれば false を返す', async () => {
    const cal = await setup()
    updateMyCalendarLayer.mockResolvedValue({ data: teamLayer(NEW_COLOR, 'LAYER_USER') })
    expect(await cal.setLayerColor('TEAM', 42, NEW_COLOR)).toBe(true)

    updateMyCalendarLayer.mockRejectedValue({ data: { error: { code: 'SCHEDULE_101' } } })
    expect(await cal.setLayerColor('TEAM', 42, '#DB2777')).toBe(false)
    // 直前の成功時の色のまま（失敗した変更を先に反映してしまわない）
    expect(cal.filteredEvents.value.map(e => e.color)).toEqual([NEW_COLOR])
  })
})

describe('並行操作と通知の重複（P2-④/P2-⑤）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  /**
   * 判定が「この呼び出しに閉じている」か。共有フラグを見ていると、月移動など
   * 並行する別の取得の失敗を自分の失敗と取り違える。
   */
  it('並行する別の再取得が失敗しても、成功したリセットは true のまま', async () => {
    const cal = await setup()
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669'), teamLayer(RESET_COLOR, 'LAYER_AUTO')] })
    // 1回目（並行して走る loadEvents）は失敗、2回目（リセットの再取得）は成功。
    getCalendarRange.mockReset()
    getCalendarRange
      .mockRejectedValueOnce(new Error('別リクエストの失敗'))
      .mockResolvedValue({ data: [sharedEntry(RESET_COLOR, 'LAYER_AUTO')] })
    notifyError.mockClear()

    const other = cal.loadEvents()
    const ok = await cal.resetLayerColor('TEAM', 42)
    await other

    expect(ok).toBe(true)
    expect(notifyError).not.toHaveBeenCalled()
  })

  /**
   * 逆向き: 自分の失敗が、並行する別の取得の**成功**で消えてはならない。
   *
   * 「直近の取得の成否」を共有 ref に持つ実装を捉えるため、時系列を作り込む:
   * t≈0 リセットの再取得が失敗 → t=10 並行する loadEvents が成功（共有 ref なら true に戻る）
   * → t=20 リセット側のレイヤー取得が終わり判定に入る。呼び出しごとに閉じた判定なら false のまま。
   */
  it('並行する別の再取得が成功しても、失敗したリセットは false のまま', async () => {
    const cal = await setup()
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    // レイヤー取得を遅らせ、判定の時点を並行取得の成功より後ろに置く。
    getMyCalendarLayers.mockImplementation(() => new Promise(resolve =>
      setTimeout(() => resolve({ data: [personalLayer('#059669'), teamLayer(RESET_COLOR, 'LAYER_AUTO')] }), 20)))
    getCalendarRange.mockReset()
    // 呼び出し順は 1回目=並行する loadEvents、2回目=リセットの再取得
    // （リセットは DELETE の await を挟むぶん後発になる）。
    // 1回目は遅れて成功（t=10）、2回目は即失敗（t≈0）。
    getCalendarRange
      .mockImplementationOnce(() => new Promise(resolve =>
        setTimeout(() => resolve({ data: [sharedEntry(RESET_COLOR, 'LAYER_AUTO')] }), 10)))
      .mockRejectedValue(new Error('リセットの再取得が失敗'))
    notifyError.mockClear()

    const reset = cal.resetLayerColor('TEAM', 42)
    const other = cal.loadEvents()
    const ok = await reset
    await other

    expect(ok).toBe(false)
  })

  /** P2-⑤: 部分失敗で通知が二重に出ない。ただし 0 回にもならない。 */
  it('予定の再取得だけが失敗したとき、通知はちょうど1回', async () => {
    const cal = await setup()
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669'), teamLayer(RESET_COLOR, 'LAYER_AUTO')] })
    getCalendarRange.mockRejectedValue(new Error('boom'))
    notifyError.mockClear()
    handleApiError.mockClear()

    expect(await cal.resetLayerColor('TEAM', 42)).toBe(false)

    expect(notifyError).toHaveBeenCalledTimes(1)
    expect(handleApiError).not.toHaveBeenCalled()
  })

  it('レイヤー一覧の取得が失敗したとき、通知は共通ハンドラの1回だけ（重ねない）', async () => {
    const cal = await setup()
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    // 両方失敗させる。原因は同じ通信障害であり、通知は1回に集約する。
    getMyCalendarLayers.mockRejectedValue(new Error('boom'))
    getCalendarRange.mockRejectedValue(new Error('boom'))
    notifyError.mockClear()
    handleApiError.mockClear()

    expect(await cal.resetLayerColor('TEAM', 42)).toBe(false)

    expect(handleApiError).toHaveBeenCalledTimes(1)
    expect(notifyError).not.toHaveBeenCalled()
  })

  it('429 / 5xx は共通ハンドラがトースト済みのため重ねない（黙るのではなく共通側が出す）', async () => {
    const cal = await setup()
    deleteMyCalendarLayer.mockResolvedValue(undefined)
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669'), teamLayer(RESET_COLOR, 'LAYER_AUTO')] })
    getCalendarRange.mockRejectedValue({ statusCode: 500 })
    notifyError.mockClear()

    expect(await cal.resetLayerColor('TEAM', 42)).toBe(false)
    expect(notifyError).not.toHaveBeenCalled()
  })
})

describe('フォールバックチップの色（§5.2.1 と §3.3 の板挟み）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  async function bootWithFallbackEntry(scopeId: number, color: string, colorSource: string, scopeAutoColor?: string | null) {
    localStorage.clear()
    const at = midMonth()
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669')] })
    getCalendarRange.mockResolvedValue({
      data: [{
        id: 900 + scopeId,
        scheduleId: 900 + scopeId,
        content: { title: '外部', eventType: 'PRACTICE', status: 'SCHEDULED', color, colorSource, scopeAutoColor },
        time: { startAt: at, endAt: at, allDay: false },
        scope: { scopeType: 'TEAM', scopeId, scopeName: 'レイヤー外', scopeIconUrl: null },
        myAttendanceStatus: 'ATTEND',
      }],
    })
    listPersonalSchedules.mockResolvedValue({ data: [] })
    getMyCalendarTodos.mockResolvedValue({ data: [] })
    return boot()
  }

  it.each(['LAYER_USER', 'SCHEDULE', 'CATEGORY', 'LAYER_AUTO'])('表示色が%sでも独立したBE自動色をチップに使う', async (colorSource) => {
    const eventColor = colorSource === 'LAYER_AUTO' ? '#C026D3' : OLD_COLOR
    const cal = await bootWithFallbackEntry(779, eventColor, colorSource, '#C026D3')

    const chip = cal.allScopeOptions.value.find(o => o.value === 'TEAM:779')
    expect(chip?.isFallback).toBe(true)
    expect(chip?.color).toBe('#C026D3')
    expect(chip?.color).not.toBe(OLD_COLOR)
  })

  it.each([false, true])('TODOのみ/予定との混在でも同じスコープの自動色チップを1件描く（混在=%s）', async (withSchedule) => {
    localStorage.clear()
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669')] })
    getCalendarRange.mockResolvedValue({ data: withSchedule ? [sharedEntry(OLD_COLOR, 'CATEGORY')] : [] })
    listPersonalSchedules.mockResolvedValue({ data: [] })
    getMyCalendarTodos.mockResolvedValue({ data: [{
      id: 123,
      title: 'チップ用TODO',
      startDate: null,
      dueDate: midMonth().slice(0, 10),
      dueTime: null,
      status: 'OPEN',
      priority: 'HIGH',
      linkedScheduleId: null,
      scopeType: 'TEAM',
      scopeId: 42,
      scopeSlug: null,
      scopeName: null,
      scopeAutoColor: '#C026D3',
    }] })
    const cal = await boot()

    const chips = cal.allScopeOptions.value.filter(o => o.value === 'TEAM:42')
    expect(chips).toHaveLength(1)
    expect(chips[0]?.color).toBe('#C026D3')
    expect(cal.filteredEvents.value.find(e => e.uniqueKey === 'todo:123')?.color).toBe('#f97316')
  })

  it('独立自動色がnullの旧応答では中立色への互換を維持する', async () => {
    const cal = await bootWithFallbackEntry(780, OLD_COLOR, 'CATEGORY', null)
    expect(cal.allScopeOptions.value.find(o => o.value === 'TEAM:780')?.color).toBe(NEUTRAL)
  })

  it('BE が自動色を載せている（colorSource=LAYER_AUTO）予定があればその色を採る', async () => {
    const cal = await bootWithFallbackEntry(777, '#7C3AED', 'LAYER_AUTO')

    const chip = cal.allScopeOptions.value.find(o => o.value === 'TEAM:777')
    expect(chip?.isFallback).toBe(true)
    expect(chip?.color).toBe('#7C3AED')
  })

  it('予定色・カテゴリ色しか無いスコープでは、その色を借りず中立色にする（嘘の色を出さない）', async () => {
    const cal = await bootWithFallbackEntry(778, OLD_COLOR, 'CATEGORY')

    const chip = cal.allScopeOptions.value.find(o => o.value === 'TEAM:778')
    expect(chip?.color).toBe(NEUTRAL)
    expect(chip?.color).not.toBe(OLD_COLOR)
  })

  it.each([false, true])('後続の明示自動色もイベント順に左右されず旧自動色より優先する（逆順=%s）', async (reverse) => {
    localStorage.clear()
    const legacy = sharedEntry('#7C3AED', 'LAYER_AUTO')
    const explicit = { ...sharedEntry(OLD_COLOR, 'CATEGORY'), id: 999, content: { ...sharedEntry(OLD_COLOR, 'CATEGORY').content, scopeAutoColor: '#C026D3' } }
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669')] })
    getCalendarRange.mockResolvedValue({ data: reverse ? [explicit, legacy] : [legacy, explicit] })
    listPersonalSchedules.mockResolvedValue({ data: [] })
    getMyCalendarTodos.mockResolvedValue({ data: [] })
    const cal = await boot()
    expect(cal.allScopeOptions.value.filter(o => o.value === 'TEAM:42')).toHaveLength(1)
    expect(cal.allScopeOptions.value.find(o => o.value === 'TEAM:42')?.color).toBe('#C026D3')
  })

  it('既知レイヤーの利用者指定色と予定の最終表示色を独立自動色で上書きしない', async () => {
    localStorage.clear()
    const entry = sharedEntry(OLD_COLOR, 'LAYER_USER')
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669'), teamLayer(OLD_COLOR, 'LAYER_USER')] })
    getCalendarRange.mockResolvedValue({ data: [{ ...entry, content: { ...entry.content, scopeAutoColor: '#C026D3' } }] })
    listPersonalSchedules.mockResolvedValue({ data: [] })
    getMyCalendarTodos.mockResolvedValue({ data: [] })
    const cal = await boot()
    const option = cal.allScopeOptions.value.find(o => o.value === 'TEAM:42')
    expect(option?.color).toBe(OLD_COLOR)
    expect(option?.isFallback).not.toBe(true)
    expect(cal.filteredEvents.value.find(e => e.scopeType === 'TEAM')?.color).toBe(OLD_COLOR)
  })

  it('同じ数値IDのTEAMとORGANIZATIONを別スコープとして集約する（パレット色の衝突は許容）', async () => {
    localStorage.clear()
    const entry = sharedEntry(OLD_COLOR, 'CATEGORY')
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669')] })
    getCalendarRange.mockResolvedValue({ data: ['TEAM', 'ORGANIZATION'].map((scopeType, index) => ({ ...entry, id: 990 + index, scope: { ...entry.scope, scopeType }, content: { ...entry.content, scopeAutoColor: '#C026D3' } })) })
    listPersonalSchedules.mockResolvedValue({ data: [] })
    getMyCalendarTodos.mockResolvedValue({ data: [] })
    const cal = await boot()
    expect(cal.allScopeOptions.value.filter(o => o.value === 'TEAM:42' || o.value === 'ORGANIZATION:42').map(o => [o.value, o.color])).toEqual([['TEAM:42', '#C026D3'], ['ORGANIZATION:42', '#C026D3']])
  })
})

describe('振り返りの閉鎖中の扱い（先行リリース A4-2）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    closure.open = true
  })

  async function bootWithReflection() {
    localStorage.clear()
    const at = midMonth()
    getMyCalendarLayers.mockResolvedValue({ data: [personalLayer('#059669')] })
    getCalendarRange.mockResolvedValue({
      data: [{
        id: null,
        scheduleId: null,
        content: {
          title: '振り返り', eventType: 'REFLECTION_RECALL', status: null,
          referenceUuid: 'u-1', referenceKind: 'REFLECTION_RECALL',
        },
        time: { startAt: at, endAt: at, allDay: true },
        scope: { scopeType: 'PERSONAL', scopeId: 0, scopeName: null, scopeIconUrl: null },
        myAttendanceStatus: 'NONE',
      }],
    })
    listPersonalSchedules.mockResolvedValue({ data: [] })
    getMyCalendarTodos.mockResolvedValue({ data: [] })
    return boot()
  }

  it('閉鎖中（未取得を含む）は振り返りの項目を表示対象にしない', async () => {
    closure.open = false
    const cal = await bootWithReflection()
    expect(cal.filteredEvents.value).toEqual([])
  })

  it('開放中は従来どおり振り返りの項目を出す', async () => {
    const cal = await bootWithReflection()
    expect(cal.filteredEvents.value.map(e => e.referenceKind)).toEqual(['REFLECTION_RECALL'])
  })
})
