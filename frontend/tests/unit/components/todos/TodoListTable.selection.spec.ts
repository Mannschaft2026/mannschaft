import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import { useNuxtApp } from '#imports'
import TodoListTable from '~/components/todos/TodoListTable.vue'

/**
 * CMP-261223-0706: 絞り込み・並び替え・ページ送りのあとも選択を全部残し、表示外の件数を明示する。
 *
 *   AC-1  絞り込み・並び替え・ページ送り・表示件数の変更のあとも選択が残る
 *   AC-2  表示外を含むと「N件選択中（うちM件は表示外）」、無ければ「N件選択中」
 *   AC-3  「選択を解除」で全部外れる（API は呼ばない）
 *   AC-4  表示外を含む「完了にする」は確認してから実行する
 *   AC-5  削除に成功した行だけ選択から外れる
 *   AC-6  全選択チェックは表示中の行だけを足し引きする
 *   AC-7  一括変更後、スキップ行は表示外でも残る。失敗時は変えない
 *   AC-8  51件以上は「完了にする」を無効にする
 *   AC-9  取り直しで選択中の行を最新に差し替える
 *   AC-11 team / organization で同じ
 */

const api = vi.hoisted(() => ({
  listTodos: vi.fn(),
  bulkChangeTodoStatus: vi.fn(),
  deleteTodo: vi.fn(),
  restoreTodo: vi.fn(),
}))
const { notification, confirmRequire, confirmClose, showUndoToast } = vi.hoisted(() => ({
  notification: { success: vi.fn(), warn: vi.fn(), error: vi.fn(), info: vi.fn(), showError: vi.fn() },
  confirmRequire: vi.fn(),
  confirmClose: vi.fn(),
  showUndoToast: vi.fn(),
}))

mockNuxtImport('useTodoApi', () => () => api)
mockNuxtImport('useNotification', () => () => notification)
mockNuxtImport('useConfirm', () => () => ({ require: confirmRequire, close: confirmClose }))
mockNuxtImport('useUndoToast', () => () => ({ showUndoToast }))

const BAR = '[data-testid="todo-bulk-bar"]'
const COUNT = '[data-testid="todo-bulk-count"]'
const COMPLETE = '[data-testid="todo-bulk-complete"]'
const CLEAR = '[data-testid="todo-bulk-clear"]'
const LIMIT = '[data-testid="todo-bulk-limit"]'

const row = (id: number, title = `TODO ${id}`) => ({ id, content: { title }, assignees: [] })
const page1 = [row(1), row(2)]
const page2 = [row(3), row(4)]
const success = (data: ReturnType<typeof row>[], total = 45) => ({ data, meta: { total } })

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

async function mountTable(scopeType: 'team' | 'organization') {
  const wrapper = await mountSuspended(TodoListTable, {
    props: { scopeType, scopeId: 'scope-a', isAdminOrDeputy: true, canDelete: true },
    global: { stubs: { TodoStatusLabelBadge: true, TodoPriorityBadge: true } },
  })
  await flush()
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountTable>>

const table = (w: Wrapper) => w.findComponent({ name: 'DataTable' })
const selectedIds = (w: Wrapper) =>
  (table(w).props('selection') as Array<{ id: number }>).map((t) => t.id).sort((a, b) => a - b)
/** 0 番目は見出しの全選択、1 番目以降は表示中の行 */
const checkboxes = (w: Wrapper) => w.findAll<HTMLInputElement>('input[type="checkbox"]')

async function toggle(w: Wrapper, index: number) {
  await checkboxes(w)[index]!.trigger('change')
  await flush()
}

async function goToPage(w: Wrapper, page: number, rows = 20) {
  table(w).vm.$emit('page', { page, rows })
  await flush()
}

async function click(w: Wrapper, selector: string) {
  await w.get(selector).trigger('click')
  await flush()
}

/** 1ページ目の id=1 を選んで2ページ目（id=3,4）へ移る */
async function selectThenLeave(w: Wrapper) {
  await toggle(w, 1)
  await goToPage(w, 1)
}

const confirmOptions = () =>
  confirmRequire.mock.calls[0]![0] as {
    header: string
    message: string
    group?: string
    acceptProps: { label: string; severity?: string }
    rejectProps: { label: string }
    accept: () => unknown
    reject?: () => unknown
    onHide?: () => unknown
  }

beforeEach(async () => {
  // 初回の辞書準備は操作試験の前提。各操作の制限時間内でロードを始めない。
  await useNuxtApp().$i18n.setLocale('ja')
  for (const f of Object.values(api)) f.mockReset()
  for (const f of Object.values(notification)) f.mockReset()
  confirmRequire.mockReset()
  confirmClose.mockReset()
  showUndoToast.mockReset()
  api.listTodos.mockImplementation(
    async (_type: string, _id: string, params: { page: number }) => success(params.page === 0 ? page1 : page2),
  )
  api.bulkChangeTodoStatus.mockResolvedValue({ data: [], skippedLockedIds: [] })
  api.deleteTodo.mockResolvedValue(undefined)
  api.restoreTodo.mockResolvedValue(undefined)
})

describe.each(['team', 'organization'] as const)('TodoListTable の選択の保持（%s）', (scopeType) => {
  it('AC-1/AC-2: ページを送っても選択が残り、表示外の件数を出し、戻るとチェック済み', async () => {
    const w = await mountTable(scopeType)
    await toggle(w, 1)
    expect(w.get(COUNT).text()).toBe('1件選択中')

    await goToPage(w, 1)
    expect(selectedIds(w)).toEqual([1])
    expect(w.get(COUNT).text()).toBe('1件選択中（うち1件は表示外）')

    await toggle(w, 1)
    expect(selectedIds(w)).toEqual([1, 3])
    expect(w.get(COUNT).text()).toBe('2件選択中（うち1件は表示外）')

    await goToPage(w, 0)
    expect(checkboxes(w)[1]!.element.checked).toBe(true)
    expect(checkboxes(w)[2]!.element.checked).toBe(false)
    w.unmount()
  })

  it('AC-1: 並び替え・絞り込み・表示件数の変更のあとも選択が残る', async () => {
    const w = await mountTable(scopeType)
    await toggle(w, 1)
    api.listTodos.mockResolvedValue(success(page2))

    w.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'PRIORITY')
    await flush()
    expect(selectedIds(w)).toEqual([1])

    w.findAllComponents({ name: 'Select' })[0]!.vm.$emit('update:modelValue', 'OPEN')
    await flush()
    expect(selectedIds(w)).toEqual([1])

    await goToPage(w, 0, 50)
    expect(selectedIds(w)).toEqual([1])
    expect(w.get(COUNT).text()).toBe('1件選択中（うち1件は表示外）')
    w.unmount()
  })

  it('AC-3: 「選択を解除」は表示外も含めて全部外し、API を呼ばない', async () => {
    const w = await mountTable(scopeType)
    expect(w.find(BAR).exists()).toBe(false)
    await selectThenLeave(w)
    await toggle(w, 1)
    const listCalls = api.listTodos.mock.calls.length

    await click(w, CLEAR)

    expect(selectedIds(w)).toEqual([])
    expect(w.find(BAR).exists()).toBe(false)
    expect(api.listTodos).toHaveBeenCalledTimes(listCalls)
    expect(api.bulkChangeTodoStatus).not.toHaveBeenCalled()
    w.unmount()
  })

  it('AC-4: 表示外を含む完了は、件数入りの確認を出し、承諾するまで API を呼ばない', async () => {
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await toggle(w, 1)

    await click(w, COMPLETE)

    expect(confirmRequire).toHaveBeenCalledTimes(1)
    const options = confirmOptions()
    expect(options.group).toBeUndefined()
    expect(options.header).toBe('まとめて完了にする')
    expect(options.message).toBe('選択中の2件を完了にします（うち1件は表示外）。よろしいですか？')
    expect(options.acceptProps.label).toBe('完了にする')
    expect(options.acceptProps.severity).not.toBe('danger')
    expect(options.rejectProps.label).toBe('キャンセル')
    expect(api.bulkChangeTodoStatus).not.toHaveBeenCalled()

    // 取り消し・閉じる
    options.reject?.()
    await flush()
    expect(api.bulkChangeTodoStatus).not.toHaveBeenCalled()
    expect(selectedIds(w)).toEqual([1, 3])
    w.unmount()
  })

  it('AC-4: 承諾で、確認を開いた時点の選択全件の ID を送る', async () => {
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await toggle(w, 1)
    await click(w, COMPLETE)

    await toggle(w, 2)
    confirmOptions().accept()
    await flush()

    expect(api.bulkChangeTodoStatus).toHaveBeenCalledWith(scopeType, 'scope-a', [1, 3], 'COMPLETED')
    // 確認を開いたあとに選んだ行は、変更していないので選択に残る
    expect(selectedIds(w)).toEqual([4])
    w.unmount()
  })

  it('AC-4: 確認を開いたまま破棄されたら確認を閉じ、承諾しても API を呼ばない', async () => {
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await click(w, COMPLETE)

    w.unmount()

    expect(confirmClose).toHaveBeenCalledTimes(1)
    confirmOptions().accept()
    await flush()
    expect(api.bulkChangeTodoStatus).not.toHaveBeenCalled()
  })

  it('AC-4: 確認を開いていなければ、破棄で他の確認画面を閉じない', async () => {
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    w.unmount()
    expect(confirmClose).not.toHaveBeenCalled()
  })

  it.each(['onHide', 'reject', 'accept'] as const)('AC-4: 確認が %s で終わったあとの破棄では閉じない', async (end) => {
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await click(w, COMPLETE)
    confirmOptions()[end]!()
    await flush()

    w.unmount()

    expect(confirmClose).not.toHaveBeenCalled()
  })

  it('AC-4: 表示外が0件なら確認なしで即実行する', async () => {
    const w = await mountTable(scopeType)
    await toggle(w, 1)

    await click(w, COMPLETE)

    expect(confirmRequire).not.toHaveBeenCalled()
    expect(api.bulkChangeTodoStatus).toHaveBeenCalledWith(scopeType, 'scope-a', [1], 'COMPLETED')
    w.unmount()
  })

  it('AC-4: 一覧の応答待ちの間は完了にできず、応答後は表示外の件数入りの確認を出す', async () => {
    const w = await mountTable(scopeType)
    await toggle(w, 0)
    let resolvePage!: (value: ReturnType<typeof success>) => void
    api.listTodos.mockReturnValueOnce(new Promise((resolve) => (resolvePage = resolve)))
    await goToPage(w, 1)

    expect(w.get(COMPLETE).attributes('disabled')).toBeDefined()
    await click(w, COMPLETE)
    expect(confirmRequire).not.toHaveBeenCalled()
    expect(api.bulkChangeTodoStatus).not.toHaveBeenCalled()
    expect(w.get(CLEAR).attributes('disabled')).toBeUndefined()

    resolvePage(success(page2))
    await flush()

    expect(w.get(COMPLETE).attributes('disabled')).toBeUndefined()
    await click(w, COMPLETE)
    expect(confirmOptions().message).toBe('選択中の2件を完了にします（うち2件は表示外）。よろしいですか？')
    expect(api.bulkChangeTodoStatus).not.toHaveBeenCalled()
    w.unmount()
  })

  it('AC-4: 承諾は1回だけ有効で、続けて呼んでも API は1回', async () => {
    api.bulkChangeTodoStatus.mockRejectedValue(new Error('failed'))
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await click(w, COMPLETE)

    confirmOptions().accept()
    confirmOptions().accept()
    await flush()
    // 送信が終わったあと（閉じる動きの間）の承諾も無効
    confirmOptions().accept()
    await flush()

    expect(api.bulkChangeTodoStatus).toHaveBeenCalledTimes(1)
    expect(notification.error).toHaveBeenCalledTimes(1)
    w.unmount()
  })

  it('AC-4: 閉じたあとの承諾は無効', async () => {
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await click(w, COMPLETE)

    confirmOptions().onHide?.()
    confirmOptions().accept()
    await flush()

    expect(api.bulkChangeTodoStatus).not.toHaveBeenCalled()
    w.unmount()
  })

  it('AC-4: 送信中は完了を無効にして二重に送らず、選択の操作はできる', async () => {
    let resolveBulk!: (value: { data: never[]; skippedLockedIds: number[] }) => void
    api.bulkChangeTodoStatus.mockReturnValue(new Promise((resolve) => (resolveBulk = resolve)))
    const w = await mountTable(scopeType)
    await toggle(w, 1)

    const button = w.get(COMPLETE)
    button.element.dispatchEvent(new MouseEvent('click'))
    button.element.dispatchEvent(new MouseEvent('click'))
    await flush()

    expect(api.bulkChangeTodoStatus).toHaveBeenCalledTimes(1)
    expect(w.get(COMPLETE).attributes('disabled')).toBeDefined()
    expect(w.get(CLEAR).attributes('disabled')).toBeUndefined()
    await toggle(w, 2)
    expect(selectedIds(w)).toEqual([1, 2])

    resolveBulk({ data: [], skippedLockedIds: [1] })
    await flush()
    expect(w.get(COMPLETE).attributes('disabled')).toBeUndefined()
    w.unmount()
  })

  it('AC-4: 失敗したあとはもう一度送れる', async () => {
    api.bulkChangeTodoStatus.mockRejectedValueOnce(new Error('failed'))
    const w = await mountTable(scopeType)
    await toggle(w, 1)

    await click(w, COMPLETE)
    await click(w, COMPLETE)

    expect(api.bulkChangeTodoStatus).toHaveBeenCalledTimes(2)
    w.unmount()
  })

  it('AC-5: 削除に成功した行だけ選択から外れ、再取得が遅くても外れ、元に戻しても復活しない', async () => {
    const w = await mountTable(scopeType)
    await toggle(w, 1)
    await toggle(w, 2)
    let resolveReload!: (value: ReturnType<typeof success>) => void
    api.listTodos.mockReturnValueOnce(new Promise((resolve) => (resolveReload = resolve)))

    await click(w, '[data-testid="team-todo-delete-1"]')
    // 再取得の応答待ちの時点で外れている
    expect(selectedIds(w)).toEqual([2])
    resolveReload(success([row(2)]))
    await flush()

    await (showUndoToast.mock.calls[0]![0] as { onUndo: () => Promise<void> }).onUndo()
    await flush()
    expect(api.restoreTodo).toHaveBeenCalled()
    expect(selectedIds(w)).toEqual([2])
    w.unmount()
  })

  it('AC-5: 削除に失敗したら選択を変えない', async () => {
    api.deleteTodo.mockRejectedValue(new Error('failed'))
    const w = await mountTable(scopeType)
    await toggle(w, 1)

    await click(w, '[data-testid="team-todo-delete-1"]')

    expect(selectedIds(w)).toEqual([1])
    w.unmount()
  })

  it('AC-6: 全選択は表示中の行だけを足し引きし、他ページの選択を消さない', async () => {
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    expect(checkboxes(w)[0]!.element.checked).toBe(false)

    await toggle(w, 1)
    await toggle(w, 0)
    expect(selectedIds(w)).toEqual([1, 3, 4])
    expect(checkboxes(w)[0]!.element.checked).toBe(true)

    await toggle(w, 0)
    expect(selectedIds(w)).toEqual([1])
    expect(checkboxes(w)[0]!.element.checked).toBe(false)
    w.unmount()
  })

  it('AC-6: 表示中の行が無ければ、全選択はチェックしない', async () => {
    const w = await mountTable(scopeType)
    await toggle(w, 1)
    api.listTodos.mockResolvedValue(success([], 0))

    await goToPage(w, 1)

    expect(checkboxes(w)[0]!.element.checked).toBe(false)
    expect(selectedIds(w)).toEqual([1])
    w.unmount()
  })

  it('AC-7: 一括変更後、変更済みは外れ、スキップされた行は表示外でも残る', async () => {
    api.bulkChangeTodoStatus.mockResolvedValue({ data: [{ id: 3 }], skippedLockedIds: [1] })
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await toggle(w, 1)
    await click(w, COMPLETE)

    confirmOptions().accept()
    await flush()

    expect(selectedIds(w)).toEqual([1])
    expect(w.get(COUNT).text()).toBe('1件選択中（うち1件は表示外）')
    w.unmount()
  })

  it('AC-7: 一括変更が失敗したら選択を変えない', async () => {
    api.bulkChangeTodoStatus.mockRejectedValue(new Error('failed'))
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await click(w, COMPLETE)

    confirmOptions().accept()
    await flush()

    expect(notification.error).toHaveBeenCalled()
    expect(selectedIds(w)).toEqual([1])
    w.unmount()
  })

  it('AC-8: 50件までは実行でき、51件以上は無効にして上限を出す（分割しない）', async () => {
    const many = Array.from({ length: 51 }, (_, i) => row(i + 1))
    api.listTodos.mockResolvedValue(success(many, 51))
    const w = await mountTable(scopeType)

    table(w).vm.$emit('update:selection', many.slice(0, 50))
    await flush()
    expect(w.get(COMPLETE).attributes('disabled')).toBeUndefined()
    expect(w.find(LIMIT).exists()).toBe(false)

    table(w).vm.$emit('update:selection', many)
    await flush()
    expect(w.get(COMPLETE).attributes('disabled')).toBeDefined()
    expect(w.get(LIMIT).text()).toBe('一括変更は50件までです')
    await click(w, COMPLETE)
    expect(api.bulkChangeTodoStatus).not.toHaveBeenCalled()
    expect(confirmRequire).not.toHaveBeenCalled()
    w.unmount()
  })

  it('AC-9: 取り直すと選択中の行は最新のものになり、表示外の行はそのまま', async () => {
    const w = await mountTable(scopeType)
    await selectThenLeave(w)
    await toggle(w, 1)
    api.listTodos.mockResolvedValue(success([row(3, 'NEW 3'), row(4)]))

    await (w.vm as unknown as { refresh: () => Promise<boolean> }).refresh()
    await flush()

    expect(table(w).props('selection')).toEqual([row(1), row(3, 'NEW 3')])
    w.unmount()
  })

  it('AC-9: 古い取得の応答は選択中の行に反映しない', async () => {
    const w = await mountTable(scopeType)
    await toggle(w, 1)
    let resolveOlder!: (value: ReturnType<typeof success>) => void
    api.listTodos
      .mockReturnValueOnce(new Promise((resolve) => (resolveOlder = resolve)))
      .mockResolvedValue(success([row(1, 'LATEST 1')]))
    await goToPage(w, 0)
    await goToPage(w, 0)

    resolveOlder(success([row(1, 'STALE 1')]))
    await flush()

    expect(table(w).props('selection')).toEqual([row(1, 'LATEST 1')])
    w.unmount()
  })
})
