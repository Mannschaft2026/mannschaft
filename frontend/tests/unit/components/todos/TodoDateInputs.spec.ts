import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import Button from 'primevue/button'
import DatePicker from 'primevue/datepicker'
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
import TodoCreateDialog from '~/components/todo/TodoCreateDialog.vue'
import TodoForm from '~/components/todos/TodoForm.vue'
import QuickMemoConvertDialog from '~/components/quick-memo/QuickMemoConvertDialog.vue'
import TodoDetailPage from '~/pages/todos/[id].vue'
import type { QuickMemoResponse } from '~/types/quickMemo'
import { useAuthStore } from '~/stores/useAuthStore'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'

applyDatePickerManualInputFix(DatePicker)

const api = vi.hoisted(() => ({
  createPersonalTodo: vi.fn(),
  updatePersonalTodo: vi.fn(),
  getPersonalTodo: vi.fn(),
  createTodo: vi.fn(),
  updateTodo: vi.fn(),
  getTodo: vi.fn(),
  convertToTodo: vi.fn(),
}))
mockNuxtImport('useTodoApi', () => () => api)
mockNuxtImport('useQuickMemoApi', () => () => ({ convertToTodo: api.convertToTodo }))
mockNuxtImport('useTeamStore', () => () => ({ myTeams: [] }))
mockNuxtImport('useOrganizationStore', () => () => ({ myOrganizations: [] }))
mockNuxtImport('useRoute', () => () => ({ params: { id: '41' } }))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: vi.fn(),
  getFieldErrors: () => ({}),
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))

const record = {
  id: 41,
  content: { title: '予定の下書き', startDate: '2099-09-15', progressRate: 5 },
  schedule: { dueDate: '2099-09-19', dueTime: '17:30:00' },
  priority: 'LOW',
  assignees: [],
}
const memo: QuickMemoResponse = {
  id: 21, title: 'クイックメモ', body: null, status: 'UNSORTED',
  tags: [], attachments: [], reminders: [], reminderUsesDefault: false,
  createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z',
}
const Dialog = defineComponent({
  props: { visible: Boolean },
  emits: ['hide'],
  setup: (_, { slots }) => () => h('div', [slots.default?.(), slots.footer?.()]),
})
const stubs = { Dialog, Select: true }

function action(wrapper: VueWrapper, icon: string) {
  const button = wrapper.findAllComponents(Button).find(candidate => candidate.props('icon') === icon)
  if (!button) throw new Error(`ボタンがありません: ${icon}`)
  return button
}

async function openDetail() {
  const wrapper = await mountSuspended(TodoDetailPage, {
    attachTo: document.body,
    global: { stubs: { PageHeader: true, TodoStatusLabelSelect: true, Select: true } },
  })
  await flushPromises()
  return wrapper
}

async function openDateCard(wrapper: VueWrapper, label: 'startDate' | 'dueDate') {
  const caption = wrapper.vm.$t(`todo.field.${label}`)
  const card = wrapper.findAll('p').find(candidate => candidate.text() === caption)
  if (!card) throw new Error(`日付カードがありません: ${caption}`)
  await card.trigger('click')
}

function useWestProfile() {
  useAuthStore().user = {
    id: 1, email: 'user@example.com', fullName: 'Test User', profileImageUrl: null, timezone: 'Etc/GMT+12',
  }
}

beforeEach(() => {
  for (const method of Object.values(api)) method.mockReset().mockResolvedValue({ data: record })
  api.convertToTodo.mockResolvedValue({ data: { todoId: 41 } })
  localStorage.removeItem('todo-create-draft-anon')
})
afterEach(() => {
  localStorage.removeItem('todo-create-draft-anon')
  useAuthStore().user = null
})

describe('CMP-260910-1557 ToDo 日付入力', () => {
  it('ToDo閲覧カードは日付をプロフィールTZへ投影せず、編集欄と同日を表示する', async () => {
    api.getPersonalTodo.mockResolvedValue({
      data: {
        ...record,
        content: { ...record.content, startDate: '2099-09-30' },
        schedule: { ...record.schedule, dueDate: '2099-10-01' },
        completedAt: '2099-09-30T23:30:00Z',
      },
    })
    const wrapper = await openDetail()
    try {
      useAuthStore().user = {
        id: 1, email: 'user@example.com', fullName: 'Test User', profileImageUrl: null, timezone: 'Asia/Tokyo',
      }
      await nextTick()
      for (const [field, expected] of [['startDate', 'Sep 30, 2099'], ['dueDate', 'Oct 1, 2099']]) {
        const title = wrapper.vm.$t(`todo.field.${field}`)
        const label = wrapper.findAll('p').find(candidate => candidate.text() === title)
        expect(label?.element.nextElementSibling?.textContent?.trim()).toBe(expected)
      }
      expect(wrapper.text()).toContain('10/01/2099 08:30')
      await openDateCard(wrapper, 'startDate')
      expect(wrapper.getComponent(DatePicker).get('input').element.value).toBe('2099/09/30')
    } finally {
      wrapper.unmount()
    }
  })

  // PUT は全項目の置き換え。送らないとプロジェクトから外れ、子を持つ TODO は 400 で断られる（CMP-261230-1248）
  it('チームの TODO を編集しても、プロジェクトとマイルストーンの紐付けを送り返す', async () => {
    api.getTodo.mockResolvedValue({ data: { ...record, scope: { projectId: 5, milestoneId: 6 } } })
    const wrapper = await mountSuspended(TodoForm, {
      props: { visible: true, scopeType: 'team', scopeId: 'team-a', todoId: 41 },
      global: { stubs },
    })
    try {
      await flushPromises()
      await wrapper.get('[data-testid="team-todo-form-submit"]').trigger('click')
      expect(api.updateTodo).toHaveBeenCalledExactlyOnceWith('team', 'team-a', 41, expect.objectContaining({ projectId: 5, milestoneId: 6 }))
    } finally {
      wrapper.unmount()
    }
  })

  it('チーム期限の暦日は端末とプロフィールTZが異なっても同じ日を表示・保存する', async () => {
    const wrapper = await mountSuspended(TodoForm, {
      props: { visible: true, scopeType: 'team', scopeId: 'team-a', todoId: 41 },
      global: { stubs },
    })
    try {
      useWestProfile()
      await flushPromises()
      const input = wrapper.getComponent(DatePicker).get('input')
      expect(input.element.value).toBe('2099/09/19')
      await input.setValue('2099/09/22')
      await wrapper.get('[data-testid="team-todo-form-submit"]').trigger('click')
      expect(api.updateTodo).toHaveBeenCalledExactlyOnceWith('team', 'team-a', 41, expect.objectContaining({
        startDate: '2099-09-15', dueDate: '2099-09-22', dueTime: '17:30:00',
      }))
    } finally {
      wrapper.unmount()
    }
  })

  it.each([false, true])('個人の日付は端末とプロフィールTZが異なっても同じ日を表示・保存する（インライン: %s）', async (inline) => {
    const wrapper = await openDetail()
    try {
      useWestProfile()
      if (inline) await openDateCard(wrapper, 'startDate')
      else await action(wrapper, 'pi pi-pencil').trigger('click')
      const pickers = wrapper.findAllComponents(DatePicker)
      const start = pickers[0]!.get('input')
      expect(start.element.value).toBe('2099/09/15')
      await start.setValue('2099/09/17')
      if (!inline) {
        const due = pickers[1]!.get('input')
        expect(due.element.value).toBe('2099/09/19')
        await due.setValue('2099/09/22')
      }
      await action(wrapper, 'pi pi-check').trigger('click')
      expect(api.updatePersonalTodo).toHaveBeenCalledExactlyOnceWith(41, expect.objectContaining({
        startDate: '2099-09-17', dueDate: inline ? '2099-09-19' : '2099-09-22', dueTime: '17:30:00',
      }))
    } finally {
      wrapper.unmount()
    }
  })

  it('メモ変換の期限を端末とプロフィールTZが異なっても指定日で保存する', async () => {
    const wrapper = await mountSuspended(QuickMemoConvertDialog, {
      props: { memo, visible: true }, global: { stubs },
    })
    try {
      useWestProfile()
      await wrapper.getComponent(DatePicker).get('input').setValue('2099-09-22')
      const submit = wrapper.findAllComponents(Button).find(button =>
        button.props('label') === wrapper.vm.$t('quick_memo.convert_modal.submit'),
      )!
      await submit.trigger('click')
      expect(api.convertToTodo).toHaveBeenCalledExactlyOnceWith(21, expect.objectContaining({ dueDate: '2099-09-22' }))
    } finally {
      wrapper.unmount()
    }
  })

  it.each([
    [0, 'keydown', 'startDate'],
    [1, 'click', 'dueDate'],
  ] as const)('作成フォームの日付欄 %s が無効なら %s で送らない', async (index, actionType, key) => {
    const wrapper = await mountSuspended(TodoCreateDialog, { props: { visible: true }, global: { stubs } })
    try {
      const title = wrapper.get('input[data-testid="todo-create-title"]')
      await title.setValue('手入力の日付')
      const picker = wrapper.findAllComponents(DatePicker)[index]!
      const field = picker.get('input')
      await field.setValue('2099/09/15')
      await field.setValue('2099/09/29 extra')
      await field.trigger('blur')
      if (actionType === 'keydown') await title.trigger('keydown', { key: 'Enter' })
      else await action(wrapper, 'pi pi-check').trigger('click')
      expect(api.createPersonalTodo).not.toHaveBeenCalled()
      expect(wrapper.get('details').element.open).toBe(true)
      expect(wrapper.get('[role="alert"]').text()).toBe('Enter a valid date.')
      await field.setValue('2099/09/18')
      await action(wrapper, 'pi pi-check').trigger('click')
      expect(api.createPersonalTodo).toHaveBeenCalledExactlyOnceWith(
        expect.objectContaining({ [key]: '2099-09-18' }),
      )
    } finally {
      wrapper.unmount()
    }
  })

  it('無効な日付では自動と閉じる際の下書きを上書きせず、修正後に保存を再開する', async () => {
    const wrapper = await mountSuspended(TodoCreateDialog, { props: { visible: true }, global: { stubs } })
    try {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      const title = wrapper.get('input[data-testid="todo-create-title"]')
      const dates = wrapper.findAllComponents(DatePicker)
      const startDate = dates[0]!.get('input')
      const dueDate = dates[1]!.get('input')
      await title.setValue('有効な下書き')
      await startDate.setValue('2099/09/15')
      await dueDate.setValue('2099/09/18')
      await vi.advanceTimersByTimeAsync(1000)
      const saved = () => localStorage.getItem('todo-create-draft-anon')
      const original = saved()
      expect(JSON.parse(original ?? '{}').title).toBe('有効な下書き')

      await startDate.setValue('2099/09/29 extra')
      await title.setValue('修正中の下書き')
      await vi.advanceTimersByTimeAsync(1000)
      expect(saved()).toBe(original)

      await startDate.setValue('2099/09/16')
      await vi.advanceTimersByTimeAsync(1000)
      const recovered = saved()
      expect(JSON.parse(recovered ?? '{}')).toMatchObject({
        title: '修正中の下書き',
        startDate: new Date(2099, 8, 16).toISOString(),
        dueDate: new Date(2099, 8, 18).toISOString(),
      })

      await dueDate.setValue('2099/09/')
      await title.setValue('残さない途中値')
      wrapper.getComponent(Dialog).vm.$emit('hide')
      await nextTick()
      expect(saved()).toBe(recovered)
    } finally {
      vi.useRealTimers()
      wrapper.unmount()
    }
  })

  it('チームToDoフォームは不正な期限を送らず、明示消去すると期限を空にできる', async () => {
    const wrapper = await mountSuspended(TodoForm, {
      props: { visible: false, scopeType: 'team', scopeId: 'team-a', todoId: 41 },
      global: { stubs },
    })
    try {
      await wrapper.setProps({ visible: true })
      await flushPromises()
      const field = wrapper.getComponent(DatePicker).get('input')
      await field.setValue('2099/09/')
      const save = wrapper.get('[data-testid="team-todo-form-submit"]')
      await save.trigger('click')
      expect(api.updateTodo).not.toHaveBeenCalled()
      await field.setValue('')
      await save.trigger('click')
      expect(api.updateTodo).toHaveBeenCalledExactlyOnceWith('team', 'team-a', 41, expect.objectContaining({
        dueDate: undefined, startDate: '2099-09-15', dueTime: '17:30:00',
      }))
    } finally {
      wrapper.unmount()
    }
  })

  it.each([
    [0, 'startDate'],
    [1, 'dueDate'],
  ] as const)('個人ToDo一括編集 %s は無効な日付を保存しない', async (index, key) => {
    const wrapper = await openDetail()
    try {
      await action(wrapper, 'pi pi-pencil').trigger('click')
      const field = wrapper.findAllComponents(DatePicker)[index]!.get('input')
      await field.setValue('2099/09/31')
      await field.trigger('blur')
      await action(wrapper, 'pi pi-check').trigger('click')
      expect(api.updatePersonalTodo).not.toHaveBeenCalled()
      await field.setValue('')
      await action(wrapper, 'pi pi-check').trigger('click')
      expect(api.updatePersonalTodo).toHaveBeenCalledExactlyOnceWith(41, expect.objectContaining({
        startDate: '2099-09-15', dueDate: '2099-09-19', dueTime: '17:30:00', [key]: null,
      }))
    } finally {
      wrapper.unmount()
    }
  })

  it.each(['startDate', 'dueDate'] as const)('個人ToDoインライン %s は手入力だけで送らず、カレンダーでの修正後に1回だけ保存する', async (key) => {
    const wrapper = await openDetail()
    try {
      await openDateCard(wrapper, key)
      const picker = wrapper.getComponent(DatePicker)
      const field = picker.get('input')
      await field.setValue('2099/09/')
      expect(api.updatePersonalTodo).not.toHaveBeenCalled()
      await action(wrapper, 'pi pi-check').trigger('click')
      expect(api.updatePersonalTodo).not.toHaveBeenCalled()
      await field.trigger('blur')
      const button = picker.get('button[aria-haspopup="dialog"]')
      await button.trigger('click')
      const calendar = document.getElementById(button.attributes('aria-controls') ?? '')
      const chosenDay = key === 'startDate' ? 16 : 22
      const day = calendar?.querySelector<HTMLElement>(`td[aria-label="${chosenDay}"] span`)
      expect(day).not.toBeNull()
      day!.click()
      await nextTick()
      expect(api.updatePersonalTodo).not.toHaveBeenCalled()
      await action(wrapper, 'pi pi-check').trigger('click')
      expect(api.updatePersonalTodo).toHaveBeenCalledExactlyOnceWith(41, expect.objectContaining({
        startDate: '2099-09-15', dueDate: '2099-09-19', dueTime: '17:30:00', [key]: `2099-09-${chosenDay}`,
      }))
    } finally {
      wrapper.unmount()
    }
  })

  it('編集対象を切り替えた後に旧フォームの応答が返っても旧日付を送らない', async () => {
    let resolveFirst!: (value: unknown) => void
    const first = new Promise(resolve => { resolveFirst = resolve })
    api.getTodo.mockReturnValueOnce(first).mockResolvedValueOnce({
      data: { ...record, content: { title: '別のTODO', startDate: '2099-09-17' } },
    })
    const wrapper = await mountSuspended(TodoForm, {
      props: { visible: false, scopeType: 'team', scopeId: 'team-a', todoId: 41 },
      global: { stubs },
    })
    try {
      await wrapper.setProps({ visible: true })
      await wrapper.setProps({ todoId: 42 })
      await flushPromises()
      resolveFirst({ data: record })
      await flushPromises()
      await wrapper.get('[data-testid="team-todo-form-submit"]').trigger('click')
      expect(api.updateTodo).toHaveBeenCalledExactlyOnceWith('team', 'team-a', 42, expect.objectContaining({
        title: '別のTODO', startDate: '2099-09-17', dueDate: '2099-09-19',
      }))
    } finally {
      wrapper.unmount()
    }
  })

  it('個人のインライン期限は同じ描画中の二度押しでも更新を1件にする', async () => {
    let finish!: (value: unknown) => void
    api.updatePersonalTodo.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const wrapper = await openDetail()
    try {
      await openDateCard(wrapper, 'dueDate')
      await wrapper.getComponent(DatePicker).get('input').setValue('2099/09/22')
      const save = action(wrapper, 'pi pi-check').element
      save.dispatchEvent(new MouseEvent('click', { bubbles: true }))
      save.dispatchEvent(new MouseEvent('click', { bubbles: true }))
      expect(api.updatePersonalTodo).toHaveBeenCalledExactlyOnceWith(
        41, expect.objectContaining({ dueDate: '2099-09-22', dueTime: '17:30:00' }),
      )
      finish({ data: record })
      await flushPromises()
    } finally {
      wrapper.unmount()
    }
  })

  it('クイックメモ変換は最小日より前と余分な末尾を拒否し、明示消去で期限なしにできる', async () => {
    const wrapper = await mountSuspended(QuickMemoConvertDialog, {
      props: { memo, visible: true },
      global: { stubs },
    })
    try {
      const field = wrapper.getComponent(DatePicker).get('input')
      const submit = wrapper.findAllComponents(Button).find(button =>
        button.props('label') === wrapper.vm.$t('quick_memo.convert_modal.submit'),
      )!
      await field.setValue('2099-09-15')
      for (const date of ['2000-09-15', '2099-09-15 extra']) {
        await field.setValue(date)
        await field.trigger('blur')
        await submit.trigger('click')
        expect(api.convertToTodo).not.toHaveBeenCalled()
      }
      await field.setValue('')
      await submit.trigger('click')
      expect(api.convertToTodo).toHaveBeenCalledExactlyOnceWith(21, expect.objectContaining({ dueDate: undefined }))
    } finally {
      wrapper.unmount()
    }
  })
})
