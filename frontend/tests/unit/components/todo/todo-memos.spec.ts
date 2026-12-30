// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import TodoSharedMemo from '~/components/todo/TodoSharedMemo.vue'
import TodoPersonalMemo from '~/components/todo/TodoPersonalMemo.vue'
import TodoProgressControl from '~/components/todo/TodoProgressControl.vue'
import TeamTodo from '~/pages/teams/[slug]/todos/[todoId].vue'
import OrgTodo from '~/pages/organizations/[slug]/todos/[todoId].vue'
import { useTodoMemo } from '~/composables/useTodoMemo'

/**
 * CMP-261227-0056 AC-1〜AC-8: TODO の共有メモ・個人メモ。
 * useApi の層に、実際の BE（Team/OrgTodoController・SharedMemoEntryResponse・PersonalMemoRequest）と
 * 同じパス・メソッド・検証・項目名で応える偽サーバーを置く。違うパスを呼ぶと、BE と同じく TODO_060 ではない 404 になる。
 */
interface MemoRow { id: number, userId: number, memo: string, editable: boolean, ownMemo: boolean }
interface Call { method: string, url: string, body?: { memo?: string, quotedEntryId?: number } }

const server = vi.hoisted(() => ({
  calls: [] as unknown[],
  handle: (() => undefined) as (method: string, url: string, body?: unknown) => unknown,
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))
const captureQuiet = vi.hoisted(() => vi.fn())
const route = vi.hoisted(() => ({ params: { slug: 'reds', todoId: '1' }, query: {}, path: '/' }))

mockNuxtImport('useApi', () => () => async (url: string, options: { method?: string, body?: unknown } = {}) => {
  const method = options.method ?? 'GET'
  server.calls.push({ method, url, ...(options.body === undefined ? {} : { body: options.body }) })
  return await server.handle(method, url, options.body)
})
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet }))
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(false), loadPermissions: vi.fn() }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 } }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: () => '', formatDateTime: () => '', userTimezone: ref('Asia/Tokyo') }))

const httpError = (status: number, code: string) =>
  Object.assign(new Error(`HTTP ${status}`), { status, statusCode: status, data: { error: { code, message: code, fieldErrors: [] } } })
const calls = () => server.calls as Call[]
const callsOf = (method: string) => calls().filter(c => c.method === method)

/** 偽サーバーの状態。 */
let rows: MemoRow[]
let todoOverride: Record<string, unknown> = {}
let personal: Record<string, string>
/** 次の応答を差し替える（1回だけ）。Promise を返せば応答を待たせられる。 */
let intercept: ((method: string, url: string, body?: unknown) => unknown) | null

const PATH = /^\/api\/v1\/(teams|organizations)\/([^/]+)\/todos\/(\d+)\/(memos|my-memo)(?:\/(\d+))?(?:\?(.*))?$/

function respond(method: string, url: string, body?: unknown): unknown {
  if (method === 'GET' && /^\/api\/v1\/(teams|organizations)\/[^/]+\/todos\/\d+$/.test(url)) {
    return { data: { id: 1, content: { title: 'T' }, status: 'OPEN', priority: 'LOW', assignees: [], ...todoOverride } }
  }
  const match = PATH.exec(url)
  if (!match) throw httpError(404, 'COMMON_005')
  const [, , , todoId, resource, memoId, search] = match
  const memo = (body as { memo?: string } | undefined)?.memo
  if (method !== 'GET' && method !== 'DELETE' && (!memo?.trim() || memo.length > (resource === 'memos' ? 2000 : 5000))) {
    throw httpError(400, 'COMMON_001')
  }
  if (resource === 'my-memo') {
    if (method === 'PUT') personal[todoId!] = memo!
    else if (personal[todoId!] === undefined) throw httpError(404, 'TODO_060')
    if (method === 'DELETE') {
      Reflect.deleteProperty(personal, todoId!)
      return undefined
    }
    return { data: { id: 1, todoId: Number(todoId), memo: personal[todoId!], createdAt: '', updatedAt: '' } }
  }
  if (method === 'GET') {
    const query = new URLSearchParams(search)
    const page = Number(query.get('page') ?? 0)
    const size = Number(query.get('size') ?? 20)
    return { data: rows.slice(page * size, (page + 1) * size).map(toEntry), meta: { total: rows.length, page, size, totalPages: Math.ceil(rows.length / size) } }
  }
  if (method === 'POST') {
    const row = own(Math.max(0, ...rows.map(r => r.id)) + 1, memo!)
    rows.push(row)
    return { data: toEntry(row) }
  }
  const row = rows.find(r => r.id === Number(memoId))
  if (!row) throw httpError(404, 'TODO_050')
  if (method === 'DELETE') {
    rows = rows.filter(r => r !== row)
    return undefined
  }
  row.memo = memo!
  return { data: toEntry(row) }
}

const toEntry = (row: MemoRow) => ({ ...row, todoId: 1, userDisplayName: `U${row.userId}`, quotedEntryId: null, quotedMemoPreview: null, createdAt: '2026-12-26T00:05:00', updatedAt: '2026-12-26T00:05:00', deletedAt: null })
const own = (id: number, memo = `M${id}`): MemoRow => ({ id, userId: 1, memo, editable: true, ownMemo: true })
const others = (count: number): MemoRow[] => Array.from({ length: count }, (_, i) => ({ id: i + 1, userId: 2, memo: `M${i + 1}`, editable: true, ownMemo: false }))

const read = (name: string) => JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/ja/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Record<string, unknown>
const i18n = createI18n({ legacy: false, locale: 'ja', messages: { ja: { ...read('common'), ...read('todo_page') } } as never })
const Button = defineComponent({ name: 'ButtonStub', props: { label: { type: String, default: '' } }, setup: p => () => h('button', { type: 'button' }, p.label) })
const Skeleton = defineComponent({ name: 'SkeletonStub', setup: () => () => h('div', { class: 'skeleton' }) })

const SCOPE = { scopeType: 'team' as const, scopeId: 'reds', todoId: 1 }
async function render(component: Parameters<typeof mount>[0], props: Record<string, unknown> = SCOPE) {
  const wrapper = mount(component, { props, global: { plugins: [i18n], stubs: { Button, Skeleton, teleport: true } } })
  await flushPromises()
  return wrapper
}
const button = (w: VueWrapper, label: string) => w.findAll('button').filter(b => b.text() === label)
const has = (w: VueWrapper, id: string) => w.find(`[data-testid="${id}"]`).exists()
const click = async (w: VueWrapper, id: string) => {
  await w.get(`[data-testid="${id}"]`).trigger('click')
  await flushPromises()
}
const deferred = () => {
  let release!: (value?: unknown) => void
  let fail!: (reason: unknown) => void
  const promise = new Promise((yes, no) => { release = yes; fail = no })
  return { promise, release, fail }
}

beforeEach(() => {
  route.params.todoId = '1'
  vi.clearAllMocks()
  server.calls = []
  rows = []
  todoOverride = {}
  personal = {}
  intercept = null
  server.handle = (method, url, body) => {
    const once = intercept
    intercept = null
    return once ? once(method, url, body) : respond(method, url, body)
  }
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
})
afterEach(() => { vi.useRealTimers() })

describe('AC-1: メモの API は BE の /memos と /my-memo を呼ぶ', () => {
  it.each([['team', 'teams'], ['organization', 'organizations']] as const)('%s', async (scope, segment) => {
    const api = useTodoMemo()
    const base = `/api/v1/${segment}/reds/todos/7`
    await api.createSharedMemo(scope, 'reds', 7, { memo: 'A', quotedEntryId: 3 })
    await api.getSharedMemos(scope, 'reds', 7, 0)
    await api.updateSharedMemo(scope, 'reds', 7, 1, { memo: 'B' })
    await api.deleteSharedMemo(scope, 'reds', 7, 1)
    await api.upsertPersonalMemo(scope, 'reds', 7, { memo: 'C' })
    await api.getPersonalMemo(scope, 'reds', 7)
    await api.deletePersonalMemo(scope, 'reds', 7)
    expect(calls()).toEqual([
      { method: 'POST', url: `${base}/memos`, body: { memo: 'A', quotedEntryId: 3 } },
      { method: 'GET', url: `${base}/memos?page=0&size=20` },
      { method: 'PUT', url: `${base}/memos/1`, body: { memo: 'B' } },
      { method: 'DELETE', url: `${base}/memos/1` },
      { method: 'PUT', url: `${base}/my-memo`, body: { memo: 'C' } },
      { method: 'GET', url: `${base}/my-memo` },
      { method: 'DELETE', url: `${base}/my-memo` },
    ])
  })
})

describe('共有メモ', () => {
  // 編集欄は一覧の中、投稿欄は末尾にある
  const editor = (w: VueWrapper) => w.findAll('textarea')[0]!
  const composer = (w: VueWrapper) => w.findAll('textarea').at(-1)!
  const post = async (w: VueWrapper, memo: string) => {
    await composer(w).setValue(memo)
    await button(w, '送信')[0]!.trigger('click')
    await flushPromises()
  }

  it.each([
    ['自分の24時間以内', { ownMemo: true, editable: true }, 1, 1],
    ['自分の24時間超', { ownMemo: true, editable: false }, 0, 1],
    ['他人の24時間以内', { ownMemo: false, editable: true }, 0, 0],
    ['他人の24時間超', { ownMemo: false, editable: false }, 0, 0],
  ])('AC-2: %sのメモに出る編集・削除', async (_, flags, edit, remove) => {
    rows = [{ ...own(1), ...flags }]
    const w = await render(TodoSharedMemo)
    expect(w.text()).toContain('M1')
    expect(button(w, '編集')).toHaveLength(edit)
    expect(button(w, '削除')).toHaveLength(remove)
  })

  it.each([19, 20, 21, 40])('AC-3: 既に%i件あるとき、投稿後は自分の投稿が見える頁になる', async (count) => {
    rows = others(count)
    const w = await render(TodoSharedMemo)
    await post(w, '自分の投稿')
    expect(w.text()).toContain('自分の投稿')
    expect((composer(w).element as HTMLTextAreaElement).value).toBe('')
  })

  it('AC-3: 他の人の投稿で件数が増えていても、自分の投稿が見える頁になる', async () => {
    rows = others(19)
    const w = await render(TodoSharedMemo)
    rows.push(...others(23).slice(19))
    await post(w, '自分の投稿')
    expect(w.text()).toContain('自分の投稿')
  })

  it('AC-3: 最終頁の最後の1件を消すと前の頁に移る', async () => {
    rows = [...others(20), own(21)]
    const w = await render(TodoSharedMemo)
    await button(w, '2')[0]!.trigger('click')
    await flushPromises()
    await button(w, '削除')[0]!.trigger('click')
    await button(w, '削除').at(-1)!.trigger('click')
    await flushPromises()
    expect(callsOf('DELETE')).toHaveLength(1)
    expect(w.text()).toContain('M20')
    expect(w.text()).not.toContain('共有メモがまだありません')
  })

  it('AC-4: 取得失敗は0件と区別し、再試行で一覧が出る', async () => {
    rows = [own(1)]
    intercept = () => { throw httpError(500, 'COMMON_999') }
    const w = await render(TodoSharedMemo)
    expect(has(w, 'shared-memo-load-error')).toBe(true)
    expect(w.text()).not.toContain('共有メモがまだありません')
    expect(captureQuiet).toHaveBeenCalledTimes(1)
    await click(w, 'shared-memo-load-error-retry')
    expect(has(w, 'shared-memo-load-error')).toBe(false)
    expect(w.text()).toContain('M1')
  })

  it('AC-4: 0件は従来の文を出す', async () => {
    const w = await render(TodoSharedMemo)
    expect(w.text()).toContain('共有メモがまだありません')
    expect(has(w, 'shared-memo-load-error')).toBe(false)
  })

  it('AC-4: 頁を続けて選ぶと、遅れて届いた前の頁で上書きしない', async () => {
    rows = others(41)
    const w = await render(TodoSharedMemo)
    const slow = deferred()
    intercept = async (method, url) => { await slow.promise; return respond(method, url) }
    const [second, third] = [button(w, '2')[0]!, button(w, '3')[0]!]
    await second.trigger('click')
    await third.trigger('click')
    await flushPromises()
    slow.release()
    await flushPromises()
    expect(w.text()).toContain('M41')
    expect(w.text()).not.toContain('M21')
  })

  it('AC-9: 記号を含むメモを原文のまま表示・編集・引用・送信する', async () => {
    const memo = '<b>A & B</b> "x" \'y\' &amp;'
    rows = [own(1, memo)]
    const w = await render(TodoSharedMemo)
    expect(w.text()).toContain(memo)
    await button(w, '引用して返信')[0]!.trigger('click')
    expect(w.text().split(memo)).toHaveLength(3)
    await button(w, '編集')[0]!.trigger('click')
    expect((editor(w).element as HTMLTextAreaElement).value).toBe(memo)
    await editor(w).setValue(`${memo}!`)
    await button(w, '保存')[0]!.trigger('click')
    await flushPromises()
    expect(callsOf('PUT')[0]!.body).toEqual({ memo: `${memo}!` })
    await post(w, memo)
    expect(callsOf('POST')[0]!.body).toEqual({ memo, quotedEntryId: 1 })
  })

  it('AC-2: 投稿・編集とも 2000 文字まで入力でき、編集は空白だけでは保存できない', async () => {
    rows = [own(1)]
    const w = await render(TodoSharedMemo)
    await button(w, '編集')[0]!.trigger('click')
    expect([composer, editor].map(s => s(w).attributes('maxlength'))).toEqual(['2000', '2000'])
    await editor(w).setValue(' \n ')
    expect(button(w, '保存')[0]!.attributes('disabled')).toBeDefined()
  })
})

describe('共有メモの二重送信', () => {
  const start = async (kind: '編集' | '削除') => {
    rows = [own(1)]
    const w = await render(TodoSharedMemo)
    await button(w, kind)[0]!.trigger('click')
    if (kind === '編集') await w.findAll('textarea')[0]!.setValue('直した文')
    return { w, send: () => (kind === '編集' ? button(w, '保存')[0]! : button(w, '削除').at(-1)!) }
  }

  it.each([['編集', 'PUT'], ['削除', 'DELETE']] as const)('AC-2: %sは応答を待つ間に連打しても1回だけ送り、失敗したら内容を保ったまま再び押せる', async (kind, method) => {
    const { w, send } = await start(kind)
    const slow = deferred()
    intercept = () => slow.promise
    // 無効化が画面に反映される前の連打も含む
    const element = send().element as HTMLButtonElement
    for (let i = 0; i < 4; i++) element.click()
    await flushPromises()
    element.click()
    expect(callsOf(method)).toHaveLength(1)
    expect([send(), button(w, 'キャンセル')[0]!].map(b => b.attributes('disabled') !== undefined)).toEqual([true, true])
    slow.fail(httpError(500, 'COMMON_999'))
    await flushPromises()
    expect(notify.error).toHaveBeenCalledTimes(1)
    if (kind === '編集') expect((w.findAll('textarea')[0]!.element as HTMLTextAreaElement).value).toBe('直した文')
    expect(send().attributes('disabled')).toBeUndefined()
    await send().trigger('click')
    await flushPromises()
    expect(callsOf(method)).toHaveLength(2)
    expect(rows.map(x => x.memo)).toEqual(kind === '編集' ? ['直した文'] : [])
    expect(button(w, 'キャンセル')).toEqual([])
  })
})

describe.each([['チーム', TeamTodo, 'teams'], ['組織', OrgTodo, 'organizations']] as const)('%sの詳細画面のタブ切替', (_, page, segment) => {
  const pass = (name: string) => defineComponent({ name, setup: (_, { slots }) => () => h('div', slots.default?.()) })
  const stubs = {
    Button, Skeleton, teleport: true, SectionCard: pass('SectionCard'),
    PageHeader: pass('PageHeader'), Dialog: true, Avatar: true, TodoForm: pass('TodoForm'), TodoComments: true, TodoHandoffTimeline: true,
    TodoHandoffDialog: true, TodoStatusLabelSelect: true, TodoStatusLabelBadge: true, TodoPriorityBadge: true, TodoProgressControl,
  }
  const open = async () => {
    const wrapper = mount(page, { global: { plugins: [i18n], stubs } })
    await flushPromises()
    return wrapper
  }
  const go = async (w: VueWrapper, name: '進捗' | '共有メモ' | '個人メモ（自分だけ見えます）') => {
    await button(w, name)[0]!.trigger('click')
    await flushPromises()
  }
  const personalTab = '個人メモ（自分だけ見えます）'
  const field = (w: VueWrapper, id: string) => (w.get(`[data-testid="${id}"]`).element as HTMLTextAreaElement).value
  const memoCalls = (kind: string) => calls().filter(c => c.url.includes(`/${kind}`)).map(c => c.method)
  const warns = () => {
    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    return event.defaultPrevented
  }

  // CMP-261230-1248: 編集と計算方法の切替は「内容を直す」操作。直せない人に出すと BE が 403 を返すだけになる
  it.each([
    ['担当者', { assignees: [{ userId: 1, displayName: 'U1' }] }, true],
    ['作成者', { audit: { createdBy: { id: 1, displayName: 'U1' } } }, true],
    ['そのほかの一般メンバー', { audit: { createdBy: { id: 2, displayName: 'U2' } }, assignees: [{ userId: 3, displayName: 'U3' }] }, false],
  ])('編集ボタンと進捗の計算方法の切替を出すか: %s', async (_who, override, expected) => {
    todoOverride = override
    const w = await open()
    expect(w.findComponent({ name: 'TodoProgressControl' }).props('canSwitchMode')).toBe(expected)
    expect(button(w, '編集')).toHaveLength(expected ? 1 : 0)
  })

  it('AC-6: 共有メモの下書き・引用・編集中の文は、別のタブから戻っても残り、一覧は骨組みを出さずに取り直す', async () => {
    rows = [own(1), own(2)]
    const w = await open()
    expect(memoCalls('memos')).toEqual([])
    await go(w, '共有メモ')
    await button(w, '引用して返信')[0]!.trigger('click')
    await button(w, '編集')[1]!.trigger('click')
    await w.get('[data-testid="shared-memo-edit-input"]').setValue('編集の途中')
    await w.get('[data-testid="shared-memo-input"]').setValue('下書き')
    await go(w, '進捗')
    await go(w, personalTab)
    rows.push(own(3, '他の端末から'))
    const slow = deferred()
    intercept = async (method, url) => { await slow.promise; return respond(method, url) }
    await go(w, '共有メモ')
    expect(w.find('.skeleton').exists()).toBe(false)
    slow.release()
    await flushPromises()
    expect(w.text()).toContain('他の端末から')
    expect(field(w, 'shared-memo-edit-input')).toBe('編集の途中')
    expect(field(w, 'shared-memo-input')).toBe('下書き')
    expect(w.text().split('M1')).toHaveLength(3)
    expect(memoCalls('memos')).toEqual(['GET', 'GET'])
  })

  it('AC-6: 戻ったときの取り直しで、編集中のメモが消えていても書きかけは消さない。取り直しの失敗は一覧を残して知らせる', async () => {
    rows = [own(1)]
    const w = await open()
    await go(w, '共有メモ')
    await button(w, '編集')[0]!.trigger('click')
    await w.get('[data-testid="shared-memo-edit-input"]').setValue('編集の途中')
    await go(w, '進捗')
    rows = []
    await go(w, '共有メモ')
    expect(field(w, 'shared-memo-edit-input')).toBe('編集の途中')
    await go(w, '進捗')
    intercept = () => { throw httpError(500, 'COMMON_999') }
    await go(w, '共有メモ')
    expect(field(w, 'shared-memo-edit-input')).toBe('編集の途中')
    expect(has(w, 'shared-memo-load-error')).toBe(false)
    expect(notify.error.mock.calls).toEqual([['最新の共有メモを取得できませんでした']])
  })

  it('AC-8: 個人メモは隠れるときに未保存分を送り、失敗したらその場で知らせ、戻ると本文と再試行が残る', async () => {
    const w = await open()
    await go(w, personalTab)
    await w.get('[data-testid="personal-memo-input"]').setValue('消えては困る')
    server.handle = (method, url, body) => {
      if (method === 'PUT') throw new TypeError('Failed to fetch')
      return respond(method, url, body)
    }
    await go(w, '共有メモ')
    expect(memoCalls('my-memo')).toEqual(['GET', 'PUT'])
    expect(notify.error.mock.calls).toEqual([['個人メモを保存できませんでした。入力した内容は「個人メモ」タブに残っています。']])
    expect(warns()).toBe(true)
    server.handle = respond
    await go(w, personalTab)
    expect(field(w, 'personal-memo-input')).toBe('消えては困る')
    await click(w, 'personal-memo-save-retry')
    expect(personal).toEqual({ 1: '消えては困る' })
    expect(calls().at(-1)!.url).toBe(`/api/v1/${segment}/reds/todos/1/my-memo`)
    expect(has(w, 'personal-memo-save-error')).toBe(false)
    expect(warns()).toBe(false)
  })

  it('AC-8: 隠れている間の未保存分は画面を離れるときにもう一度送り、警告は外れる', async () => {
    const w = await open()
    await go(w, personalTab)
    await w.get('[data-testid="personal-memo-input"]').setValue('A')
    intercept = () => { throw httpError(500, 'COMMON_999') }
    await go(w, '進捗')
    expect(warns()).toBe(true)
    w.unmount()
    await flushPromises()
    expect(personal).toEqual({ 1: 'A' })
    expect(warns()).toBe(false)
  })

  it('AC-8: 別の TODO を開くと、前の TODO の下書きは出ない', async () => {
    personal = { 2: '2のメモ' }
    const w = await open()
    await go(w, '共有メモ')
    await w.get('[data-testid="shared-memo-input"]').setValue('1の下書き')
    await go(w, personalTab)
    await w.get('[data-testid="personal-memo-input"]').setValue('1のメモ')
    w.unmount()
    route.params.todoId = '2'
    const next = await open()
    await go(next, '共有メモ')
    expect(field(next, 'shared-memo-input')).toBe('')
    await go(next, personalTab)
    expect(field(next, 'personal-memo-input')).toBe('2のメモ')
    expect(personal).toEqual({ 1: '1のメモ', 2: '2のメモ' })
  })

  it('AC-6: TODO の編集・状態変更の後の再取得でも、メモの下書きは消えない', async () => {
    const w = await open()
    await go(w, '共有メモ')
    await w.get('[data-testid="shared-memo-input"]').setValue('下書き')
    w.getComponent({ name: 'TodoForm' }).vm.$emit('saved')
    await flushPromises()
    expect(field(w, 'shared-memo-input')).toBe('下書き')
  })
})

describe('個人メモ', () => {
  const INPUT = 'textarea'
  const url = (id: number) => `/api/v1/teams/reds/todos/${id}/my-memo`
  const value = (w: VueWrapper) => (w.get(INPUT).element as HTMLTextAreaElement).value
  const type = async (w: VueWrapper, text: string, wait = 1000) => {
    await w.get(INPUT).setValue(text)
    vi.advanceTimersByTime(wait)
    await flushPromises()
  }
  /** 再読込・タブ閉じで警告が出るか。 */
  const warns = () => {
    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    return event.defaultPrevented
  }

  it('AC-5: 保存済みのメモを出し、未作成（404 TODO_060）は空の欄にする', async () => {
    personal = { 1: '保存済み' }
    expect(value(await render(TodoPersonalMemo))).toBe('保存済み')
    const w = await render(TodoPersonalMemo, { ...SCOPE, todoId: 2 })
    expect(value(w)).toBe('')
    expect(w.get(INPUT).attributes('maxlength')).toBe('5000')
    expect(has(w, 'personal-memo-load-error')).toBe(false)
    expect(captureQuiet).not.toHaveBeenCalled()
  })

  it.each([[500, 'COMMON_999'], [404, 'TODO_001'], [403, 'COMMON_002']])('AC-5: 取得失敗（%i %s）は入力欄を出さず、再試行で戻る', async (status, code) => {
    personal = { 1: '大事なメモ' }
    intercept = () => { throw httpError(status, code) }
    const w = await render(TodoPersonalMemo)
    expect(w.find('textarea').exists()).toBe(false)
    expect(has(w, 'personal-memo-load-error')).toBe(true)
    expect(captureQuiet).toHaveBeenCalledTimes(1)
    await click(w, 'personal-memo-load-error-retry')
    expect(value(w)).toBe('大事なメモ')
    w.unmount()
    await flushPromises()
    expect(calls().every(c => c.method === 'GET')).toBe(true)
  })

  it('AC-6: 保存失敗は欄のそばに残り、入力を保ち、再試行で保存できる', async () => {
    const w = await render(TodoPersonalMemo)
    intercept = () => { throw httpError(500, 'COMMON_999') }
    await type(w, '消えては困る')
    vi.advanceTimersByTime(60_000)
    await flushPromises()
    expect(has(w, 'personal-memo-save-error')).toBe(true)
    expect(value(w)).toBe('消えては困る')
    expect(w.text()).not.toContain('保存しました')
    await click(w, 'personal-memo-save-retry')
    expect(has(w, 'personal-memo-save-error')).toBe(false)
    expect(w.text()).toContain('保存しました')
    expect(personal).toEqual({ 1: '消えては困る' })
  })

  it('AC-7: 空（空白だけも含む）にすると DELETE を呼び、再読込後も空', async () => {
    personal = { 1: 'A' }
    const w = await render(TodoPersonalMemo)
    await type(w, ' \n ')
    expect(calls().slice(1)).toEqual([{ method: 'DELETE', url: url(1) }])
    expect(w.text()).toContain('保存しました')
    w.unmount()
    expect(value(await render(TodoPersonalMemo))).toBe('')
    expect(callsOf('PUT')).toEqual([])
  })

  it('AC-7: 別の端末で既に消えていた（404 TODO_060）ときも成功として扱う', async () => {
    personal = { 1: 'A' }
    const w = await render(TodoPersonalMemo)
    personal = {}
    await type(w, '')
    expect(has(w, 'personal-memo-save-error')).toBe(false)
    expect(w.text()).toContain('保存しました')
  })

  it('AC-8: 保存は同時に走らせず、保存中の追加入力を最後に保存してから「保存しました」を出す', async () => {
    const w = await render(TodoPersonalMemo)
    const slow = deferred()
    intercept = async (method, path, body) => { await slow.promise; return respond(method, path, body) }
    await type(w, 'A')
    await type(w, 'AB')
    expect(callsOf('PUT').map(c => c.body?.memo)).toEqual(['A'])
    const next = deferred()
    intercept = async (method, path, body) => { await next.promise; return respond(method, path, body) }
    slow.release()
    await flushPromises()
    expect(w.text()).not.toContain('保存しました')
    next.release()
    await flushPromises()
    expect(callsOf('PUT').map(c => c.body?.memo)).toEqual(['A', 'AB'])
    expect(personal).toEqual({ 1: 'AB' })
    expect(w.text()).toContain('保存しました')
  })

  it('AC-8: 自動保存を待たずに離れると、未保存分を送る。変更が無ければ送らない', async () => {
    const w = await render(TodoPersonalMemo)
    await type(w, '離脱直前', 10)
    w.unmount()
    await flushPromises()
    expect(callsOf('PUT')).toEqual([{ method: 'PUT', url: url(1), body: { memo: '離脱直前' } }])
    const again = await render(TodoPersonalMemo)
    expect(value(again)).toBe('離脱直前')
    again.unmount()
    await flushPromises()
    expect(callsOf('PUT')).toHaveLength(1)
  })

  it('AC-8: 保存中に離れても、追加入力を続けて送る', async () => {
    const w = await render(TodoPersonalMemo)
    const slow = deferred()
    intercept = async (method, path, body) => { await slow.promise; return respond(method, path, body) }
    await type(w, 'A')
    await type(w, 'AB', 10)
    w.unmount()
    slow.release()
    await flushPromises()
    expect(personal).toEqual({ 1: 'AB' })
  })

  it('AC-8: 離脱時の保存が終わる前に開き直しても、古い内容を出さない', async () => {
    personal = { 1: '古い' }
    const w = await render(TodoPersonalMemo)
    await type(w, '新しい', 10)
    const slow = deferred()
    intercept = async (method, path, body) => { await slow.promise; return respond(method, path, body) }
    w.unmount()
    const again = await render(TodoPersonalMemo)
    slow.release()
    await flushPromises()
    expect(value(again)).toBe('新しい')
  })

  it('AC-8: 離脱時の保存に失敗したら知らせる', async () => {
    const w = await render(TodoPersonalMemo)
    await type(w, 'A', 10)
    intercept = () => { throw httpError(500, 'COMMON_999') }
    w.unmount()
    await flushPromises()
    expect(notify.error).toHaveBeenCalledTimes(1)
    expect(captureQuiet).toHaveBeenCalledTimes(1)
    expect(warns()).toBe(false)
  })

  it('AC-8: 対象の TODO が替わると、未保存分は元の TODO 宛に送る', async () => {
    personal = { 2: '2のメモ' }
    const w = await render(TodoPersonalMemo)
    await type(w, '1のメモ', 10)
    await w.setProps({ todoId: 2 } as never)
    await flushPromises()
    vi.advanceTimersByTime(5000)
    await flushPromises()
    expect(callsOf('PUT')).toEqual([{ method: 'PUT', url: url(1), body: { memo: '1のメモ' } }])
    expect(personal).toEqual({ 1: '1のメモ', 2: '2のメモ' })
    expect(value(w)).toBe('2のメモ')
  })

  /** 変換中の入力。ブラウザは未確定の文字を欄に出し、isComposing 付きの input を発火する。 */
  const compose = async (w: VueWrapper, text: string) => {
    const input = w.get(INPUT)
    await input.trigger('compositionstart')
    ;(input.element as HTMLTextAreaElement).value = text
    input.element.dispatchEvent(new InputEvent('input', { isComposing: true, bubbles: true }))
    await flushPromises()
  }

  it('AC-8: 変換中に手が止まっても「保存しました」を出さず、未確定の間は警告し、確定したら保存する', async () => {
    personal = { 1: 'A' }
    const w = await render(TodoPersonalMemo)
    await compose(w, 'Aにほん')
    vi.advanceTimersByTime(1000)
    await flushPromises()
    expect(callsOf('PUT')).toEqual([])
    expect(w.text()).not.toContain('保存しました')
    expect(warns()).toBe(true)
    ;(w.get(INPUT).element as HTMLTextAreaElement).value = 'A日本'
    await w.get(INPUT).trigger('compositionend')
    vi.advanceTimersByTime(1000)
    await flushPromises()
    expect(personal).toEqual({ 1: 'A日本' })
    expect(w.text()).toContain('保存しました')
    expect(warns()).toBe(false)
  })

  it('AC-8: 変換を始める前に確定していた分は、変換中でも保存し、変換が残る間は「保存しました」を出さない', async () => {
    const w = await render(TodoPersonalMemo)
    await type(w, '確定', 10)
    await compose(w, '確定みかくてい')
    vi.advanceTimersByTime(1000)
    await flushPromises()
    expect(personal).toEqual({ 1: '確定' })
    expect(w.text()).not.toContain('保存しました')
    expect(value(w)).toBe('確定みかくてい')
  })

  it('AC-8: 変換中に離れても、確定済みの分は送る', async () => {
    const w = await render(TodoPersonalMemo)
    await type(w, '確定', 10)
    await compose(w, '確定みかくてい')
    w.unmount()
    await flushPromises()
    expect(personal).toEqual({ 1: '確定' })
    expect(warns()).toBe(false)
  })

  it('AC-8: 入力を元に戻したときは何も送らず「保存しました」も出さず、その後の入力は保存する', async () => {
    const w = await render(TodoPersonalMemo)
    await type(w, 'A', 10)
    await type(w, '')
    expect(calls().map(c => c.method)).toEqual(['GET'])
    expect(w.text()).not.toContain('保存しました')
    await type(w, 'B')
    expect(personal).toEqual({ 1: 'B' })
    expect(w.text()).toContain('保存しました')
  })

  it('AC-8: 未保存・保存中・保存失敗中だけ、再読込やタブ閉じで警告し、離れたら警告しない', async () => {
    const w = await render(TodoPersonalMemo)
    expect(warns()).toBe(false)
    await type(w, 'A', 10)
    expect(warns()).toBe(true)
    intercept = () => { throw httpError(500, 'COMMON_999') }
    vi.advanceTimersByTime(1000)
    await flushPromises()
    expect(warns()).toBe(true)
    const slow = deferred()
    intercept = async (method, path, body) => { await slow.promise; return respond(method, path, body) }
    await click(w, 'personal-memo-save-retry')
    expect(warns()).toBe(true)
    slow.release()
    await flushPromises()
    expect(warns()).toBe(false)
    await type(w, 'B', 10)
    w.unmount()
    await flushPromises()
    expect(personal).toEqual({ 1: 'B' })
    expect(warns()).toBe(false)
  })
})
