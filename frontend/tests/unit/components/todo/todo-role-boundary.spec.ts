// @vitest-environment happy-dom
// CMP-261230-1248: サポーター・ゲストは TODO を見ることも含めて不可。押しても断られる選択肢を出さない／断られた・失敗した取得を「なし」に見せない。
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import TodoComments from '~/components/todos/TodoComments.vue'
import TodoCreateDialog from '~/components/todo/TodoCreateDialog.vue'
import TodoHandoffDialog from '~/components/todo/TodoHandoffDialog.vue'
import { useTodoGanttView } from '~/composables/useTodoGanttView'

const stores = vi.hoisted(() => ({ teams: [] as unknown[], organizations: [] as unknown[] }))
const api = vi.hoisted(() => ({ getComments: vi.fn(), getMembers: vi.fn(), createTodo: vi.fn(), createPersonalTodo: vi.fn(), handoff: vi.fn() }))
const ui = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), push: vi.fn(), showUndoToast: vi.fn() }))

mockNuxtImport('useI18n', () => () => ({ t: (key: string, values?: { name?: string }) => (values?.name ? `${key}:${values.name}` : key), locale: { value: 'ja' } }))
mockNuxtImport('useTeamStore', () => () => ({ myTeams: stores.teams, lastFetchError: null }))
mockNuxtImport('useOrganizationStore', () => () => ({ myOrganizations: stores.organizations, lastFetchError: null }))
mockNuxtImport('useTodoGantt', () => () => ({}))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 } }))
mockNuxtImport('useNotification', () => () => ({ success: ui.success, error: ui.error, warn: ui.warn }))
mockNuxtImport('useUndoToast', () => () => ({ showUndoToast: ui.showUndoToast }))
mockNuxtImport('useRouter', () => () => ({ push: ui.push }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useTodoApi', () => () => ({ getComments: api.getComments, createTodo: api.createTodo, createPersonalTodo: api.createPersonalTodo, handoff: api.handoff }))
mockNuxtImport('useTeamApi', () => () => ({ getMembers: api.getMembers }))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers: api.getMembers }))
mockNuxtImport('useTodoStatusLabelApi', () => () => ({ listLabels: vi.fn().mockResolvedValue({ data: [] }) }))

const scope = (id: number, role: string) => ({ id, slug: `s${id}`, name: `S${id}`, nickname1: null, role })

describe('マイTODO のガントの選択肢', () => {
  it('サポーター・ゲストのチーム・組織を出さない', () => {
    stores.teams = [scope(1, 'MEMBER'), scope(2, 'SUPPORTER'), scope(3, 'GUEST')]
    stores.organizations = [scope(4, 'ADMIN'), scope(5, 'SUPPORTER'), scope(6, 'DEPUTY_ADMIN')]
    expect(useTodoGanttView().scopeOptions.value.map(o => o.value)).toEqual(['personal', 'team:1', 'org:4', 'org:6'])
  })
})

describe('マイTODO の作成先', () => {
  const DRAFT_KEY = 'todo-create-draft-anon'
  const draft = (scopeType: string, scopeId: string | null) => localStorage.setItem(DRAFT_KEY, JSON.stringify({
    title: '書きかけ', description: '説明', priority: 'HIGH', startDate: null, dueDate: null, scopeType, scopeId,
  }))
  const Select = defineComponent({
    name: 'Select',
    props: { options: { type: Array, default: () => [] }, modelValue: { type: [Object, String], default: null } },
    emits: ['update:modelValue'],
    setup: () => () => h('div'),
  })
  const InputText = defineComponent({ name: 'InputText', props: { modelValue: { type: String, default: '' } }, setup: () => () => h('input') })
  const Button = defineComponent({ name: 'Button', props: { icon: { type: String, default: '' }, disabled: Boolean }, setup: () => () => h('button') })

  async function open() {
    const wrapper = mount(TodoCreateDialog, {
      props: { visible: false },
      global: {
        mocks: { $t: (key: string) => key },
        stubs: { Dialog: { template: '<div><slot /><slot name="footer" /></div>' }, Select, InputText, Button, Textarea: true, DatePicker: true },
      },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    const scopeSelect = () => wrapper.findAllComponents(Select)[0]!
    const submit = () => wrapper.findAllComponents(Button).find(b => b.props('icon') === 'pi pi-check')!
    return { wrapper, scopeSelect, submit }
  }

  beforeEach(() => {
    localStorage.removeItem(DRAFT_KEY)
    api.createTodo.mockReset().mockResolvedValue({})
    api.createPersonalTodo.mockReset().mockResolvedValue({})
    for (const f of [ui.success, ui.push, ui.showUndoToast]) f.mockReset()
    stores.teams = [scope(1, 'MEMBER'), scope(2, 'SUPPORTER'), scope(3, 'GUEST')]
    stores.organizations = [scope(4, 'ADMIN'), scope(5, 'SUPPORTER')]
  })

  it('サポーター・ゲストのチーム・組織を出さない', async () => {
    const { wrapper, scopeSelect } = await open()
    expect((scopeSelect().props('options') as { label: string }[]).map(o => o.label)).toEqual(['todo.create.scope_personal', 'S1', 'S4'])
    wrapper.unmount()
  })

  it('下書きの作成先が選べなくなっていたら、入力を残したまま選び直すまで作成させない', async () => {
    draft('TEAM', '2')
    const { wrapper, scopeSelect, submit } = await open()
    expect(wrapper.findComponent(InputText).props('modelValue')).toBe('書きかけ')
    expect(scopeSelect().props('modelValue')).toBeNull()
    expect(wrapper.find('[data-testid="todo-create-scope-reselect"]').exists()).toBe(true)
    expect(wrapper.find('details').element.open).toBe(true)
    expect(submit().props('disabled')).toBe(true)

    await scopeSelect().vm.$emit('update:modelValue', (scopeSelect().props('options') as unknown[])[1])
    await flushPromises()
    expect(wrapper.find('[data-testid="todo-create-scope-reselect"]').exists()).toBe(false)
    await submit().trigger('click')
    await flushPromises()
    expect(api.createTodo).toHaveBeenCalledExactlyOnceWith('team', 's1', expect.objectContaining({ title: '書きかけ', description: '説明', priority: 'HIGH' }))
    expect(api.createPersonalTodo).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('下書きの作成先が選べるなら、そのまま復元する', async () => {
    draft('ORGANIZATION', '4')
    const { wrapper, scopeSelect } = await open()
    expect(scopeSelect().props('modelValue')).toMatchObject({ label: 'S4' })
    expect(wrapper.find('[data-testid="todo-create-scope-reselect"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it.each([
    ['チーム', 'TEAM', '1', 'S1', '/teams/s1/todos'],
    ['組織', 'ORGANIZATION', '4', 'S4', '/organizations/s4/todos'],
  ])('%sに作ったら、作成先の名前を伝え、そこの TODO 一覧へ移れる', async (_, scopeType, scopeId, name, path) => {
    draft(scopeType, scopeId)
    const { wrapper, submit } = await open()
    await submit().trigger('click')
    await flushPromises()
    expect(ui.success).not.toHaveBeenCalled()
    expect(ui.showUndoToast).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      severity: 'success', summary: `todo.create.create_success_in:${name}`, undoLabel: 'todo.create.open_scope_list',
    }))
    expect(api.createTodo.mock.calls[0]![2], '勝手に担当者を付けない').not.toHaveProperty('assigneeIds')
    expect(ui.push).not.toHaveBeenCalled()
    ui.showUndoToast.mock.calls[0]![0].onUndo()
    expect(ui.push).toHaveBeenCalledExactlyOnceWith(path)
    wrapper.unmount()
  })

  it('個人に作ったときの通知は従来どおり', async () => {
    draft('PERSONAL', null)
    const { wrapper, submit } = await open()
    await submit().trigger('click')
    await flushPromises()
    expect(ui.success).toHaveBeenCalledExactlyOnceWith('todo.create.create_success')
    expect(ui.showUndoToast).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})

describe('引き継ぎが断られたとき', () => {
  it.each([
    ['COMMON_002', 'handoff.error.forbidden'],
    ['TODO_010', 'handoff.error.notFound'],
    ['COMMON_999', 'handoff.error.generic'],
  ])('%s は %s を出し、ダイアログを閉じない', async (code, message) => {
    api.getMembers.mockResolvedValue({ data: [] })
    api.handoff.mockReset().mockRejectedValue({ data: { error: { code } } })
    ui.error.mockReset()
    const field = (name: string) => defineComponent({ name, emits: ['update:modelValue'], setup: () => () => h('div') })
    const MultiSelect = field('MultiSelect')
    const TodoStatusLabelSelect = field('TodoStatusLabelSelect')
    const Button = defineComponent({ name: 'Button', props: { icon: { type: String, default: '' } }, setup: () => () => h('button') })
    const wrapper = mount(TodoHandoffDialog, {
      props: { visible: false, scopeType: 'team', scopeId: 's1', todoId: 1, todoTitle: 'T' },
      global: { stubs: { Dialog: { template: '<div><slot /></div>' }, MultiSelect, TodoStatusLabelSelect, Button, Textarea: true } },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    wrapper.findComponent(MultiSelect).vm.$emit('update:modelValue', [4])
    wrapper.findComponent(TodoStatusLabelSelect).vm.$emit('update:modelValue', 2)
    const send = () => wrapper.findAllComponents(Button).find(b => b.props('icon') === 'pi pi-send')!.trigger('click')
    await send()
    await send()
    await flushPromises()
    expect(api.handoff).toHaveBeenCalledTimes(1)
    expect(ui.error).toHaveBeenCalledExactlyOnceWith(message)
    expect(wrapper.emitted('update:visible')).toBeUndefined()
    wrapper.unmount()
  })
})

describe('引き継ぎの宛先', () => {
  it('サポーター・ゲストを候補に出さない', async () => {
    const member = (userId: number, roleName: string) => ({ userId, displayName: `U${userId}`, avatarUrl: null, roleName })
    api.getMembers.mockResolvedValue({
      data: [member(1, 'MEMBER'), member(2, 'SUPPORTER'), member(3, 'GUEST'), member(4, 'DEPUTY_ADMIN')],
      meta: { totalPages: 1, page: 0, size: 100, totalElements: 4 },
    })
    const MultiSelect = defineComponent({ name: 'MultiSelect', props: { options: { type: Array, default: () => [] } }, setup: () => () => h('div') })
    const wrapper = mount(TodoHandoffDialog, {
      props: { visible: false, scopeType: 'team', scopeId: 's1', todoId: 1, todoTitle: 'T' },
      global: {
        mocks: { $t: (key: string) => key },
        stubs: { Dialog: { template: '<div><slot /><slot name="footer" /></div>' }, MultiSelect, Button: true, Textarea: true, TodoStatusLabelSelect: true, Avatar: true },
      },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    expect((wrapper.findComponent(MultiSelect).props('options') as { userId: number }[]).map(m => m.userId)).toEqual([1, 4])
  })
})

describe('コメント欄', () => {
  beforeEach(() => { api.getComments.mockReset() })
  const render = async () => {
    const wrapper = mount(TodoComments, {
      props: { scopeType: 'team', scopeId: 's1', todoId: 1 },
      global: { mocks: { $t: (key: string) => key }, stubs: { DashboardErrorState: true, Skeleton: true, Button: true, Textarea: true, Avatar: true } },
    })
    await flushPromises()
    return wrapper
  }

  it('取得に失敗したら「コメントなし」ではなく失敗を出す', async () => {
    api.getComments.mockRejectedValue(new Error('failed'))
    const wrapper = await render()
    expect(wrapper.find('[testid="todo-comments-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('todo_page.comment.empty')
  })

  it('0件なら「コメントなし」を出す', async () => {
    api.getComments.mockResolvedValue({ data: [] })
    const wrapper = await render()
    expect(wrapper.find('[testid="todo-comments-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('todo_page.comment.empty')
  })
})
