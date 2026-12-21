import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'

// 先行リリース A4-2: 範囲外（振り返り）の出し分けはこの spec の関心外なので、開放側に固定する。
mockNuxtImport('useExtendedScopeOpen', () => () => ({ value: true }))

/**
 * CMP-260901-1247: 統合カレンダーのレイヤー表示/非表示をサーバーの `hidden` を正本として
 * 永続化する（F03.19 §6.4・§4.4）。
 *
 * - AC-1: 初期表示はサーバーの hidden が localStorage のキャッシュに勝つ（他端末での変更が反映される）
 * - AC-2: チップを切り替えるたびに `PATCH /me/calendar-layers/{type}/{id}` で hidden だけを保存する
 * - AC-3: 保存に失敗したら見た目を元に戻し、エラーを表示する（握りつぶさない）
 * - AC-4: 連打しても最後の操作がサーバーに残る（同じレイヤーの PATCH を同時に1本に絞り、順序を保つ）
 * - AC-5: localStorage にだけ残る旧データ（非表示）はサーバーへ移行しない（サーバー値で上書き）
 * - AC-6: レイヤー一覧に無いフォールバックチップはサーバーへ送らず端末内だけで切り替える
 * - AC-7: MultiSelect で複数を一度に変えると、変わったレイヤーだけを保存する
 */

const api = {
  getMyCalendarLayers: vi.fn(),
  listPersonalSchedules: vi.fn(),
  getCalendarRange: vi.fn(),
  updateMyCalendarLayer: vi.fn(),
}
const todos = vi.fn()
const handleApiError = vi.fn()
const notifyError = vi.fn()
vi.mock('~/composables/useScheduleApi', () => ({ useScheduleApi: () => api }))
vi.mock('~/composables/useTodoGantt', () => ({ useTodoGantt: () => ({ getMyCalendarTodos: todos }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError }) }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: vi.fn() }) }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ error: notifyError }) }))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => ({ currentUser: { id: 1 } }) }))
vi.mock('~/stores/useTeamStore', () => ({ useTeamStore: () => ({ myTeams: [{ id: 42, slug: 'aoba' }], fetchMyTeams: vi.fn() }) }))
vi.mock('~/stores/useOrganizationStore', () => ({ useOrganizationStore: () => ({ myOrganizations: [], fetchMyOrganizations: vi.fn() }) }))

const { useMyCalendarData, __resetCalendarLayerMigrationForTest } = await import('./useMyCalendarData')
vi.setConfig({ testTimeout: 60000 })

const KEY = 'mannschaft:calendar:layerState'
const LEGACY_KEY = 'mannschaft:calendar:scopeFilter'

function layer(scopeType: string, scopeId: number, hidden: boolean) {
  return {
    scopeType, scopeId, scopeName: scopeType === 'PERSONAL' ? 'PERSONAL' : `チーム${scopeId}`,
    scopeNameKey: scopeType === 'PERSONAL' ? 'schedule.calendar.layer.personal' : null,
    scopeIconUrl: null, color: '#059669', colorSource: 'LAYER_AUTO', hidden,
  }
}

/** サーバー（BE）の hidden を模した状態。PATCH は届いた順にここへ書く。 */
let server: Record<string, boolean>
function serverLayers() {
  return [
    layer('PERSONAL', 0, server['PERSONAL:0'] ?? false),
    layer('TEAM', 42, server['TEAM:42'] ?? false),
    layer('TEAM', 43, server['TEAM:43'] ?? false),
  ]
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((ok, ng) => { resolve = ok; reject = ng })
  return { promise, resolve, reject }
}

/** 応答を手動で返す PATCH。届いた順に server へ反映する（実 BE の UPDATE と同じ「後着が勝つ」）。 */
function manualPatch() {
  const calls: Array<{ key: string, hidden: boolean, settle: (ok: boolean) => void }> = []
  api.updateMyCalendarLayer.mockImplementation((scopeType: string, scopeId: number, body: { hidden: boolean }) => {
    const key = `${scopeType}:${scopeId}`
    const d = deferred<{ data: ReturnType<typeof layer> }>()
    calls.push({
      key,
      hidden: body.hidden,
      settle: (ok) => {
        if (ok) {
          server[key] = body.hidden
          d.resolve({ data: layer(scopeType, scopeId, body.hidden) })
        }
        else {
          d.reject({ data: { error: { code: 'COMMON_500' } } })
        }
      },
    })
    return d.promise
  })
  return calls
}

async function boot() {
  let cal!: ReturnType<typeof useMyCalendarData>
  const wrapper = await mountSuspended(defineComponent({
    setup() {
      cal = useMyCalendarData()
      return () => h('div')
    },
  }))
  expect(await cal.initialize()).toBe(true)
  await flushPromises()
  return { cal, wrapper }
}

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  __resetCalendarLayerMigrationForTest()
  server = {}
  api.getMyCalendarLayers.mockImplementation(async () => ({ data: serverLayers() }))
  api.listPersonalSchedules.mockResolvedValue({ data: [] })
  api.getCalendarRange.mockResolvedValue({ data: [] })
  todos.mockResolvedValue({ data: [] })
  api.updateMyCalendarLayer.mockImplementation(async (scopeType: string, scopeId: number, body: { hidden: boolean }) => {
    server[`${scopeType}:${scopeId}`] = body.hidden
    return { data: layer(scopeType, scopeId, body.hidden) }
  })
})
afterEach(() => { vi.restoreAllMocks() })

describe('CMP-260901-1247: レイヤー表示/非表示のサーバー永続化', () => {
  it('AC-1: キャッシュとサーバーが食い違ったらサーバーの hidden が勝つ（他端末での変更を次の読み込みで反映）', async () => {
    // この端末のキャッシュ: TEAM:42 は表示・TEAM:43 は非表示
    localStorage.setItem(KEY, JSON.stringify({
      version: 2, selected: ['PERSONAL:0', 'TEAM:42'], view: 'week', knownFallbackKeys: [],
    }))
    // 別の端末で TEAM:42 を非表示・TEAM:43 を表示に変えた後のサーバー
    server = { 'TEAM:42': true, 'TEAM:43': false }

    const { cal, wrapper } = await boot()

    expect(cal.selectedScopes.value).toEqual(['PERSONAL:0', 'TEAM:43'])
    // キャッシュ固有の view（端末ごとの表示モード）はそのまま使う
    expect(cal.view.value).toBe('week')
    // 読み込みだけでは PATCH を送らない（サーバーの値を書き戻さない）
    expect(api.updateMyCalendarLayer).not.toHaveBeenCalled()
    // キャッシュもサーバー値で更新される
    await nextTick()
    expect(JSON.parse(localStorage.getItem(KEY)!).selected).toEqual(['PERSONAL:0', 'TEAM:43'])
    wrapper.unmount()
  })

  it('AC-2: チップを切り替えるたびに hidden だけを PATCH で保存する', async () => {
    const { cal, wrapper } = await boot()
    expect(cal.selectedScopes.value).toEqual(['PERSONAL:0', 'TEAM:42', 'TEAM:43'])

    cal.toggleScope('TEAM:42')
    expect(cal.selectedScopes.value).not.toContain('TEAM:42') // 画面は保存を待たずに切り替わる
    await flushPromises()
    expect(api.updateMyCalendarLayer).toHaveBeenLastCalledWith('TEAM', 42, { hidden: true })
    expect(server['TEAM:42']).toBe(true)
    expect(cal.layers.value.find(l => l.scopeId === 42)?.hidden).toBe(true)

    cal.toggleScope('TEAM:42')
    await flushPromises()
    expect(api.updateMyCalendarLayer).toHaveBeenLastCalledWith('TEAM', 42, { hidden: false })
    expect(server['TEAM:42']).toBe(false)
    expect(cal.selectedScopes.value).toContain('TEAM:42')
    expect(api.updateMyCalendarLayer).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('AC-3: 保存に失敗したら元の表示状態へ戻してエラーを表示する', async () => {
    const { cal, wrapper } = await boot()
    api.updateMyCalendarLayer.mockRejectedValueOnce({ data: { error: { code: 'COMMON_500' } } })

    cal.toggleScope('TEAM:42')
    expect(cal.selectedScopes.value).not.toContain('TEAM:42')
    await flushPromises()

    expect(cal.selectedScopes.value).toContain('TEAM:42')
    expect(handleApiError).toHaveBeenCalledWith(expect.anything(), 'useMyCalendarData.setLayerHidden')
    expect(server['TEAM:42']).toBeUndefined()
    wrapper.unmount()
  })

  it('AC-3: 既知のエラーコード（非所属 SCHEDULE_101）は専用文言で表示し、元に戻す', async () => {
    const { cal, wrapper } = await boot()
    api.updateMyCalendarLayer.mockRejectedValueOnce({ data: { error: { code: 'SCHEDULE_101' } } })

    cal.toggleScope('TEAM:43')
    await flushPromises()

    expect(cal.selectedScopes.value).toContain('TEAM:43')
    expect(notifyError).toHaveBeenCalledOnce()
    expect(handleApiError).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('AC-4: 連打しても PATCH は1本ずつ順に送られ、最後の操作がサーバーに残る', async () => {
    const { cal, wrapper } = await boot()
    const calls = manualPatch()

    cal.toggleScope('TEAM:42') // 非表示
    cal.toggleScope('TEAM:42') // 表示
    cal.toggleScope('TEAM:42') // 非表示（最後の操作）
    await flushPromises()
    // 送信中の PATCH は1本だけ。後続の操作は応答を待ってから送る
    expect(calls).toHaveLength(1)
    expect(calls[0]!.hidden).toBe(true)

    calls[0]!.settle(true)
    await flushPromises()
    // 1本目の応答（hidden=true）が最後の操作（hidden=true）と一致するので、追加の送信は不要
    expect(calls).toHaveLength(1)
    expect(server['TEAM:42']).toBe(true)
    expect(cal.selectedScopes.value).not.toContain('TEAM:42')

    cal.toggleScope('TEAM:42') // 表示
    cal.toggleScope('TEAM:42') // 非表示
    cal.toggleScope('TEAM:42') // 表示（最後の操作）
    await flushPromises()
    expect(calls).toHaveLength(2)
    expect(calls[1]!.hidden).toBe(false)
    calls[1]!.settle(true)
    await flushPromises()
    expect(server['TEAM:42']).toBe(false)
    expect(cal.selectedScopes.value).toContain('TEAM:42')
    wrapper.unmount()
  })

  it('AC-4: 送信中に操作が変わったら、応答の後に最新の操作を送り直す', async () => {
    const { cal, wrapper } = await boot()
    const calls = manualPatch()

    cal.toggleScope('TEAM:42') // 非表示（送信中）
    await flushPromises()
    cal.toggleScope('TEAM:42') // 表示（最後の操作）
    await flushPromises()
    expect(calls).toHaveLength(1)

    calls[0]!.settle(true)
    await flushPromises()
    expect(calls).toHaveLength(2)
    expect(calls[1]!.hidden).toBe(false)
    // 送信中の応答で画面を巻き戻さない
    expect(cal.selectedScopes.value).toContain('TEAM:42')

    calls[1]!.settle(true)
    await flushPromises()
    expect(server['TEAM:42']).toBe(false)
    expect(cal.selectedScopes.value).toContain('TEAM:42')
    wrapper.unmount()
  })

  it('AC-4: 保存中にレイヤー一覧を取り直しても、送信中の操作を古い値で巻き戻さない', async () => {
    const { cal, wrapper } = await boot()
    const calls = manualPatch()

    cal.toggleScope('TEAM:42')
    await flushPromises()
    expect(await cal.loadLayers()).toBe(true) // サーバーはまだ hidden=false
    expect(cal.selectedScopes.value).not.toContain('TEAM:42')

    calls[0]!.settle(true)
    await flushPromises()
    expect(cal.selectedScopes.value).not.toContain('TEAM:42')
    wrapper.unmount()
  })

  it('AC-5: localStorage にだけ残る旧データの非表示はサーバーへ移行せず、サーバー値で表示する', async () => {
    // 旧キー（端末内だけの絞り込み）で TEAM:42 / TEAM:43 を外していた利用者
    localStorage.setItem(LEGACY_KEY, JSON.stringify(['PERSONAL']))

    const { cal, wrapper } = await boot()

    expect(api.updateMyCalendarLayer).not.toHaveBeenCalled()
    expect(cal.selectedScopes.value).toEqual(['PERSONAL:0', 'TEAM:42', 'TEAM:43'])
    expect(localStorage.getItem(LEGACY_KEY)).toBeNull()
    wrapper.unmount()
  })

  it('AC-6: フォールバックチップ（レイヤー一覧に無いスコープ）はサーバーへ送らず端末内で切り替える', async () => {
    api.getCalendarRange.mockResolvedValue({ data: [{
      id: 9, scheduleId: 9,
      content: { title: '旧チーム', eventType: 'PRACTICE', status: 'SCHEDULED', color: '#123456', colorSource: 'LAYER_AUTO' },
      time: { startAt: `${new Date().toISOString().slice(0, 7)}-15T10:00:00+09:00`, endAt: `${new Date().toISOString().slice(0, 7)}-15T11:00:00+09:00`, allDay: false },
      scope: { scopeType: 'TEAM', scopeId: 777, scopeName: '解散済み', scopeSlug: 'gone' },
    }] })
    const { cal, wrapper } = await boot()
    expect(cal.selectedScopes.value).toContain('TEAM:777')

    cal.toggleScope('TEAM:777')
    await flushPromises()
    expect(cal.selectedScopes.value).not.toContain('TEAM:777')
    expect(api.updateMyCalendarLayer).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('AC-7: MultiSelect で一度に変えると、変わったレイヤーだけを保存する', async () => {
    const { cal, wrapper } = await boot()

    cal.multiSelectScopes.value = ['TEAM:43']
    await flushPromises()

    expect(api.updateMyCalendarLayer).toHaveBeenCalledTimes(2)
    expect(api.updateMyCalendarLayer).toHaveBeenCalledWith('PERSONAL', 0, { hidden: true })
    expect(api.updateMyCalendarLayer).toHaveBeenCalledWith('TEAM', 42, { hidden: true })
    expect(server).toEqual({ 'PERSONAL:0': true, 'TEAM:42': true })
    wrapper.unmount()
  })
})
