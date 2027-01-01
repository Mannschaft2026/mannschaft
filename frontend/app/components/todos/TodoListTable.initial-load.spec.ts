import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick, ref } from 'vue'
import { useNuxtApp } from '#imports'
import TodoListTable from './TodoListTable.vue'
import { useScopeNotFound } from '~/composables/useScopeNotFound'

const { listTodos, events } = vi.hoisted(() => ({
  listTodos: vi.fn(),
  events: [] as string[],
}))
mockNuxtImport('useTodoApi', () => () => ({ listTodos }))

const props = { scopeType: 'team' as const, scopeId: 'team-a', isAdminOrDeputy: false, canDelete: false }
const TableProbe = defineComponent({
  name: 'TableProbe',
  setup() {
    events.push('table-setup')
    return () => h('div')
  },
})
const options = { global: { stubs: { DataTable: TableProbe } } }

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

beforeEach(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
  events.length = 0
  listTodos.mockReset().mockImplementation(async () => {
    events.push('request')
    return { data: [], meta: { total: 0 } }
  })
  useScopeNotFound().reset()
})

describe('初回一覧要求と子の描画順', () => {
  it('チームは表の子setupより先に開始し、マウント後も1要求だけ', async () => {
    const wrapper = await mountSuspended(TodoListTable, { props, ...options })
    await flush()
    expect(events.slice(0, 2)).toEqual(['request', 'table-setup'])
    expect(listTodos).toHaveBeenCalledExactlyOnceWith('team', 'team-a', {
      status: undefined, priority: undefined, page: 0, size: 20, sort: 'RECENT',
    })
    wrapper.unmount()
  })

  it('組織は従来どおり子setup後のマウントで開始する', async () => {
    const wrapper = await mountSuspended(TodoListTable, {
      props: { ...props, scopeType: 'organization', scopeId: 'org-a' }, ...options,
    })
    await flush()
    expect(events.slice(0, 2)).toEqual(['table-setup', 'request'])
    expect(listTodos).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('親が子を出さない間は要求せず、許可後に描画前の1要求だけを始める', async () => {
    const allowed = ref(false)
    const ParentGate = defineComponent({
      setup: () => () => allowed.value ? h(TodoListTable, props) : h('div'),
    })
    const wrapper = await mountSuspended(ParentGate, options)
    expect(listTodos).not.toHaveBeenCalled()
    allowed.value = true
    await flush()
    expect(events.slice(0, 2)).toEqual(['request', 'table-setup'])
    expect(listTodos).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('破棄後に届く初回403は現在の画面を見つかりませんへ変えない', async () => {
    let reject!: (cause: unknown) => void
    listTodos.mockReturnValue(new Promise((_resolve, rejectRequest) => { reject = rejectRequest }))
    const wrapper = await mountSuspended(TodoListTable, { props, ...options })
    wrapper.unmount()
    reject({ statusCode: 403 })
    await flush()
    expect(useScopeNotFound().notFound.value).toBe(false)
  })
})
