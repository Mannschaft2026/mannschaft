import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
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
 */

const { listTodos, notification } = vi.hoisted(() => ({
  listTodos: vi.fn(),
  notification: { success: vi.fn(), warn: vi.fn(), error: vi.fn(), info: vi.fn(), showError: vi.fn() },
}))

mockNuxtImport('useTodoApi', () => () => ({ listTodos }))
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
  const wrapper = await mountSuspended(TodoListTable, {
    props: { scopeType, scopeId: 'scope-a', canEdit: true, canDelete: false },
    global: { stubs: { TodoStatusLabelBadge: true, TodoPriorityBadge: true } },
  })
  await flush()
  return wrapper
}

beforeEach(() => {
  listTodos.mockReset()
  for (const f of Object.values(notification)) f.mockReset()
  useScopeNotFound().reset()
})
afterEach(() => {
  useScopeNotFound().reset()
})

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
})
