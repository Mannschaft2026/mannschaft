// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, reactive, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import MyTodos from '~/pages/todos/index.vue'
import { SYSTEM_LABEL_ID, type TodoStatusLabelBucket } from '~/types/todoStatusLabel'

/**
 * CMP-261227-0056 AC-4・AC-10〜AC-14: マイTODO（一覧・看板・ガント）からチーム・組織の TODO を扱う。
 * useApi の層に、実際の BE と同じパスで応える偽サーバーを置く。チームのパスは slug だけを解決し、番号は 404 になる。
 */
interface Label { id: number, name: string, bucket: TodoStatusLabelBucket, color: string | null }
interface Row { id: number, scopeType: string, scopeId: number | null, scopeSlug: string | null, status: string, label: Label | null }
interface Call { method: string, url: string, body?: { status?: string, statusLabelId?: number } }

const server = vi.hoisted(() => ({
  calls: [] as unknown[],
  handle: (() => undefined) as (method: string, url: string, body?: unknown) => unknown,
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))
const captureQuiet = vi.hoisted(() => vi.fn())
const push = vi.hoisted(() => vi.fn())
const showUndoToast = vi.hoisted(() => vi.fn<(options: { summary: string, detail?: string, severity?: string, onUndo: () => Promise<void> }) => void>())

mockNuxtImport('useApi', () => () => async (url: string, options: { method?: string, body?: unknown } = {}) => {
  const method = options.method ?? 'GET'
  server.calls.push({ method, url, ...(options.body === undefined ? {} : { body: options.body }) })
  return await server.handle(method, url, options.body)
})
mockNuxtImport('useRouter', () => () => ({ push, back: vi.fn() }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v, formatDateTime: (v: string) => v, userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useUndoToast', () => () => ({ showUndoToast }))
mockNuxtImport('useHolidays', () => () => ({ getHoliday: () => null }))

interface Scope { id: number, slug: string, name: string, nickname1: null }
/**
 * 所属チーム・組織のストア。実物（useTeamStore / useOrganizationStore）と同じく、取得の失敗は投げずに
 * 一覧を空にして lastFetchError へ残す。
 */
const stores = vi.hoisted(() => ({ team: null as unknown, org: null as unknown }))
mockNuxtImport('useTeamStore', () => () => stores.team)
mockNuxtImport('useOrganizationStore', () => () => stores.org)
function scopeStore<K extends string, F extends string>(listKey: K, fetchKey: F, url: string) {
  const store = reactive<Record<string, unknown>>({ [listKey]: [], lastFetchError: null })
  store[fetchKey] = async () => {
    try {
      store[listKey] = (await server.handle('GET', url) as { data: Scope[] }).data
      store.lastFetchError = null
    }
    catch (error) {
      store[listKey] = []
      store.lastFetchError = error
    }
  }
  return store
}

const httpError = (status: number) =>
  Object.assign(new Error(`HTTP ${status}`), { status, statusCode: status, data: { error: { code: 'COMMON_999', message: 'x', fieldErrors: [] } } })
const calls = () => server.calls as Call[]
const patches = () => calls().filter(c => c.method === 'PATCH')

const SYSTEM: Label[] = [
  { id: SYSTEM_LABEL_ID.OPEN, name: '未着手', bucket: 'OPEN', color: '#94a3b8' },
  { id: SYSTEM_LABEL_ID.IN_PROGRESS, name: '着手中', bucket: 'IN_PROGRESS', color: '#3b82f6' },
  { id: SYSTEM_LABEL_ID.COMPLETED, name: '完了', bucket: 'COMPLETED', color: '#22c55e' },
]
const CUSTOM: Label = { id: 40, name: '確認待ち', bucket: 'IN_PROGRESS', color: '#ff0000' }
const CUSTOM_DONE: Label = { id: 41, name: '納品済み', bucket: 'COMPLETED', color: null }
const LABELS = [...SYSTEM, CUSTOM, CUSTOM_DONE]

let rows: Row[]
/** 論理削除した行（restore で戻る）。 */
let deleted: Row[]
/** 応答を差し替える。undefined を返した要求は通常どおり処理する。 */
let intercept: ((method: string, url: string) => unknown) | null

const row = (id: number, scopeType: string, over: Partial<Row> = {}): Row => ({
  id, scopeType,
  scopeId: { TEAM: 11, ORGANIZATION: 22 }[scopeType] ?? null,
  scopeSlug: { TEAM: 'reds', ORGANIZATION: 'club' }[scopeType] ?? null,
  status: 'OPEN', label: null, ...over,
})
const gantt = (id: number, title: string) => ({ id, title, startDate: '2026-12-01', dueDate: '2026-12-05', progressRate: '0.00', progressManual: false, status: 'OPEN', priority: 'LOW', parentId: null, depth: 0, childIds: [] })
const GANTT: Record<string, ReturnType<typeof gantt>[]> = {
  '/api/v1/todos/gantt': [gantt(101, '個人の課題')],
  '/api/v1/teams/reds/todos/gantt': [gantt(102, 'チームの課題')],
  '/api/v1/organizations/club/todos/gantt': [gantt(103, '組織の課題')],
}

function respond(method: string, url: string, body?: Call['body']): unknown {
  const [path] = url.split('?')
  if (method === 'GET') {
    if (path === '/api/v1/me/teams') return { data: [{ id: 11, slug: 'reds', name: 'Reds', nickname1: null }] }
    if (path === '/api/v1/me/organizations') return { data: [{ id: 22, slug: 'club', name: 'Club', nickname1: null }] }
    if (path === '/api/v1/todos/my') {
      return { data: rows.map(r => ({
        id: r.id, scope: { scopeType: r.scopeType, scopeId: r.scopeId, scopeSlug: r.scopeSlug }, content: { title: `T${r.id}` }, schedule: {}, status: r.status,
        // BE と同じく、ラベルが無ければ SYSTEM 既定を返す
        statusLabel: r.label ?? SYSTEM.find(l => l.bucket === r.status) ?? null, priority: 'LOW', assignees: [],
      })) }
    }
    if (GANTT[path!]) return { data: GANTT[path!] }
    if (['/api/v1/users/me/todo-status-labels', '/api/v1/teams/reds/todo-status-labels', '/api/v1/organizations/club/todo-status-labels'].includes(path!)) return { data: LABELS }
  }
  const personal = /^\/api\/v1\/todos\/(\d+)(\/restore)?$/.exec(url)
  if (personal && method === (personal[2] ? 'POST' : 'DELETE')) {
    const [from, to] = personal[2] ? [deleted, rows] : [rows, deleted]
    const index = from.findIndex(r => r.id === Number(personal[1]))
    if (index < 0) throw httpError(404)
    to.push(...from.splice(index, 1))
    return undefined
  }
  const match = /^\/api\/v1\/(?:(teams\/reds|organizations\/club)\/)?todos\/(\d+)\/status$/.exec(url)
  const target = rows.find(r => r.id === Number(match?.[2]))
  if (method !== 'PATCH' || !match || !target) throw httpError(404)
  const label = LABELS.find(l => l.id === body?.statusLabelId)
  if (label) Object.assign(target, { label, status: label.bucket })
  else {
    target.status = body!.status!
    // AC-16: status だけの変更で、現ラベルのバケットと食い違うときだけ既定に戻す
    if (target.label?.bucket !== target.status) target.label = null
  }
  return { data: { id: target.id, status: target.status } }
}

const read = (name: string) => JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/ja/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Record<string, unknown>
const i18n = createI18n({ legacy: false, locale: 'ja', messages: { ja: { ...read('common'), ...read('todo_page') } } as never })
const box = (name: string) => defineComponent({ name, setup: (_, { slots }) => () => h('div', { 'data-stub': name }, slots.default?.()) })
const stubs = {
  Button: defineComponent({ name: 'ButtonStub', props: { label: { type: String, default: '' } }, setup: p => () => h('button', { type: 'button' }, p.label) }),
  Select: defineComponent({ name: 'Select', props: { options: { type: Array, default: () => [] }, modelValue: { type: String, default: '' } }, emits: ['update:modelValue'], setup: () => () => h('div') }),
  Popover: defineComponent({ name: 'PopoverStub', setup: (_, { slots, expose }) => { expose({ show: () => {}, hide: () => {} }); return () => h('div', { class: 'popover' }, slots.default?.()) } }),
  DashboardWidgetCard: box('DashboardWidgetCard'), ProgressBar: box('ProgressBar'), PageLoading: box('PageLoading'), Skeleton: box('Skeleton'),
  Avatar: box('Avatar'), TodoCreateDialog: box('TodoCreateDialog'), NuxtLink: box('NuxtLink'), Transition: false,
}

async function render() {
  const wrapper = mount(MyTodos, { global: { plugins: [i18n], directives: { tooltip: {} }, stubs } })
  await flushPromises()
  return wrapper
}
const has = (w: VueWrapper, id: string) => w.find(`[data-testid="${id}"]`).exists()
const click = async (w: VueWrapper, selector: string) => {
  await w.get(selector).trigger('click')
  await flushPromises()
}
const card = (w: VueWrapper, id: number) => w.get(`[role="link"][aria-label="T${id}"]`)
const badge = (w: VueWrapper, id: number) => card(w, id).get('button').text()
const checked = (w: VueWrapper, id: number) => (card(w, id).get('input').element as HTMLInputElement).checked
const toggle = async (w: VueWrapper, id: number) => {
  await card(w, id).get('input').trigger('click')
  await flushPromises()
}
const openLabels = async (w: VueWrapper, id: number) => {
  await card(w, id).get('button').trigger('click')
  await flushPromises()
}
const deferred = () => {
  let release!: (value?: unknown) => void
  const promise = new Promise((yes) => { release = yes })
  return { promise, release }
}
const LOAD_FAILED = '一覧の再取得に失敗'

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.setItem('mannschaft:todo:showCompleted', 'true')
  stores.team = scopeStore('myTeams', 'fetchMyTeams', '/api/v1/me/teams')
  stores.org = scopeStore('myOrganizations', 'fetchMyOrganizations', '/api/v1/me/organizations')
  vi.useFakeTimers({ now: new Date('2026-12-26T03:00:00Z'), toFake: ['Date'] })
  server.calls = []
  rows = []
  deleted = []
  intercept = null
  server.handle = (method, url, body) => intercept?.(method, url) ?? respond(method, url, body as Call['body'])
})
afterEach(() => {
  vi.useRealTimers()
  localStorage.clear()
})

describe('ガント', () => {
  const openGantt = async () => {
    const w = await render()
    await click(w, 'button:has(i.pi-chart-bar)')
    return w
  }
  const select = (w: VueWrapper) => w.getComponent({ name: 'Select' })
  const choose = async (w: VueWrapper, value: string) => {
    select(w).vm.$emit('update:modelValue', value)
    await flushPromises()
  }

  it.each([
    ['personal', '/api/v1/todos/gantt', '個人の課題', '/todos/101'],
    ['team:11', '/api/v1/teams/reds/todos/gantt', 'チームの課題', '/teams/reds/todos/102'],
    ['org:22', '/api/v1/organizations/club/todos/gantt', '組織の課題', '/organizations/club/todos/103'],
  ])('AC-10・AC-12: %s を選ぶと TODO が出て、行を押すとその詳細へ行く', async (value, path, title, detail) => {
    const w = await openGantt()
    expect((select(w).props('options') as { value: string }[]).map(o => o.value)).toEqual(['personal', 'team:11', 'org:22'])
    if (value !== 'personal') await choose(w, value)
    expect(calls().map(c => c.url)).toContain(`${path}?from=2026-12-01&to=2026-12-31`)
    expect(w.text()).toContain(title)
    await click(w, `span[title="${title}"]`)
    expect(push.mock.calls).toEqual([[detail]])
  })

  it('AC-11: 取得失敗は0件と区別し、再試行で出る', async () => {
    const w = await openGantt()
    intercept = (_, url) => { if (url.startsWith('/api/v1/teams/reds/todos/gantt')) throw httpError(500) }
    await choose(w, 'team:11')
    expect(has(w, 'my-todo-gantt-error')).toBe(true)
    expect(w.text()).not.toContain('課題がありません')
    expect(captureQuiet).toHaveBeenCalledTimes(1)
    intercept = null
    await click(w, '[data-testid="my-todo-gantt-error-retry"]')
    expect(has(w, 'my-todo-gantt-error')).toBe(false)
    expect(w.text()).toContain('チームの課題')
  })

  it('AC-11: 0件は従来の文を出す', async () => {
    intercept = (_, url) => url.startsWith('/api/v1/todos/gantt') ? { data: [] } : undefined
    const w = await openGantt()
    expect(w.text()).toContain('課題がありません')
    expect(has(w, 'my-todo-gantt-error')).toBe(false)
  })

  it.each(['成功', '失敗'])('AC-11: 切り替えた後に遅れて届いた古い応答（%s）で上書きしない', async (outcome) => {
    const w = await openGantt()
    const slow = deferred()
    intercept = (_, url) => url.startsWith('/api/v1/teams/reds/todos/gantt')
      ? slow.promise.then(() => { if (outcome === '失敗') throw httpError(500); return { data: GANTT['/api/v1/teams/reds/todos/gantt'] } })
      : undefined
    await choose(w, 'team:11')
    await choose(w, 'org:22')
    slow.release()
    await flushPromises()
    expect(w.text()).toContain('組織の課題')
    expect(w.text()).not.toContain('チームの課題')
    expect(has(w, 'my-todo-gantt-error')).toBe(false)
  })

  it('AC-11: 取得済みの個人へ戻したとき、取得中だったチームの読み込み表示を残さない', async () => {
    const w = await openGantt()
    intercept = (_, url) => url.startsWith('/api/v1/teams/reds/todos/gantt') ? new Promise(() => {}) : undefined
    await choose(w, 'team:11')
    await choose(w, 'personal')
    expect(w.text()).toContain('個人の課題')
  })

  it('AC-11: 選んだチームが選択肢に無いときは、0件でなく失敗と見せる', async () => {
    const w = await openGantt()
    await choose(w, 'team:99')
    expect(has(w, 'my-todo-gantt-error')).toBe(true)
    expect(w.text()).not.toContain('課題がありません')
  })

  it('AC-11: 所属チーム・組織を取得できないことを知らせ、再試行で選べるようになる', async () => {
    intercept = (_, url) => { if (url === '/api/v1/me/teams') throw httpError(500) }
    const w = await openGantt()
    expect(has(w, 'my-todo-gantt-scopes-error')).toBe(true)
    expect(w.text()).toContain('個人の課題')
    intercept = null
    await click(w, '[data-testid="my-todo-gantt-scopes-retry"]')
    expect(has(w, 'my-todo-gantt-scopes-error')).toBe(false)
    expect((select(w).props('options') as { value: string }[]).map(o => o.value)).toContain('team:11')
  })
})

describe('一覧', () => {
  it('AC-4: 取得失敗を「すべて完了」と見せず、再試行で一覧が出る', async () => {
    rows = [row(1, 'PERSONAL')]
    intercept = (_, url) => { if (url === '/api/v1/todos/my') throw httpError(500) }
    const w = await render()
    expect(has(w, 'my-todo-load-error')).toBe(true)
    expect(w.text()).not.toContain('TODOはすべて完了しています')
    expect(captureQuiet).toHaveBeenCalledTimes(1)
    intercept = null
    await click(w, '[data-testid="my-todo-load-error-retry"]')
    expect(has(w, 'my-todo-load-error')).toBe(false)
    expect(w.text()).toContain('T1')
  })

  const LABELED: [string, Label | null][] = [['ラベル無し', null], ['SYSTEM', SYSTEM[0]!], ['独自ラベル', CUSTOM]]
  it.each(LABELED)('AC-13: %s をチェックで完了・解除すると、直後も再読込後も状態と札が揃う', async (_, label) => {
    rows = [row(1, 'PERSONAL', { label, status: label?.bucket ?? 'OPEN' })]
    const w = await render()
    for (const [status, name, done] of [['COMPLETED', '完了', true], ['OPEN', '未着手', false]] as const) {
      await toggle(w, 1)
      expect(patches().at(-1)).toEqual({ method: 'PATCH', url: '/api/v1/todos/1/status', body: { status } })
      expect([badge(w, 1), checked(w, 1)]).toEqual([name, done])
      const reloaded = await render()
      expect([badge(reloaded, 1), checked(reloaded, 1)]).toEqual([name, done])
    }
  })

  it('AC-13: 完了の独自ラベルが付いた TODO も、解除すると札が未着手になる', async () => {
    rows = [row(1, 'PERSONAL', { label: CUSTOM_DONE, status: 'COMPLETED' })]
    const w = await render()
    expect(badge(w, 1)).toBe('納品済み')
    await toggle(w, 1)
    expect([badge(w, 1), checked(w, 1)]).toEqual(['未着手', false])
  })

  it('AC-13: 失敗したら状態も札も元のまま知らせる', async () => {
    rows = [row(1, 'PERSONAL', { label: CUSTOM, status: 'IN_PROGRESS' })]
    const w = await render()
    intercept = (method) => { if (method === 'PATCH') throw httpError(500) }
    await toggle(w, 1)
    expect([badge(w, 1), checked(w, 1)]).toEqual(['確認待ち', false])
    expect(notify.error).toHaveBeenCalledWith('ステータスの更新に失敗しました')
  })

  it('AC-13: 選んだラベルを再取得を待たずに反映し、再取得の失敗を知らせる', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    await openLabels(w, 1)
    const slow = deferred()
    intercept = (_, url) => url === '/api/v1/todos/my' ? slow.promise.then(() => { throw httpError(500) }) : undefined
    await w.findAll('.popover button').find(b => b.text() === '納品済み')!.trigger('click')
    await flushPromises()
    expect(patches()).toEqual([{ method: 'PATCH', url: '/api/v1/todos/1/status', body: { statusLabelId: 41 } }])
    expect([badge(w, 1), checked(w, 1)]).toEqual(['納品済み', true])
    slow.release()
    await flushPromises()
    expect([badge(w, 1), checked(w, 1)]).toEqual(['納品済み', true])
    expect(notify.error.mock.calls).toEqual([[expect.stringContaining(LOAD_FAILED)]])
  })

  it('AC-13: 古い再取得の応答で、後から行ったチェックを巻き戻さない', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    await openLabels(w, 1)
    const slow = deferred()
    const stale = respond('GET', '/api/v1/todos/my')
    intercept = (_, url) => url === '/api/v1/todos/my' ? slow.promise.then(() => stale) : undefined
    await w.findAll('.popover button').find(b => b.text() === '確認待ち')!.trigger('click')
    await flushPromises()
    await toggle(w, 1)
    intercept = null
    slow.release()
    await flushPromises()
    expect([badge(w, 1), checked(w, 1)]).toEqual(['完了', true])
  })

  const remove = (w: VueWrapper, id: number) => click(w, `[data-testid="todo-delete-${id}"]`)
  const shown = (w: VueWrapper) => w.findAll('[role="link"]').map(c => c.attributes('aria-label')).sort()
  const reads = () => calls().filter(c => c.url === '/api/v1/todos/my').length
  /** 次の一覧の取得だけ、いまの内容を読んだまま応答を遅らせる。 */
  const holdNextRead = () => {
    const slow = deferred()
    intercept = (method, url) => {
      if (url !== '/api/v1/todos/my') return undefined
      intercept = null
      const stale = respond(method, url)
      return slow.promise.then(() => stale)
    }
    return slow
  }

  it('AC-13: 削除を元に戻し、再取得が届く前に別の行をチェックしても、最後は両方が揃う', async () => {
    rows = [row(1, 'PERSONAL'), row(2, 'PERSONAL')]
    const w = await render()
    await remove(w, 1)
    expect(shown(w)).toEqual(['T2'])
    const slow = holdNextRead()
    const undo = showUndoToast.mock.calls[0]![0].onUndo()
    await flushPromises()
    await toggle(w, 2)
    const before = reads()
    slow.release()
    await undo
    await flushPromises()
    expect(shown(w)).toEqual(['T1', 'T2'])
    expect([badge(w, 2), checked(w, 2)]).toEqual(['完了', true])
    expect(reads()).toBe(before + 1)
  })

  it('AC-13: 重なった再取得は、新しい方の内容で揃える（古い方が後から届いても、失敗しても）', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    const choose = async (name: string) => {
      await openLabels(w, 1)
      await w.findAll('.popover button').find(b => b.text() === name)!.trigger('click')
      await flushPromises()
    }
    for (const outcome of ['古い内容', '失敗']) {
      await choose('未着手')
      const slow = deferred()
      const stale = respond('GET', '/api/v1/todos/my')
      let first = true
      intercept = (_, url) => {
        if (url !== '/api/v1/todos/my' || !first) return undefined
        first = false
        return slow.promise.then(() => { if (outcome === '失敗') throw httpError(500); return stale })
      }
      await choose('確認待ち')
      await choose('納品済み')
      slow.release()
      await flushPromises()
      expect([badge(w, 1), checked(w, 1)]).toEqual(['納品済み', true])
    }
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('AC-13: 削除する前に読まれた応答が後から届いても、消した行は復活しない', async () => {
    rows = [row(1, 'PERSONAL'), row(2, 'PERSONAL')]
    const w = await render()
    await openLabels(w, 2)
    const slow = holdNextRead()
    await w.findAll('.popover button').find(b => b.text() === '確認待ち')!.trigger('click')
    await flushPromises()
    await remove(w, 1)
    slow.release()
    await flushPromises()
    expect(shown(w)).toEqual(['T2'])
    expect(badge(w, 2)).toBe('確認待ち')
  })

  it('AC-13: 看板で別の列へ移すと、再取得を待たずに移り、札も揃う', async () => {
    rows = [row(1, 'TEAM', { label: CUSTOM, status: 'IN_PROGRESS' })]
    const w = await render()
    await click(w, 'button:has(i.pi-th-large)')
    const slow = deferred()
    intercept = (_, url) => url === '/api/v1/todos/my' ? slow.promise.then(() => undefined) : undefined
    await w.get('[draggable="true"]').trigger('dragstart')
    const column = () => w.findAll('.border-2.rounded-xl')[2]!
    await column().trigger('drop')
    await flushPromises()
    expect(patches()).toEqual([{ method: 'PATCH', url: '/api/v1/teams/reds/todos/1/status', body: { statusLabelId: 3 } }])
    expect(column().get('[draggable="true"]').text()).toContain('完了')
  })

  it.each([
    ['TEAM', '/api/v1/teams/reds/'],
    ['ORGANIZATION', '/api/v1/organizations/club/'],
  ])('AC-14: %s の状態変更とラベル一覧は slug で通る', async (scopeType, base) => {
    rows = [row(1, scopeType)]
    const w = await render()
    await toggle(w, 1)
    expect(patches().map(c => c.url)).toEqual([`${base}todos/1/status`])
    expect(checked(w, 1)).toBe(true)
    await openLabels(w, 1)
    expect(calls().at(-1)!.url).toBe(`${base}todo-status-labels`)
    expect(w.get('.popover').text()).toContain('確認待ち')
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('AC-14: ラベル一覧の取得失敗を「ラベルがありません」と見せず、再試行で出る', async () => {
    rows = [row(1, 'TEAM')]
    const w = await render()
    intercept = (_, url) => { if (url.endsWith('/todo-status-labels')) throw httpError(500) }
    await openLabels(w, 1)
    expect(has(w, 'todo-label-load-error')).toBe(true)
    expect(w.text()).not.toContain('ラベルがありません')
    expect(captureQuiet).toHaveBeenCalledTimes(1)
    intercept = null
    await click(w, '[data-testid="todo-label-load-error-retry"]')
    expect(w.get('.popover').text()).toContain('確認待ち')
  })

  it('AC-14: 別の TODO のラベル一覧が遅れて届いても上書きしない', async () => {
    rows = [row(1, 'TEAM'), row(2, 'PERSONAL')]
    const w = await render()
    const slow = deferred()
    intercept = (_, url) => url.startsWith('/api/v1/teams/reds/todo-status-labels') ? slow.promise.then(() => ({ data: [SYSTEM[0]] })) : undefined
    await openLabels(w, 1)
    await openLabels(w, 2)
    slow.release()
    await flushPromises()
    expect(w.get('.popover').text()).toContain('確認待ち')
  })

  it('AC-14: slug が無いチーム TODO は番号で叩かず、状態変更は個人用 API、ラベル一覧は失敗表示にする', async () => {
    rows = [row(1, 'TEAM', { scopeSlug: null })]
    const w = await render()
    await toggle(w, 1)
    expect(patches().map(c => c.url)).toEqual(['/api/v1/todos/1/status'])
    const before = calls().length
    await openLabels(w, 1)
    expect(calls()).toHaveLength(before)
    expect(has(w, 'todo-label-load-error')).toBe(true)
  })

  // CMP-261227-0843: ホバーの無い端末でも削除ボタンが見え、押しても消せないスコープには出さない
  const deleteButton = (w: VueWrapper, id: number) => w.find(`[data-testid="todo-delete-${id}"]`)

  it('CMP-261227-0843: 個人の行の削除ボタンはホバー前から見え、押すと1回だけ削除され、元に戻すと復活する', async () => {
    rows = [row(1, 'PERSONAL'), row(2, 'PERSONAL', { status: 'COMPLETED' })]
    const w = await render()
    for (const id of [1, 2]) {
      expect(deleteButton(w, id).classes().filter(name => /(^|:)(opacity-|invisible|hidden)/.test(name))).toEqual([])
      expect(deleteButton(w, id).classes()).toEqual(expect.arrayContaining(['min-h-11', 'min-w-11']))
    }
    await remove(w, 1)
    expect(calls().filter(c => c.method === 'DELETE').map(c => c.url)).toEqual(['/api/v1/todos/1'])
    expect(shown(w)).toEqual(['T2'])
    expect(push).not.toHaveBeenCalled()
    expect(showUndoToast.mock.calls[0]![0].detail, '続けて消しても、どれを戻すのか分かる').toBe('T1')
    await showUndoToast.mock.calls[0]![0].onUndo()
    await flushPromises()
    expect(shown(w)).toEqual(['T1', 'T2'])
  })

  it('CMP-261227-0843: 元に戻すのに失敗したら、もう一度「元に戻す」を出し、やり直すと復活する', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    await remove(w, 1)
    intercept = () => { throw httpError(503) }
    await showUndoToast.mock.calls[0]![0].onUndo()
    intercept = null
    expect(showUndoToast).toHaveBeenCalledTimes(2)
    expect(showUndoToast.mock.calls[1]![0]).toMatchObject({ summary: '元に戻せませんでした', detail: 'T1', severity: 'error' })
    expect(notify.success).not.toHaveBeenCalled()
    await showUndoToast.mock.calls[1]![0].onUndo()
    await flushPromises()
    expect(shown(w)).toEqual(['T1'])
  })

  /** 要求は処理されたが、応答だけが届かなかった。 */
  const loseNextResponse = () => {
    intercept = (method, url) => {
      intercept = null
      respond(method, url)
      throw httpError(503)
    }
  }

  it('CMP-261227-0843: 復元の応答だけが失われても、やり直せば一覧に戻り、失敗を出し続けない', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    await remove(w, 1)
    loseNextResponse()
    await showUndoToast.mock.calls[0]![0].onUndo()
    await showUndoToast.mock.calls[1]![0].onUndo()
    await flushPromises()
    expect(shown(w)).toEqual(['T1'])
    expect(showUndoToast).toHaveBeenCalledTimes(2)
    expect(notify.success.mock.calls).toEqual([['TODOを元に戻しました']])
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('CMP-261227-0843: 戻す TODO がもう無ければ、やり直しを勧めずに失敗を知らせる', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    await remove(w, 1)
    deleted = []
    await showUndoToast.mock.calls[0]![0].onUndo()
    await flushPromises()
    expect(showUndoToast).toHaveBeenCalledTimes(1)
    expect(notify.success).not.toHaveBeenCalled()
    expect(notify.error.mock.calls).toEqual([['元に戻せませんでした']])
  })

  it('CMP-261227-0843: 削除の応答だけが失われても、押し直せば一覧から消え、元に戻せる', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    loseNextResponse()
    await remove(w, 1)
    expect(shown(w)).toEqual(['T1'])
    expect(notify.error).toHaveBeenCalledTimes(1)
    await remove(w, 1)
    expect(shown(w)).toEqual([])
    expect(notify.error).toHaveBeenCalledTimes(1)
    await showUndoToast.mock.calls[0]![0].onUndo()
    await flushPromises()
    expect(shown(w)).toEqual(['T1'])
  })

  it('CMP-261227-0843: 削除の送信中に押し直しても、要求は1回だけで失敗は出ない。失敗した後は押し直せる', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    const slow = deferred()
    intercept = () => slow.promise.then(() => { throw httpError(503) })
    const deletes = () => calls().filter(c => c.method === 'DELETE').length
    await remove(w, 1)
    await remove(w, 1)
    expect(deletes()).toBe(1)
    intercept = null
    slow.release()
    await flushPromises()
    expect(notify.error).toHaveBeenCalledTimes(1)
    await remove(w, 1)
    expect(deletes()).toBe(2)
    expect(notify.error).toHaveBeenCalledTimes(1)
    expect(shown(w)).toEqual([])
  })

  it('CMP-261227-0843: チーム・組織の行には削除ボタンが無い', async () => {
    rows = [row(1, 'PERSONAL'), row(2, 'TEAM'), row(3, 'ORGANIZATION'), row(4, 'TEAM', { scopeId: null, scopeSlug: null })]
    const w = await render()
    expect([1, 2, 3, 4].map(id => deleteButton(w, id).exists())).toEqual([true, false, false, false])
  })

  it.each([
    ['削除ボタン', '[data-testid="todo-delete-1"]'],
    ['ラベルの札', '[aria-label="ステータスラベルを変更"]'],
    ['チェックボックス', 'input[type="checkbox"]'],
  ])('CMP-261227-0843: %s の Enter・Space は行の遷移に取られず、ボタン本来の動きを止めない', async (_, selector) => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    for (const key of ['Enter', ' ']) {
      const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true })
      card(w, 1).get(selector).element.dispatchEvent(event)
      expect(event.defaultPrevented).toBe(false)
    }
    expect(push).not.toHaveBeenCalled()
  })

  it('CMP-261227-0843: 行自身の Enter・Space では詳細へ移る', async () => {
    rows = [row(1, 'PERSONAL')]
    const w = await render()
    for (const key of ['Enter', ' ']) await card(w, 1).trigger('keydown', { key })
    expect(push.mock.calls).toEqual([['/todos/1'], ['/todos/1']])
  })
})
