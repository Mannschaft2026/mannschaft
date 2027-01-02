// @vitest-environment happy-dom
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick, ref } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import TeamTodos from '~/pages/teams/[slug]/todos/index.vue'

const state = vi.hoisted(() => ({ refresh: vi.fn(), initialLoad: vi.fn() }))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' } }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(true), isAdminOrDeputy: ref(true), isMember: ref(true), loadPermissions: vi.fn(),
}))

vi.mock('~/components/todos/TodoListTable.vue', async () => {
  const { defineComponent, h, onMounted } = await import('vue')
  return { default: defineComponent({
    name: 'TodoTableStub', emits: ['edit'],
    setup(_, { expose }) {
      expose({ refresh: state.refresh })
      onMounted(state.initialLoad)
      return () => h('div')
    },
  }) }
})
vi.mock('~/components/todos/TodoForm.vue', async () => {
  const { defineComponent, h } = await import('vue')
  return { default: defineComponent({
    name: 'TodoFormStub', props: ['visible', 'todoId'], emits: ['saved', 'update:visible'],
    setup: () => () => h('div'),
  }) }
})

const form = { name: 'TodoFormStub' }
const table = { name: 'TodoTableStub' }
function renderPage() {
  state.refresh.mockReset()
  state.initialLoad.mockReset()
  return mount(TeamTodos, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        PageHeader: true,
        Button: defineComponent({ setup: (_, { attrs }) => () => h('button', attrs) }),
      },
    },
  })
}
const waitForForm = async (wrapper: ReturnType<typeof renderPage>) => {
  await vi.waitFor(() => expect(wrapper.findComponent(form).exists()).toBe(true))
}
const waitForTable = async (wrapper: ReturnType<typeof renderPage>) => {
  await vi.waitFor(() => expect(wrapper.findComponent(table).exists()).toBe(true))
}

describe('チーム TODO フォームの遅延表示', () => {
  it('保存後の一覧更新と、フォームの遅延表示・閉鎖後の保持を行う', async () => {
    const reopenedPage = renderPage()
    await waitForTable(reopenedPage)
    expect(reopenedPage.findAllComponents(form)).toHaveLength(0)
    await reopenedPage.get('[data-testid="team-todo-create"]').trigger('click')
    await waitForForm(reopenedPage)
    let forms = reopenedPage.findAllComponents(form)
    forms[0]!.vm.$emit('saved')
    expect(state.refresh).toHaveBeenCalledTimes(1)
    expect(forms).toHaveLength(1)
    expect(forms[0]!.props('visible')).toBe(true)
    const createInstance = forms[0]!.vm
    forms[0]!.vm.$emit('update:visible', false)
    await nextTick()
    expect(reopenedPage.findAllComponents(form)[0]!.vm).toBe(createInstance)
    expect(reopenedPage.findAllComponents(form)[0]!.props('visible')).toBe(false)
    await reopenedPage.get('[data-testid="team-todo-create"]').trigger('click')
    expect(reopenedPage.findAllComponents(form)[0]!.props('visible')).toBe(true)
    reopenedPage.getComponent(table).vm.$emit('edit', 42)
    await vi.waitFor(() => expect(reopenedPage.findAllComponents(form)).toHaveLength(2))
    forms = reopenedPage.findAllComponents(form)
    expect(forms[1]!.props('visible')).toBe(true)
    expect(forms[1]!.props('todoId')).toBe(42)
    const editInstance = forms[1]!.vm
    forms[1]!.vm.$emit('update:visible', false)
    await nextTick()
    expect(reopenedPage.findAllComponents(form)[1]!.vm).toBe(editInstance)
    expect(reopenedPage.findAllComponents(form)[1]!.props('visible')).toBe(false)
    reopenedPage.getComponent(table).vm.$emit('edit', 43)
    await nextTick()
    expect(reopenedPage.findAllComponents(form)[1]!.props('todoId')).toBe(43)
    expect(reopenedPage.findAllComponents(form)[1]!.props('visible')).toBe(true)
    await flushPromises()
    reopenedPage.unmount()
  })
})
