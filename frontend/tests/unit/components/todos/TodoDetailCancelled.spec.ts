import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import TodoStatusLabelBadge from '~/components/todo/TodoStatusLabelBadge.vue'
import TodoDetailPage from '~/pages/todos/[id].vue'
import { useAuthStore } from '~/stores/useAuthStore'
import { resolveApiErrorMessage } from '~/utils/resolveApiErrorMessage'

/**
 * CMP-261202-1548 アリシゼーション ALZ-1 — 取り消し済み（CANCELLED）ToDo の詳細表示。
 *
 * シフト ToDo は割当解除・シフト表のアーカイブでシステムが CANCELLED にする。マイ TODO 一覧からは外れるが、
 * 詳細を URL 直打ちで開いたときに状態が「-」ではなく「取り消し済み」と分かり、ステータス選択欄を出さないこと。
 */

const api = vi.hoisted(() => ({
  getPersonalTodo: vi.fn(),
  changeTodoStatusById: vi.fn(),
  updatePersonalTodo: vi.fn(),
}))
mockNuxtImport('useTodoApi', () => () => api)
mockNuxtImport('useRoute', () => () => ({ params: { id: '77' } }))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: vi.fn(),
  getFieldErrors: () => ({}),
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))

const base = {
  id: 77,
  content: { title: 'シフト勤務', progressRate: 0 },
  schedule: { dueDate: '2099-09-19' },
  priority: 'MEDIUM',
  statusLabel: null,
  assignees: [],
}

async function openDetail(status: string): Promise<VueWrapper> {
  api.getPersonalTodo.mockResolvedValue({ data: { ...base, status } })
  const wrapper = await mountSuspended(TodoDetailPage, {
    global: { stubs: { PageHeader: true, TodoStatusLabelSelect: true, Select: true } },
  })
  await flushPromises()
  return wrapper
}

function statusCard(wrapper: VueWrapper) {
  const caption = wrapper.vm.$t('todo.field.status')
  const label = wrapper.findAll('p').find(p => p.text() === caption)
  if (!label) throw new Error('ステータスカードがありません')
  return label.element.parentElement as HTMLElement
}

beforeEach(() => {
  for (const method of Object.values(api)) method.mockReset()
  useAuthStore().user = {
    id: 1, email: 'user@example.com', fullName: 'Test User', profileImageUrl: null, timezone: 'Asia/Tokyo',
  }
})
afterEach(() => {
  useAuthStore().user = null
})

describe('CMP-261202-1548 ALZ-1: 取り消し済み ToDo の詳細', () => {
  it('ステータスカードに「取り消し済み」を出し、「-」にしない', async () => {
    const wrapper = await openDetail('CANCELLED')
    try {
      const card = statusCard(wrapper)
      const cancelled = wrapper.vm.$t('todo.statusLabel.cancelled')
      expect(cancelled).not.toBe('todo.statusLabel.cancelled')
      expect(card.textContent).toContain(cancelled)
      expect(card.textContent?.replace(wrapper.vm.$t('todo.field.status'), '').trim()).not.toBe('-')
    } finally {
      wrapper.unmount()
    }
  })

  it('ステータス選択欄を出さず、変更できない旨を表示する', async () => {
    const wrapper = await openDetail('CANCELLED')
    try {
      expect(wrapper.findComponent({ name: 'TodoStatusLabelSelect' }).exists()).toBe(false)
      expect(wrapper.text()).toContain(wrapper.vm.$t('todo.statusChange.cancelledNote'))

      // ステータスカードを押してもインライン編集（選択欄）は開かない
      statusCard(wrapper).click()
      await flushPromises()
      expect(wrapper.findComponent({ name: 'TodoStatusLabelSelect' }).exists()).toBe(false)
      expect(api.changeTodoStatusById).not.toHaveBeenCalled()
    } finally {
      wrapper.unmount()
    }
  })

  it('境界: 未完了の ToDo はステータス選択欄を従来どおり出す', async () => {
    const wrapper = await openDetail('OPEN')
    try {
      expect(wrapper.findComponent({ name: 'TodoStatusLabelSelect' }).exists()).toBe(true)
      expect(wrapper.text()).not.toContain(wrapper.vm.$t('todo.statusChange.cancelledNote'))
    } finally {
      wrapper.unmount()
    }
  })

  it('編集の入口（鉛筆ボタン・優先度/期限/進捗のインライン編集）を出さない', async () => {
    const wrapper = await openDetail('CANCELLED')
    try {
      expect(wrapper.find('button .pi-pencil').exists()).toBe(false)
      for (const key of ['priority', 'startDate', 'dueDate', 'progressRate']) {
        const caption = wrapper.vm.$t(`todo.field.${key}`)
        const label = wrapper.findAll('p').find(p => p.text() === caption)
        if (!label) continue
        label.element.parentElement?.click()
        await flushPromises()
      }
      // どのカードを押しても保存ボタン（インライン編集のチェック）は開かない
      expect(wrapper.find('button .pi-check').exists()).toBe(false)
      expect(api.updatePersonalTodo).not.toHaveBeenCalled()
    } finally {
      wrapper.unmount()
    }
  })

  it('境界: 未完了の ToDo は編集の入口（鉛筆ボタン）を従来どおり出す', async () => {
    const wrapper = await openDetail('OPEN')
    try {
      expect(wrapper.find('button .pi-pencil').exists()).toBe(true)
    } finally {
      wrapper.unmount()
    }
  })

  it('ステータスバッジは fallbackBucket=CANCELLED を「取り消し済み」と表示する', async () => {
    const wrapper = await mountSuspended(TodoStatusLabelBadge, {
      props: { label: null, fallbackBucket: 'CANCELLED' },
    })
    expect(wrapper.text()).toBe(wrapper.vm.$t('todo.statusLabel.cancelled'))
  })

  it('TODO_090（取り消し済みシフトToDoの状態変更・復元）は利用中の言語の文言を優先する', () => {
    const t = (key: string) => `t:${key}`
    const te = (key: string) => key === 'error.TODO_090'
    expect(resolveApiErrorMessage({ t, te }, 'TODO_090', 'BE の日本語メッセージ')).toBe('t:error.TODO_090')
  })
})
