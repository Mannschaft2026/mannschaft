// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { computed, defineComponent, h, inject, provide, ref, type Ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import dayjs from 'dayjs'
import timezone from 'dayjs/plugin/timezone'
import utc from 'dayjs/plugin/utc'
import { createI18n } from 'vue-i18n'
import MyTodos from '~/pages/todos/index.vue'
import TeamTodos from '~/pages/teams/[slug]/todos/index.vue'
import OrgTodos from '~/pages/organizations/[slug]/todos/index.vue'
import TodoHandoffTimeline from '~/components/todo/TodoHandoffTimeline.vue'
import TodoSharedMemo from '~/components/todo/TodoSharedMemo.vue'
import TodoListView from '~/components/todo/TodoListView.vue'
import TodoStatusLabelManagement from '~/components/todo/TodoStatusLabelManagement.vue'
import TeamTodo from '~/pages/teams/[slug]/todos/[todoId].vue'
import OrgTodo from '~/pages/organizations/[slug]/todos/[todoId].vue'
import TodoComments from '~/components/todos/TodoComments.vue'
import TodoForm from '~/components/todos/TodoForm.vue'
import TodoListTable from '~/components/todos/TodoListTable.vue'
import TodoPriorityBadge from '~/components/todos/TodoPriorityBadge.vue'
import TodoStatusBadge from '~/components/todos/TodoStatusBadge.vue'
import TodoStatusLabelBadge from '~/components/todo/TodoStatusLabelBadge.vue'
import TodoStatusLabelSelect from '~/components/todo/TodoStatusLabelSelect.vue'
import { useTodoList, type MyTodo } from '~/composables/useTodoList'

/**
 * CMP-260905-2214: TODO の画面と部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・欄の並び・値の埋め込み・コードの訳・言語切替を見る。
 */
dayjs.extend(utc)
dayjs.extend(timezone)

const api = vi.hoisted(() => new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
  get: (target, name: string) => (target[name] ??= vi.fn()),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))
const pick = vi.hoisted(() => (names: string[]) => Object.fromEntries(names.map(n => [n, (...a: unknown[]) => api[n]!(...a)])))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 's', todoId: '1' }, query: {}, path: '/' }))
mockNuxtImport('useRouter', () => () => ({ push: vi.fn(), back: vi.fn() }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}) }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdmin: ref(true), isAdminOrDeputy: ref(true), isMember: ref(true), loadPermissions: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v, formatDateTime: (v: string) => v, userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 } }))
mockNuxtImport('useUndoToast', () => () => ({ showUndoToast: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn(), close: vi.fn() }))
mockNuxtImport('useHolidays', () => () => ({ getHoliday: () => null }))
mockNuxtImport('useTeamStore', () => () => ({ myTeams: [{ id: 't1', slug: 'reds', name: 'Reds' }], fetchMyTeams: vi.fn() }))
mockNuxtImport('useOrganizationStore', () => () => ({ myOrganizations: [{ id: 'o1', slug: 'club', name: 'Club' }], fetchMyOrganizations: vi.fn() }))
mockNuxtImport('useTodoGantt', () => () => pick(['getPersonalGanttTodos', 'getGanttTodos']))
mockNuxtImport('useTodoProgress', () => () => pick(['updateProgress', 'updateProgressMode']))
mockNuxtImport('useTodoMemo', () => () => pick(['getSharedMemos']))
mockNuxtImport('useTodoStatusLabelApi', () => () => pick(['listLabels']))
mockNuxtImport('useTodoApi', () => () => pick(['getMyTodos', 'listTodos', 'getTodo', 'createTodo', 'updateTodo', 'changeTodoStatus', 'changeTodoStatusById', 'bulkChangeTodoStatus',
  'getHandoffHistory', 'getComments', 'addComment', 'updateComment', 'deleteComment']))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, { ...read(l, 'common'), ...read(l, 'todo_page') }])) as Record<Locale, Tree>

/** 辞書の原文を引き、{名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, path: string, values: Record<string, string | number> = {}): string {
  const found = path.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  return Object.entries(values).reduce((s, [name, value]) => s.replace(`{${name}}`, String(value)), found)
}

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false, emits: ['update:modelValue'],
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'title', 'placeholder', 'message', 'icon', 'value'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])),
    'data-stub': name,
    'data-testid': attrs['data-testid'],
    'onClick': attrs.onClick,
  }, [slots.default?.(), slots.footer?.()]),
})
const NAMES = ['PageHeader', 'Button', 'Tag', 'Avatar', 'Dialog', 'InputText', 'Textarea', 'Select', 'SelectButton', 'DatePicker', 'PageLoading', 'Skeleton', 'ProgressBar', 'SectionCard', 'ColorPicker', 'InputNumber', 'TodoHandoffDialog', 'TodoProgressControl', 'TodoPersonalMemo',
  'DashboardEmptyState', 'DashboardErrorState', 'DashboardWidgetCard', 'NuxtLink', 'TodoCreateDialog']
/** 列見出しと、行ごとの本文スロットを描く表。 */
const DataTable = defineComponent({
  name: 'DataTable', inheritAttrs: false, props: { value: { type: Array, default: () => [] } },
  setup(props, { slots }) {
    provide('rows', computed(() => props.value))
    return () => h('div', [slots.default?.(), props.value.length === 0 ? slots.empty?.() : null])
  },
})
const Column = defineComponent({
  name: 'ColumnStub', inheritAttrs: false,
  setup(_, { attrs, slots }) {
    const rows = inject<Ref<Record<string, unknown>[]>>('rows')!
    return () => h('div', { 'data-column': attrs.header }, rows.value.map(data => h('div', { class: 'cell' }, slots.body?.({ data }))))
  },
})

const Popover = defineComponent({ name: 'PopoverStub', setup: (_, { slots, expose }) => { expose({ show: () => {}, hide: () => {} }); return () => h('div', { class: 'popover' }, slots.default?.()) } })

const i18nFor = (locale: Locale) => createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
async function render(component: Parameters<typeof mount>[0], locale: Locale, props: Record<string, unknown> = {}) {
  const i18n = i18nFor(locale)
  const wrapper = mount(component, {
    props,
    global: { plugins: [i18n], directives: { tooltip: {} }, stubs: { ...Object.fromEntries(NAMES.map(n => [n, passthrough(n)])), DataTable, Column, Popover } },
  })
  await flushPromises()
  assertClean(wrapper, locale)
  return { wrapper, i18n }
}
/** 未解決のキーが残らず、日本語以外では仮名が出ないこと。 */
function assertClean(wrapper: ReturnType<typeof mount>, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:todo_page|todo|button)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(locale === 'zh' ? /[ぁ-んァ-ヶ]/ : /[ぁ-んァ-ヶ一-龠]/)
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']

const attr = (w: Wrapper, name: string) => w.findAll(`[data-${name}]`).map(e => e.attributes(`data-${name}`))
const squash = (s: string) => s.replace(/\s+/g, ' ').trim()
const options = (w: Wrapper, index = 0) => {
  const list = w.findAllComponents({ name: 'Select' })[index]!.vm.$attrs.options as { label: string, value: string }[]
  return list.map(o => [o.label, o.value])
}
const click = async (w: Wrapper, selector: string) => {
  await w.findAll(selector).at(-1)!.trigger('click')
  await flushPromises()
}
const setModel = async (w: Wrapper, name: string, value: unknown, index = 0) => {
  w.findAllComponents({ name })[index]!.vm.$emit('update:modelValue', value)
  await flushPromises()
}
const last = (kind: 'success' | 'error') => notify[kind].mock.lastCall?.[0]

const SCOPE = { scopeType: 'team', scopeId: 's' }
const PRIORITIES = ['LOW', 'MEDIUM', 'HIGH', 'URGENT']
const STATUSES = ['OPEN', 'IN_PROGRESS', 'COMPLETED']
const GROUPS = ['overdue', 'today', 'week', 'later', 'no_due', 'done']
const NOW = new Date('2026-12-26T03:00:00Z')
const my = (id: number, over: Record<string, unknown> = {}) => ({
  id, scopeType: 'PERSONAL', scopeId: null, status: 'OPEN', priority: 'LOW', content: { title: `T${id}` }, schedule: {}, assignees: [], createdAt: '', ...over,
})
const MINE = [
  my(1, { schedule: { dueDate: '2026-12-01' }, priority: 'URGENT' }),
  my(2, { schedule: { dueDate: '2026-12-26' }, priority: 'HIGH', scopeType: 'TEAM', scopeId: 'none' }),
  my(3, { schedule: { dueDate: '2026-12-29' }, priority: 'MEDIUM', scopeType: 'ORGANIZATION', scopeId: 'none' }),
  my(4, { schedule: { dueDate: '2027-02-01' }, priority: 'NEW_CODE', scopeType: 'TEAM', scopeId: 't1' }),
  my(5, { status: 'IN_PROGRESS' }),
  my(6, { status: 'COMPLETED' }),
]

beforeEach(() => {
  vi.resetAllMocks()
  localStorage.clear()
  vi.useFakeTimers({ now: NOW, toFake: ['Date'] })
  vi.stubGlobal('confirm', vi.fn(() => true))
  api.getMyTodos!.mockResolvedValue({ data: MINE })
  api.listTodos!.mockResolvedValue({ data: [], meta: { total: 0 } })
  api.getPersonalGanttTodos!.mockResolvedValue({ data: [] })
  api.getComments!.mockResolvedValue({ data: [] })
})
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe.each(locales)('TODO（%s）', (locale) => {
  const p = (key: string, values?: Record<string, string | number>) => text(locale, `todo_page.${key}`, values)
  const c = (key: string) => text(locale, key)
  const priorities = PRIORITIES.map(v => [c(`todo.priorityValue.${v}`), v])

  it.each([['チーム', TeamTodos], ['組織', OrgTodos]])('%sの一覧の見出しと作成ボタン', async (_, page) => {
    const { wrapper } = await render(page, locale)
    expect(attr(wrapper, 'title')).toContain('TODO')
    expect(attr(wrapper, 'label')).toContain(p('create'))
    expect(attr(wrapper, 'message')).toEqual([p('empty')])
  })

  it('一覧の列見出し・絞り込み・優先度', async () => {
    api.listTodos!.mockResolvedValue({ data: [...PRIORITIES, 'NEW_CODE'].map((priority, i) => my(i + 1, { priority, schedule: { dueDate: '2026-12-26' } })), meta: { total: 5 } })
    const { wrapper } = await render(TodoListTable, locale, { ...SCOPE, isAdminOrDeputy: true, canDelete: true })
    expect(attr(wrapper, 'column')).toEqual([...['title', 'status', 'priority', 'dueDate'].map(k => c(`todo.field.${k}`)), p('actions')])
    expect(options(wrapper, 0)).toEqual([[p('filter_all'), ''], ...STATUSES.map(v => [p(`status.${v}`), v])])
    expect(options(wrapper, 1)).toEqual([[p('filter_all_priority'), ''], ...priorities])
    expect(wrapper.findAll('[data-stub="Tag"]').map(t => t.attributes('data-value'))).toEqual([...priorities.map(x => x[0]), 'NEW_CODE'])
    expect(wrapper.text()).toContain({ ja: '2026/12/26', en: '12/26/2026', zh: '2026/12/26', ko: '2026. 12. 26.', es: '26/12/2026', de: '26.12.2026' }[locale])
  })

  it('一覧の状態変更と一括変更の通知', async () => {
    api.listTodos!.mockResolvedValue({ data: [my(1)], meta: { total: 1 } })
    const { wrapper } = await render(TodoListTable, locale, { ...SCOPE, isAdminOrDeputy: true, canDelete: true })
    const table = wrapper.vm as unknown as { changeStatus: (id: number, s: string) => Promise<void> }
    await table.changeStatus(1, 'COMPLETED')
    expect(last('success')).toBe(p('notice.status_changed'))
    api.changeTodoStatus!.mockRejectedValue(new Error('x'))
    await table.changeStatus(1, 'COMPLETED')
    expect(last('error')).toBe(p('notice.status_change_failed'))
    api.bulkChangeTodoStatus!.mockRejectedValue(new Error('x'))
    wrapper.findComponent({ name: 'DataTable' }).vm.$emit('update:selection', [my(1)])
    await flushPromises()
    await click(wrapper, '[data-testid="todo-bulk-complete"]')
    expect(last('error')).toBe(p('notice.bulk_failed'))
  })

  it('状態と優先度の札', async () => {
    for (const status of STATUSES) {
      expect(attr((await render(TodoStatusBadge, locale, { status })).wrapper, 'value')).toEqual([p(`status.${status}`)])
    }
    expect(attr((await render(TodoStatusBadge, locale, { status: 'NEW_CODE' })).wrapper, 'value')).toEqual(['NEW_CODE'])
    expect(attr((await render(TodoPriorityBadge, locale, { priority: 'URGENT' })).wrapper, 'value')).toEqual([c('todo.priorityValue.URGENT')])
  })

  it('システム既定のラベルは訳し、利用者が作ったラベルは名前のまま出す', async () => {
    const labels = [[1, 'OPEN', '未着手'], [2, 'IN_PROGRESS', '着手中'], [3, 'COMPLETED', '完了'], [40, 'OPEN', 'Mine']].map(([id, bucket, name]) => ({ id, bucket, name, color: null }))
    const names = [...STATUSES.map(v => c(`todo.statusLabel.bucket.${v}`)), 'Mine']
    for (const [i, label] of labels.entries()) expect((await render(TodoStatusLabelBadge, locale, { label })).wrapper.text()).toBe(names[i])
    api.listLabels!.mockResolvedValue({ data: labels })
    const { wrapper } = await render(TodoStatusLabelSelect, locale, { scopeType: 'TEAM', scopeId: 's', modelValue: 1 })
    expect((wrapper.findComponent({ name: 'Select' }).vm.$attrs.options as { name: string }[]).map(o => o.name)).toEqual(names)
    api.getHandoffHistory!.mockResolvedValue({ data: [{ id: 1, createdAt: '', fromUser: { displayName: 'A' }, toAssignees: [], message: null, previousStatusLabel: { ...labels[0], deleted: false }, newStatusLabel: { ...labels[3], deleted: false } }] })
    const history = (await render(TodoHandoffTimeline, locale, { ...SCOPE, todoId: 1 })).wrapper
    expect(history.findAll('.rounded-md').map(x => x.text())).toEqual([names[0], 'Mine'])
    api.listLabels!.mockResolvedValue({ data: labels.map(l => ({ ...l, isSystemDefault: l.id !== 40 })) })
    const management = (await render(TodoStatusLabelManagement, locale, { scope: 'me', canEdit: false })).wrapper
    names.forEach((name, i) => expect(management.findAll('p.font-medium')[i]!.text()).toContain(name))
    const list = { listGroups: [{ key: 'x', label: 'x', icon: '', color: '', headerBg: '', todos: [my(1)] }], scopeDisplayName: () => 'x', scopeColor: () => '', formatDate: () => '', isOverdue: () => false }
    const view = (await render(TodoListView, locale, list)).wrapper
    await click(view, `button[title="${c('todo.list.changeLabelHint')}"]`)
    expect(view.findAll('.popover button').map(b => b.text())).toEqual(names)
  })

  it.each([['チーム', TeamTodo], ['組織', OrgTodo]])('%sの詳細で、状態変更の確認文と通知に訳した名前を出す', async (_, page) => {
    const label = (id: number, bucket: string, name: string) => ({ id, bucket, name, color: null })
    api.getTodo!.mockResolvedValue({ data: { ...my(1), statusLabel: label(1, 'OPEN', '未着手') } })
    api.listLabels!.mockResolvedValue({ data: [label(1, 'OPEN', '未着手'), label(3, 'COMPLETED', '完了')] })
    const { wrapper } = await render(page, locale)
    await setModel(wrapper, 'Select', 3)
    // 確認ダイアログの実行ボタンと訳が同じ言語があるので、先頭（適用ボタン）を押す
    await wrapper.find(`[data-label="${c('todo.statusChange.applyButton')}"]`).trigger('click')
    await flushPromises()
    const [from, to] = ['OPEN', 'COMPLETED'].map(v => c(`todo.statusLabel.bucket.${v}`))
    expect(wrapper.text()).toContain(text(locale, 'todo.statusChange.confirmBody', { from: from!, to: to! }))
    api.getTodo!.mockResolvedValue({ data: { ...my(1), statusLabel: label(3, 'COMPLETED', '完了') } })
    await click(wrapper, `[data-label="${c('todo.statusChange.confirmButton')}"]`)
    expect(last('success')).toBe(text(locale, 'todo.statusChange.success', { name: to! }))
  })

  it('作成フォームの欄と通知', async () => {
    const { wrapper } = await render(TodoForm, locale, { ...SCOPE, visible: true })
    expect(attr(wrapper, 'header')).toEqual([p('create_title')])
    expect(wrapper.findAll('label').map(l => squash(l.text()))).toEqual([`${c('todo.field.title')} *`, ...['description', 'priority', 'dueDate'].map(k => c(`todo.field.${k}`))])
    expect(attr(wrapper, 'placeholder')).toEqual([p('title_placeholder'), p('description_placeholder')])
    expect(options(wrapper)).toEqual(priorities)
    expect(attr(wrapper, 'label')).toEqual([c('button.cancel'), c('button.create')])
    await click(wrapper, '[data-testid="team-todo-form-submit"]')
    expect(wrapper.find('small').text()).toBe(p('title_required'))
    await setModel(wrapper, 'InputText', 'A')
    await click(wrapper, '[data-testid="team-todo-form-submit"]')
    expect(last('success')).toBe(p('notice.created'))
  })

  it('編集フォームの見出しと通知', async () => {
    api.getTodo!.mockResolvedValue({ data: { content: { title: 'A' }, priority: 'LOW', schedule: {}, assignees: [] } })
    const { wrapper } = await render(TodoForm, locale, { ...SCOPE, visible: true, todoId: 1 })
    expect(attr(wrapper, 'header')).toEqual([p('edit_title')])
    expect(attr(wrapper, 'label')).toEqual([c('button.cancel'), c('button.update')])
    await click(wrapper, '[data-testid="team-todo-form-submit"]')
    expect(last('success')).toBe(p('notice.updated'))
    api.getTodo!.mockRejectedValue(new Error('x'))
    await render(TodoForm, locale, { ...SCOPE, visible: true, todoId: 2 })
    expect(last('error')).toBe(p('notice.load_failed'))
  })

  it('コメントの文言・日時・通知', async () => {
    expect((await render(TodoComments, locale, { ...SCOPE, todoId: 1 })).wrapper.text()).toContain(p('comment.empty'))
    api.getComments!.mockResolvedValue({ data: [{ id: 7, body: 'B', user: { id: 1, displayName: 'N' }, createdAt: '2026-12-26T00:05:00Z' }] })
    const { wrapper } = await render(TodoComments, locale, { ...SCOPE, todoId: 1 })
    expect(wrapper.find('h4').text()).toBe(p('comment.title'))
    expect(wrapper.text()).toContain({ ja: '12月26日 09:05', en: 'Dec 26 09:05', zh: '12月26日 09:05', ko: '12월 26일 09:05', es: '26 dic 09:05', de: '26. Dez. 09:05' }[locale])
    expect(attr(wrapper, 'placeholder')).toEqual([p('comment.placeholder')])
    await click(wrapper, '[data-icon="pi pi-trash"]')
    expect(globalThis.confirm).toHaveBeenCalledWith(p('comment.delete_confirm'))
    expect(last('success')).toBe(p('comment.deleted'))
    for (const name of ['addComment', 'updateComment', 'deleteComment']) api[name]!.mockRejectedValue(new Error('x'))
    await click(wrapper, '[data-icon="pi pi-trash"]')
    expect(last('error')).toBe(p('comment.delete_failed'))
    await setModel(wrapper, 'Textarea', 'X')
    await click(wrapper, '[data-testid="todo-comment-submit"]')
    expect(last('error')).toBe(p('comment.post_failed'))
    await click(wrapper, '[data-icon="pi pi-pencil"]')
    expect(attr(wrapper, 'label')).toEqual(expect.arrayContaining([c('button.save'), c('button.cancel')]))
    await click(wrapper, `[data-label="${c('button.save')}"]`)
    expect(last('error')).toBe(p('comment.update_failed'))
  })

  it('共有メモの日時', async () => {
    api.getSharedMemos!.mockResolvedValue({ data: [{ id: 1, memo: 'M', userDisplayName: 'N', createdAt: '2026-12-26T00:05:00Z', quotedEntryId: null, editable: true, ownMemo: true }], meta: { page: 0, totalPages: 1 } })
    const { wrapper } = await render(TodoSharedMemo, locale, { ...SCOPE, todoId: 1 })
    expect(wrapper.text()).toContain({ ja: '12月26日 09:05', en: 'Dec 26 09:05', zh: '12月26日 09:05', ko: '12월 26일 09:05', es: '26 dic 09:05', de: '26. Dez. 09:05' }[locale])
  })

  it('AC-15: 取得・保存の失敗の文言がこの言語で入っている', () => {
    for (const key of ['notice.refresh_failed', 'memo.save_failed', 'memo.leave_save_failed', 'memo.hidden_save_failed', 'memo.refresh_failed', 'gantt.scopes_failed']) {
      expect(p(key).trim()).not.toBe('')
      if (locale !== 'ja') expect(p(key)).not.toBe(text('ja', `todo_page.${key}`))
    }
  })

  it('マイTODOのリスト', async () => {
    const { wrapper } = await render(MyTodos, locale)
    expect(wrapper.find('h1').text()).toBe(p('my_title'))
    expect(attr(wrapper, 'label')).toEqual([p('show_completed'), c('button.create')])
    expect(squash(wrapper.text())).toContain(p('progress', { completed: 1, total: 6 }))
    const tabs = wrapper.findAll('button').map(b => squash(b.text()))
    expect(tabs).toEqual(expect.arrayContaining([`${p('scope.all')} 5`, `${p('scope.personal')} 2`, `${p('scope.team')} 2`, `${p('scope.organization')} 1`]))
    await click(wrapper, `[data-label="${p('show_completed')}"]`)
    expect(attr(wrapper, 'label')).toContain(p('hide_completed'))
    expect(wrapper.findAll('.field-bordered').map(g => g.find('span').text())).toEqual(GROUPS.map(k => p(`group.${k}`)))
    const cards = wrapper.findAll('[role="link"]').map(x => x.text())
    ;[p('scope.personal'), p('scope.team'), p('scope.organization'), 'Reds'].forEach((name, i) => expect(cards[i]).toContain(name))
    ;['URGENT', 'HIGH', 'MEDIUM'].forEach((v, i) => expect(cards[i]).toContain(c(`todo.priorityValue.${v}`)))
    expect(cards[3]).toContain('NEW_CODE')
    // 削除できるのは個人の TODO（1・5・6）だけ
    const deletes = wrapper.findAll('[data-testid^="todo-delete-"]')
    expect(deletes.map(b => b.attributes('data-testid'))).toEqual([1, 5, 6].map(id => `todo-delete-${id}`))
    for (const button of deletes) expect(button.attributes('aria-label')).toBe(c('todo.list.deleteAriaLabel'))
    assertClean(wrapper, locale)
  })

  it('マイTODOのカンバンとガント', async () => {
    api.getMyTodos!.mockResolvedValue({ data: [my(1, { priority: 'URGENT' })] })
    const { wrapper } = await render(MyTodos, locale)
    const modes = wrapper.findAll('button').filter(b => b.find('i.pi-list, i.pi-th-large, i.pi-chart-bar').exists())
    await modes[1]!.trigger('click')
    await flushPromises()
    expect(wrapper.findAll('.rounded-t-xl span:first-child').map(x => x.text())).toEqual(STATUSES.map(v => p(`status.${v}`)))
    expect(wrapper.text()).toContain(p('none'))
    expect(wrapper.text()).toContain(p('add'))
    expect(wrapper.text()).toContain(c('todo.priorityValue.URGENT'))
    await modes[2]!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain({ ja: '2026年12月', en: 'December 2026', zh: '2026年12月', ko: '2026년 12월', es: 'diciembre de 2026', de: 'Dezember 2026' }[locale])
    expect(options(wrapper)).toEqual([[p('scope.personal'), 'personal'], ['Reds', 'team:t1'], ['Club', 'org:o1']])
    api.getGanttTodos!.mockResolvedValue({ data: [] })
    await setModel(wrapper, 'Select', 'team:t1')
    expect(api.getGanttTodos).toHaveBeenCalledWith('team', 'reds', '2026-12-01', '2026-12-31')
    assertClean(wrapper, locale)
  })

  it('一覧の操作名と通知（useTodoList）', async () => {
    let list!: ReturnType<typeof useTodoList>
    mount(defineComponent({ setup: () => { list = useTodoList(); return () => null } }), { global: { plugins: [i18nFor(locale)] } })
    expect(STATUSES.map(list.nextStatusLabel)).toEqual(['IN_PROGRESS', 'COMPLETED', 'OPEN'].map(v => p(`next.${v}`)))
    api.changeTodoStatusById!.mockRejectedValue(new Error('x'))
    await list.changeStatus(my(1) as unknown as MyTodo, 'COMPLETED')
    expect(last('error')).toBe(p('notice.status_update_failed'))
  })
})

it('表示中に言語を切り替えると、選択肢と区分名も変わる', async () => {
  const table = await render(TodoListTable, 'ja', { ...SCOPE, isAdminOrDeputy: true, canDelete: true })
  const form = await render(TodoForm, 'ja', { ...SCOPE, visible: true })
  const mine = await render(MyTodos, 'ja')
  for (const { i18n } of [table, form, mine]) (i18n.global.locale as unknown as Ref<string>).value = 'de'
  await flushPromises()
  expect(options(table.wrapper, 0)[1]).toEqual(['Offen', 'OPEN'])
  expect(options(table.wrapper, 1)[1]).toEqual(['Niedrig', 'LOW'])
  expect(options(form.wrapper)[3]).toEqual(['Dringend', 'URGENT'])
  expect(mine.wrapper.text()).toContain('Überfällig')
  for (const { wrapper } of [table, form, mine]) assertClean(wrapper, 'de')
})

it('日本語の文言は変更前と同じ', () => {
  const flat = (node: Tree, prefix = ''): Record<string, string> => Object.fromEntries(Object.entries(node).flatMap(([k, v]) =>
    typeof v === 'string' ? [[prefix + k, v]] : Object.entries(flat(v, `${prefix}${k}.`))))
  expect(flat(messages.ja.todo_page as Tree)).toEqual({
    my_title: 'マイTODO',
    create: 'TODO作成',
    edit_title: 'TODOを編集',
    hide_completed: '完了を隠す',
    show_completed: '完了を表示',
    progress: '完了 {completed} / {total}件',
    none: 'なし',
    add: '追加する',
    empty: 'TODOはありません',
    actions: '操作',
    filter_all: '全て',
    filter_all_priority: '全て',
    create_title: 'TODOを作成',
    title_placeholder: 'TODOのタイトル',
    'notice.created': 'TODOを作成しました',
    description_placeholder: '詳細な説明（任意）',
    title_required: 'タイトルは必須です',
    'scope.all': 'すべて',
    'scope.personal': '個人',
    'scope.team': 'チーム',
    'scope.organization': '組織',
    'status.OPEN': '未着手',
    'status.IN_PROGRESS': '進行中',
    'status.COMPLETED': '完了',
    'group.overdue': '期限切れ',
    'group.today': '今日',
    'group.week': '今週',
    'group.later': 'それ以降',
    'group.no_due': '期限なし',
    'group.done': '完了済み',
    'next.IN_PROGRESS': '進行中にする',
    'next.COMPLETED': '完了にする',
    'next.OPEN': '未着手に戻す',
    'notice.load_failed': 'TODO情報の取得に失敗しました',
    'notice.updated': 'TODOを更新しました',
    'notice.status_changed': 'ステータスを変更しました',
    'notice.status_change_failed': 'ステータス変更に失敗しました',
    'notice.status_update_failed': 'ステータスの更新に失敗しました',
    'notice.bulk_failed': '一括変更に失敗しました',
    'notice.refresh_failed': '最新のTODO一覧の再取得に失敗しました',
    'memo.save_failed': '保存できませんでした。入力した内容はこの欄に残っています。',
    'memo.leave_save_failed': '個人メモを保存できませんでした。最後に入力した内容は保存されていません。',
    'memo.hidden_save_failed': '個人メモを保存できませんでした。入力した内容は「個人メモ」タブに残っています。',
    'memo.refresh_failed': '最新の共有メモを取得できませんでした',
    'gantt.scopes_failed': '所属チーム・組織の一覧を取得できませんでした',
    'comment.title': 'コメント',
    'comment.empty': 'コメントはまだありません',
    'comment.placeholder': 'コメントを入力...',
    'comment.post_failed': 'コメントの投稿に失敗しました',
    'comment.update_failed': 'コメントの更新に失敗しました',
    'comment.delete_confirm': 'このコメントを削除しますか？',
    'comment.deleted': 'コメントを削除しました',
    'comment.delete_failed': 'コメントの削除に失敗しました',
  })
  expect(['todo.field.title', 'todo.field.description', 'todo.field.status', 'todo.field.priority', 'todo.field.dueDate',
    ...PRIORITIES.map(v => `todo.priorityValue.${v}`), 'button.save', 'button.cancel', 'button.create', 'button.update'].map(k => text('ja', k))).toEqual(
    ['タイトル', '説明', 'ステータス', '優先度', '期限', '低', '中', '高', '緊急', '保存', 'キャンセル', '作成', '更新'])
})
