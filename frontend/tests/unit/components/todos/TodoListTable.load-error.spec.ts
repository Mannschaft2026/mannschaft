import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import { useNuxtApp } from '#imports'
import TodoListTable from '~/components/todos/TodoListTable.vue'
import { useScopeNotFound } from '~/composables/useScopeNotFound'

/**
 * CMP-261021-0651: TODO一覧の取得失敗を空表示にしない。
 *
 *   AC-1 403/404 → 共通の「見つかりません」（notFound）。空表示もトーストも出さない
 *   AC-2 それ以外の失敗 → DashboardErrorState。再試行で一覧に戻る
 *   AC-3 成功して0件 → 空表示
 *   AC-4 成功後の再読込の失敗 → 古い行・総件数・選択を残さない。絞り込みは残す
 *   AC-5 team / organization で同じ
 *   AC-6 一覧取得が重複したら、最後に始めた取得の結果だけを反映する
 */

const { listTodos, bulkChangeTodoStatus, notification } = vi.hoisted(() => ({
  listTodos: vi.fn(),
  bulkChangeTodoStatus: vi.fn(),
  notification: { success: vi.fn(), warn: vi.fn(), error: vi.fn(), info: vi.fn(), showError: vi.fn() },
}))

mockNuxtImport('useTodoApi', () => () => ({ listTodos, bulkChangeTodoStatus }))
mockNuxtImport('useNotification', () => () => notification)

const EMPTY_TEXT = 'TODOはありません'
const ERROR = '[data-testid="load-error-state"]'
const RETRY = '[data-testid="load-error-state-retry"]'

const httpError = (status: number, code?: string) => ({
  statusCode: status,
  response: { status },
  data: code ? { error: { code } } : undefined,
})
const networkError = () => Object.assign(new Error('Failed to fetch'), { name: 'FetchError' })

const todoRows = [
  { id: 1, content: { title: 'TODO 1' }, assignees: [] },
  { id: 2, content: { title: 'TODO 2' }, assignees: [] },
]
const success = (data = todoRows, total = data.length) => ({ data, meta: { total } })

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

async function mountTable(scopeType: 'team' | 'organization') {
  await useNuxtApp().$i18n.setLocale('ja')
  const wrapper = await mountSuspended(TodoListTable, {
    props: { scopeType, scopeId: 'scope-a', isAdminOrDeputy: true, canDelete: false },
    global: { stubs: { TodoStatusLabelBadge: true, TodoPriorityBadge: true } },
  })
  await flush()
  return wrapper
}

beforeEach(() => {
  listTodos.mockReset()
  bulkChangeTodoStatus.mockReset()
  for (const f of Object.values(notification)) f.mockReset()
  useScopeNotFound().reset()
})
afterEach(() => {
  useScopeNotFound().reset()
})

function deferred() {
  let resolve!: (value: ReturnType<typeof success>) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<ReturnType<typeof success>>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

/** 1回目の取得が応答待ちのまま、並び順の切り替えで2回目の取得を始める */
async function mountOverlapping(scopeType: 'team' | 'organization') {
  const older = deferred()
  const latest = deferred()
  listTodos.mockReturnValueOnce(older.promise).mockReturnValueOnce(latest.promise)
  const w = await mountTable(scopeType)
  w.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'PRIORITY')
  await flush()
  expect(listTodos).toHaveBeenCalledTimes(2)
  return { w, older, latest, table: () => w.findComponent({ name: 'DataTable' }) }
}

const staleRows = [{ id: 9, content: { title: 'STALE' }, assignees: [] }]

describe.each(['team', 'organization'] as const)('TodoListTable の取得失敗（%s）', (scopeType) => {
  for (const status of [403, 404]) {
    it(`AC-1: ${status} は notFound を立て、空表示もエラー表示もトーストも出さない`, async () => {
      listTodos.mockRejectedValue(httpError(status))
      const w = await mountTable(scopeType)

      expect(useScopeNotFound().notFound.value).toBe(true)
      expect(w.text()).not.toContain(EMPTY_TEXT)
      expect(w.find(ERROR).exists()).toBe(false)
      for (const f of Object.values(notification)) expect(f).not.toHaveBeenCalled()
      w.unmount()
    })
  }

  it('AC-1: 機能閉鎖の 403（FEATURE_GATE_001）は notFound にせず、閉鎖の表示にする', async () => {
    listTodos.mockRejectedValue(httpError(403, 'FEATURE_GATE_001'))
    const w = await mountTable(scopeType)

    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(w.find(ERROR).exists()).toBe(true)
    expect(w.find(RETRY).exists()).toBe(false)
    expect(w.text()).not.toContain(EMPTY_TEXT)
    w.unmount()
  })

  for (const [name, error] of [['500', httpError(500)], ['通信断', networkError()]] as const) {
    it(`AC-2: ${name} はエラー表示にし、再試行で一覧に戻る`, async () => {
      listTodos.mockRejectedValueOnce(error).mockResolvedValue(success())
      const w = await mountTable(scopeType)

      expect(w.find(ERROR).exists()).toBe(true)
      expect(w.text()).not.toContain(EMPTY_TEXT)
      expect(useScopeNotFound().notFound.value).toBe(false)

      await w.get(RETRY).trigger('click')
      await flush()

      expect(listTodos).toHaveBeenCalledTimes(2)
      expect(w.find(ERROR).exists()).toBe(false)
      expect(w.text()).toContain('TODO 1')
      w.unmount()
    })
  }

  it('AC-2: 再試行の応答待ちの間も空表示を出さない', async () => {
    listTodos.mockRejectedValueOnce(httpError(500)).mockReturnValue(new Promise(() => {}))
    const w = await mountTable(scopeType)

    await w.get(RETRY).trigger('click')
    await flush()

    expect(w.text()).not.toContain(EMPTY_TEXT)
    w.unmount()
  })

  it('AC-3: 成功して0件なら空表示', async () => {
    listTodos.mockResolvedValue(success([], 0))
    const w = await mountTable(scopeType)

    expect(w.text()).toContain(EMPTY_TEXT)
    expect(w.find(ERROR).exists()).toBe(false)
    w.unmount()
  })

  it('AC-4: 絞り込みの再読込が失敗したら、行・総件数・選択を捨てて絞り込みは残す', async () => {
    listTodos
      .mockResolvedValueOnce(success())
      .mockRejectedValueOnce(httpError(500))
      .mockReturnValue(new Promise(() => {}))
    const w = await mountTable(scopeType)

    w.findComponent({ name: 'DataTable' }).vm.$emit('update:selection', todoRows)
    await flush()
    expect(w.text()).toContain('2件選択中')

    w.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'PRIORITY')
    await flush()

    expect(w.find(ERROR).exists()).toBe(true)
    expect(w.text()).not.toContain('TODO 1')
    expect(w.text()).not.toContain('2件選択中')
    expect(w.text()).not.toContain('完了にする')
    expect(w.text()).not.toContain(EMPTY_TEXT)
    expect(w.find('[data-testid="todo-sort-toggle"]').exists()).toBe(true)

    await w.get(RETRY).trigger('click')
    await flush()
    const table = w.findComponent({ name: 'DataTable' })
    expect(table.props('value')).toEqual([])
    expect(table.props('totalRecords')).toBe(0)
    expect(table.props('selection')).toEqual([])
    w.unmount()
  })

  it('AC-4: ページ送りの失敗後に再試行すると、同じページを取り直して一覧に戻る', async () => {
    listTodos
      .mockResolvedValueOnce(success(todoRows, 45))
      .mockRejectedValueOnce(httpError(500))
      .mockResolvedValue(success(todoRows, 45))
    const w = await mountTable(scopeType)

    w.findComponent({ name: 'DataTable' }).vm.$emit('page', { page: 1, rows: 20 })
    await flush()
    expect(w.find(ERROR).exists()).toBe(true)
    expect(w.text()).not.toContain('TODO 1')

    await w.get(RETRY).trigger('click')
    await flush()

    expect(listTodos).toHaveBeenLastCalledWith(scopeType, 'scope-a', expect.objectContaining({ page: 1, size: 20 }))
    expect(w.text()).toContain('TODO 1')
    // ページ送りの表示位置が取得したページと一致する
    expect(w.findComponent({ name: 'DataTable' }).props('first')).toBe(20)
    w.unmount()
  })

  it('AC-6: 古い取得が後から 500 で失敗しても、最新の一覧と総件数と選択が残る', async () => {
    const { w, older, latest, table } = await mountOverlapping(scopeType)
    latest.resolve(success(todoRows, 45))
    await flush()
    table().vm.$emit('update:selection', todoRows)
    await flush()

    older.reject(httpError(500))
    await flush()

    expect(w.find(ERROR).exists()).toBe(false)
    expect(w.text()).toContain('TODO 1')
    expect(table().props('totalRecords')).toBe(45)
    expect(w.text()).toContain('2件選択中')
    w.unmount()
  })

  it('AC-6: 古い取得が後から成功しても、最新の一覧を上書きしない', async () => {
    const { w, older, latest, table } = await mountOverlapping(scopeType)
    latest.resolve(success(todoRows, 2))
    await flush()

    older.resolve(success(staleRows, 99))
    await flush()

    expect(w.text()).toContain('TODO 1')
    expect(w.text()).not.toContain('STALE')
    expect(table().props('totalRecords')).toBe(2)
    w.unmount()
  })

  it('AC-6: 古い取得が後から成功しても、最新の失敗表示を消さない', async () => {
    const { w, older, latest } = await mountOverlapping(scopeType)
    latest.reject(httpError(500))
    await flush()

    older.resolve(success(staleRows))
    await flush()

    expect(w.find(ERROR).exists()).toBe(true)
    // 再試行の応答待ちの間に、古い応答の行・総件数が裏から現れない
    listTodos.mockReturnValue(new Promise(() => {}))
    await w.get(RETRY).trigger('click')
    await flush()
    expect(w.text()).not.toContain('STALE')
    expect(w.findComponent({ name: 'DataTable' }).props('totalRecords')).toBe(0)
    w.unmount()
  })

  for (const outcome of ['成功', '失敗'] as const) {
    it(`AC-6: 古い取得が先に${outcome}しても、最新の応答待ちの間は読み込み中のまま`, async () => {
      const { w, older, table } = await mountOverlapping(scopeType)

      if (outcome === '成功') older.resolve(success(staleRows))
      else older.reject(httpError(500))
      await flush()

      expect(table().exists()).toBe(true)
      expect(table().props('loading')).toBe(true)
      expect(w.find(ERROR).exists()).toBe(false)
      expect(w.text()).not.toContain('STALE')
      expect(w.text()).not.toContain(EMPTY_TEXT)
      w.unmount()
    })
  }

  it('AC-6: 古い取得の 403 は notFound を立てず、最新の一覧を残す', async () => {
    const { w, older, latest } = await mountOverlapping(scopeType)
    latest.resolve(success())
    await flush()

    older.reject(httpError(403))
    await flush()

    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(w.text()).toContain('TODO 1')
    w.unmount()
  })

  /** 全行を選んで一括完了する。id=2 はロック中でスキップされる */
  async function bulkComplete(w: Awaited<ReturnType<typeof mountTable>>) {
    bulkChangeTodoStatus.mockResolvedValue({ data: [{ id: 1 }], skippedLockedIds: [2] })
    w.findComponent({ name: 'DataTable' }).vm.$emit('update:selection', todoRows)
    await flush()
    const button = w.findAll('button').find((b) => b.text() === '完了にする')
    await button!.trigger('click')
    await flush()
    expect(listTodos).toHaveBeenCalledTimes(2)
  }

  for (const outcome of ['成功', '失敗'] as const) {
    it(`AC-6: 一括変更後の古い再取得が後から${outcome}しても、最新の一覧で選び直した選択を残す`, async () => {
      const reload = deferred()
      const latestRows = [{ id: 3, content: { title: 'TODO 3' }, assignees: [] }]
      listTodos
        .mockResolvedValueOnce(success())
        .mockReturnValueOnce(reload.promise)
        .mockResolvedValue(success(latestRows))
      const w = await mountTable(scopeType)
      await bulkComplete(w)

      w.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'PRIORITY')
      await flush()
      const table = w.findComponent({ name: 'DataTable' })
      table.vm.$emit('update:selection', latestRows)
      await flush()

      if (outcome === '成功') reload.resolve(success())
      else reload.reject(httpError(500))
      await flush()

      expect(table.props('selection')).toEqual(latestRows)
      w.unmount()
    })
  }

  it('AC-6: 一括変更後の再取得が並び替えで置き換わっても、変更済みの行は選択から外れる', async () => {
    const reload = deferred()
    listTodos
      .mockResolvedValueOnce(success())
      .mockReturnValueOnce(reload.promise)
      .mockResolvedValue(success())
    const w = await mountTable(scopeType)
    await bulkComplete(w)

    w.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'PRIORITY')
    await flush()
    reload.resolve(success())
    await flush()

    expect(w.findComponent({ name: 'DataTable' }).props('selection')).toEqual([todoRows[1]])
    expect(w.text()).toContain('1件選択中')
    w.unmount()
  })

  it('AC-4: 一括変更後の再取得が失敗したら、選択を復元しない', async () => {
    listTodos.mockResolvedValueOnce(success()).mockRejectedValue(httpError(500))
    const w = await mountTable(scopeType)
    await bulkComplete(w)

    expect(w.find(ERROR).exists()).toBe(true)
    expect(w.text()).not.toContain('件選択中')
    w.unmount()
  })
})
