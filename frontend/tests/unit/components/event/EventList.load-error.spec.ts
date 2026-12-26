import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import EventList from '~/components/event/EventList.vue'
import { useScopeNotFound } from '~/composables/useScopeNotFound'

/**
 * CMP-261021-0651: イベント一覧の取得失敗を空表示にしない。
 *
 *   AC-7 403/404 → 共通の「見つかりません」（notFound）。空表示もエラー表示もトーストも出さない
 *   AC-8 それ以外の失敗 → DashboardErrorState。再試行で一覧に戻る。応答待ちの間も空表示を出さない
 *   AC-9 成功して0件 → 空表示
 *   AC-10 再読込（絞り込み・ページ送り・削除後）の失敗 → 古い行・総件数を残さない。ページ位置が合う
 *   AC-11 取得が重なったら最後の取得の結果だけを反映する
 */

const { listEvents, deleteEvent, notification } = vi.hoisted(() => ({
  listEvents: vi.fn(),
  deleteEvent: vi.fn(),
  notification: { success: vi.fn(), warn: vi.fn(), error: vi.fn(), info: vi.fn(), showError: vi.fn() },
}))

mockNuxtImport('useEventApi', () => () => ({ listEvents, deleteEvent }))
mockNuxtImport('useNotification', () => () => notification)

/** 辞書の文言（テスト環境の言語）。未解決のキーなら落とす。 */
function label(key: string) {
  const value = useNuxtApp().$i18n.t(key)
  expect(value).not.toBe(key)
  return value
}
const emptyText = () => label('event.noEvents')
const ERROR = '[data-testid="load-error-state"]'
const RETRY = '[data-testid="load-error-state-retry"]'

const httpError = (status: number, code?: string) => ({
  statusCode: status,
  response: { status },
  data: code ? { error: { code } } : undefined,
})
const networkError = () => Object.assign(new Error('Failed to fetch'), { name: 'FetchError' })

const row = (id: number, slug: string) => ({
  id,
  slug,
  subtitle: null,
  status: 'PUBLISHED',
  visibility: 'PUBLIC',
  registrationCount: 0,
  maxCapacity: null,
  registrationStartsAt: null,
  createdAt: null,
})
const eventRows = [row(1, 'EVENT-1'), row(2, 'EVENT-2')]
const staleRows = [row(9, 'STALE')]
const success = (data = eventRows, total = data.length) => ({ data, meta: { total } })

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

async function mountList(scopeType: 'team' | 'organization') {
  const wrapper = await mountSuspended(EventList, {
    props: { scopeType, scopeId: 'scope-a', canEdit: true, canDelete: true },
  })
  await flush()
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountList>>
const table = (w: Wrapper) => w.findComponent({ name: 'DataTable' })
const filterSelect = (w: Wrapper) => w.findAllComponents({ name: 'Select' })[0]!

async function changeFilter(w: Wrapper, value = 'PUBLISHED') {
  filterSelect(w).vm.$emit('update:modelValue', value)
  await flush()
}

function deferred() {
  let resolve!: (value: ReturnType<typeof success>) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<ReturnType<typeof success>>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

/** 1回目の取得が応答待ちのまま、絞り込みで2回目の取得を始める */
async function mountOverlapping(scopeType: 'team' | 'organization') {
  const older = deferred()
  const latest = deferred()
  listEvents.mockReturnValueOnce(older.promise).mockReturnValueOnce(latest.promise)
  const w = await mountList(scopeType)
  await changeFilter(w)
  expect(listEvents).toHaveBeenCalledTimes(2)
  return { w, older, latest }
}

beforeEach(() => {
  listEvents.mockReset()
  deleteEvent.mockReset().mockResolvedValue(undefined)
  for (const f of Object.values(notification)) f.mockReset()
  vi.stubGlobal('confirm', () => true)
  useScopeNotFound().reset()
})
afterEach(() => {
  vi.unstubAllGlobals()
  useScopeNotFound().reset()
})

describe.each(['team', 'organization'] as const)('EventList の取得失敗（%s）', (scopeType) => {
  for (const status of [403, 404]) {
    it(`AC-7: ${status} は notFound を立て、空表示もエラー表示もトーストも出さない`, async () => {
      listEvents.mockRejectedValue(httpError(status))
      const w = await mountList(scopeType)

      expect(useScopeNotFound().notFound.value).toBe(true)
      expect(w.text()).not.toContain(emptyText())
      expect(w.find(ERROR).exists()).toBe(false)
      for (const f of Object.values(notification)) expect(f).not.toHaveBeenCalled()
      w.unmount()
    })
  }

  it('AC-7: 機能閉鎖の 403（FEATURE_GATE_001）は notFound にせず、閉鎖の表示にする', async () => {
    listEvents.mockRejectedValue(httpError(403, 'FEATURE_GATE_001'))
    const w = await mountList(scopeType)

    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(w.find(ERROR).exists()).toBe(true)
    expect(w.find(RETRY).exists()).toBe(false)
    expect(w.text()).not.toContain(emptyText())
    w.unmount()
  })

  for (const [name, error] of [['500', httpError(500)], ['通信断', networkError()]] as const) {
    it(`AC-8: ${name} はエラー表示にし、再試行で一覧に戻る`, async () => {
      listEvents.mockRejectedValueOnce(error).mockResolvedValue(success())
      const w = await mountList(scopeType)

      expect(w.find(ERROR).exists()).toBe(true)
      expect(w.text()).not.toContain(emptyText())
      expect(useScopeNotFound().notFound.value).toBe(false)

      await w.get(RETRY).trigger('click')
      await flush()

      expect(listEvents).toHaveBeenCalledTimes(2)
      expect(w.find(ERROR).exists()).toBe(false)
      expect(w.text()).toContain('EVENT-1')
      w.unmount()
    })
  }

  it('AC-8: 応答待ちの間（初回・再試行）は空表示を出さない', async () => {
    const first = deferred()
    listEvents.mockReturnValueOnce(first.promise).mockReturnValue(new Promise(() => {}))
    const w = await mountList(scopeType)
    expect(w.text()).not.toContain(emptyText())

    first.reject(httpError(500))
    await flush()
    await w.get(RETRY).trigger('click')
    await flush()
    expect(w.text()).not.toContain(emptyText())
    w.unmount()
  })

  it('AC-9: 成功して0件なら空表示', async () => {
    listEvents.mockResolvedValue(success([], 0))
    const w = await mountList(scopeType)

    expect(w.text()).toContain(emptyText())
    expect(w.find(ERROR).exists()).toBe(false)
    w.unmount()
  })

  it('AC-10: 絞り込みの再読込が失敗したら、行と総件数を捨てて絞り込みは残す', async () => {
    listEvents
      .mockResolvedValueOnce(success(eventRows, 45))
      .mockRejectedValueOnce(httpError(500))
      .mockReturnValue(new Promise(() => {}))
    const w = await mountList(scopeType)

    await changeFilter(w)

    expect(w.find(ERROR).exists()).toBe(true)
    expect(w.text()).not.toContain('EVENT-1')
    expect(w.text()).not.toContain(emptyText())
    expect(filterSelect(w).exists()).toBe(true)

    await w.get(RETRY).trigger('click')
    await flush()
    expect(table(w).props('value')).toEqual([])
    expect(table(w).props('totalRecords')).toBe(0)
    w.unmount()
  })

  it('AC-10: ページ送りの失敗後に再試行すると、同じページを取り直して表示位置が合う', async () => {
    listEvents
      .mockResolvedValueOnce(success(eventRows, 45))
      .mockRejectedValueOnce(httpError(500))
      .mockResolvedValue(success(eventRows, 45))
    const w = await mountList(scopeType)

    table(w).vm.$emit('page', { page: 1, rows: 20 })
    await flush()
    expect(w.find(ERROR).exists()).toBe(true)
    expect(w.text()).not.toContain('EVENT-1')

    await w.get(RETRY).trigger('click')
    await flush()

    expect(listEvents).toHaveBeenLastCalledWith(scopeType, 'scope-a', expect.objectContaining({ page: 1, size: 20 }))
    expect(w.text()).toContain('EVENT-1')
    expect(table(w).props('first')).toBe(20)
    w.unmount()
  })

  it('AC-10: 削除後の再読込が失敗しても「削除に失敗しました」を出さず、エラー表示にする', async () => {
    listEvents.mockResolvedValueOnce(success()).mockRejectedValue(httpError(500))
    const w = await mountList(scopeType)

    await w.get('[data-testid="team-event-delete-1"]').trigger('click')
    await flush()

    expect(deleteEvent).toHaveBeenCalledTimes(1)
    expect(notification.success).toHaveBeenCalledWith(label('event.page.deleted'))
    expect(notification.error).not.toHaveBeenCalled()
    expect(w.find(ERROR).exists()).toBe(true)
    expect(w.text()).not.toContain('EVENT-1')
    w.unmount()
  })

  it('AC-11: 古い取得が後から失敗しても、最新の一覧と総件数が残る', async () => {
    const { w, older, latest } = await mountOverlapping(scopeType)
    latest.resolve(success(eventRows, 45))
    await flush()

    older.reject(httpError(500))
    await flush()

    expect(w.find(ERROR).exists()).toBe(false)
    expect(w.text()).toContain('EVENT-1')
    expect(table(w).props('totalRecords')).toBe(45)
    w.unmount()
  })

  it('AC-11: 古い取得が後から成功しても、最新の一覧を上書きしない', async () => {
    const { w, older, latest } = await mountOverlapping(scopeType)
    latest.resolve(success())
    await flush()

    older.resolve(success(staleRows, 99))
    await flush()

    expect(w.text()).toContain('EVENT-1')
    expect(w.text()).not.toContain('STALE')
    expect(table(w).props('totalRecords')).toBe(2)
    w.unmount()
  })

  it('AC-11: 古い取得が後から成功しても、最新の失敗表示の裏に古い行を持ち込まない', async () => {
    const { w, older, latest } = await mountOverlapping(scopeType)
    latest.reject(httpError(500))
    await flush()

    older.resolve(success(staleRows))
    await flush()

    expect(w.find(ERROR).exists()).toBe(true)
    listEvents.mockReturnValue(new Promise(() => {}))
    await w.get(RETRY).trigger('click')
    await flush()
    expect(w.text()).not.toContain('STALE')
    expect(table(w).props('totalRecords')).toBe(0)
    w.unmount()
  })

  for (const outcome of ['成功', '失敗'] as const) {
    it(`AC-11: 古い取得が先に${outcome}しても、最新の応答待ちの間は読み込み中のまま`, async () => {
      const { w, older } = await mountOverlapping(scopeType)

      if (outcome === '成功') older.resolve(success(staleRows))
      else older.reject(httpError(500))
      await flush()

      expect(table(w).exists()).toBe(true)
      expect(table(w).props('loading')).toBe(true)
      expect(w.find(ERROR).exists()).toBe(false)
      expect(w.text()).not.toContain('STALE')
      expect(w.text()).not.toContain(emptyText())
      w.unmount()
    })
  }

  it('AC-11: 古い取得の 403 は notFound を立てず、最新の一覧を残す', async () => {
    const { w, older, latest } = await mountOverlapping(scopeType)
    latest.resolve(success())
    await flush()

    older.reject(httpError(403))
    await flush()

    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(w.text()).toContain('EVENT-1')
    w.unmount()
  })
})
