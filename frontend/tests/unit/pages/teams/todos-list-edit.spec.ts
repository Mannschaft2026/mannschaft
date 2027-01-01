import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import TeamTodos from '~/pages/teams/[slug]/todos/index.vue'
import OrgTodos from '~/pages/organizations/[slug]/todos/index.vue'

/** CMP-261230-1248: 一覧の「編集」も、詳細と同じく管理者・副管理者・作成者・担当者の行にだけ出す（設計 §2.1）。 */
const ME = 7
const OTHER = 8
const api = vi.hoisted(() => ({ listTodos: vi.fn(), getTodo: vi.fn(), updateTodo: vi.fn() }))
const role = vi.hoisted(() => ({ adminOrDeputy: false }))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 's1' }, query: {}, path: '/' }))
mockNuxtImport('useTodoApi', () => () => api)
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 7 } }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn(), close: vi.fn() }))
mockNuxtImport('useUndoToast', () => () => ({ showUndoToast: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(false), isAdminOrDeputy: ref(role.adminOrDeputy), isMember: ref(true), loadPermissions: vi.fn(),
}))

const row = (id: number, createdBy: number, assignees: number[] = []) => ({
  id,
  scope: { projectId: 30, milestoneId: 40 },
  content: { title: `TODO ${id}`, startDate: '2026-12-01' },
  schedule: { dueDate: '2026-12-05', dueTime: '10:00' },
  priority: 'LOW',
  audit: { createdBy: { id: createdBy, displayName: 'x' } },
  assignees: assignees.map(userId => ({ userId, displayName: 'x', avatarUrl: null })),
})
const CREATED = row(1, ME)
const ASSIGNED = row(2, OTHER, [OTHER, ME])
const UNRELATED = row(3, OTHER, [OTHER])

describe.each([['team', TeamTodos], ['organization', OrgTodos]] as const)('TODO 一覧の編集（%s）', (scopeType, page) => {
  async function render(rows: ReturnType<typeof row>[]) {
    api.listTodos.mockResolvedValue({ data: rows, meta: { total: rows.length } })
    const wrapper = await mountSuspended(page, {
      global: {
        stubs: {
          Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /><slot name="footer" /></div>' },
          TodoStatusLabelBadge: true, TodoPriorityBadge: true,
        },
      },
    })
    await vi.waitFor(() => expect(wrapper.find('[data-testid^="team-todo-row-"]').exists()).toBe(true))
    await flushPromises()
    return wrapper
  }
  const editable = (w: Awaited<ReturnType<typeof render>>) =>
    w.findAll('[data-testid^="team-todo-edit-"]').map(b => b.attributes('data-testid')!.replace('team-todo-edit-', ''))

  beforeEach(() => {
    role.adminOrDeputy = false
    for (const f of Object.values(api)) f.mockReset()
  })

  it('一般メンバーには、自分が作成者か担当者の行にだけ編集を出す。削除は増やさない', async () => {
    const w = await render([CREATED, ASSIGNED, UNRELATED])
    expect(editable(w)).toEqual(['1', '2'])
    expect(w.findAll('[data-testid^="team-todo-delete-"]')).toHaveLength(0)
    w.unmount()
  })

  it('直せる行が無ければ、操作の列ごと出さない', async () => {
    const w = await render([UNRELATED])
    expect(editable(w)).toEqual([])
    expect(w.findAll('thead th')).toHaveLength(5)
    w.unmount()
  })

  it('管理者・副管理者には全部の行に出す', async () => {
    role.adminOrDeputy = true
    const w = await render([CREATED, ASSIGNED, UNRELATED])
    expect(editable(w)).toEqual(['1', '2', '3'])
    w.unmount()
  })

  it('担当者が一覧から直しても、プロジェクトとマイルストーンの紐付けを送り返す', async () => {
    api.getTodo.mockResolvedValue({ data: ASSIGNED })
    api.updateTodo.mockResolvedValue({})
    const w = await render([ASSIGNED])
    await w.get('[data-testid="team-todo-edit-2"]').trigger('click')
    const submit = '[data-testid="team-todo-form-submit"]'
    await vi.waitFor(() => expect(w.get(submit).attributes('disabled')).toBeUndefined())
    await w.get(submit).trigger('click')
    await flushPromises()
    expect(api.updateTodo).toHaveBeenCalledExactlyOnceWith(scopeType, 's1', 2, expect.objectContaining({
      title: 'TODO 2', projectId: 30, milestoneId: 40, startDate: '2026-12-01', dueTime: '10:00',
    }))
    w.unmount()
  })
})
