import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import type { ProjectDetailResponse } from '~/types/project'
import TeamProjectDetail from '~/pages/teams/[slug]/projects/[projectId].vue'
import OrgProjectDetail from '~/pages/organizations/[slug]/projects/[projectId].vue'

/**
 * CMP-261230-1248: プロジェクトは見られるが TODO は見られない人（サポーター）が、プロジェクト詳細を開ける。
 * 関連タスクの「見られない」「取得失敗」「0件」を区別する。
 */
const api = {
  getProject: vi.fn(),
  listMilestones: vi.fn(),
  getProjectTodos: vi.fn(),
  getGatesSummary: vi.fn(),
  getOrgProject: vi.fn(),
  listOrgMilestones: vi.fn(),
  getOrgProjectTodos: vi.fn(),
}
const captureQuiet = vi.fn()
const showError = vi.fn()

mockNuxtImport('useProjectApi', () => () => api)
mockNuxtImport('useRoleAccess', () => () => ({ isAdmin: ref(false), isAdminOrDeputy: ref(false), loadPermissions: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'scope-1', projectId: '7' }, query: {} }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: showError, warn: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet }))

const project: ProjectDetailResponse = {
  id: 7,
  meta: { status: 'ACTIVE', visibility: 'TEAM' },
  content: { title: '夏の企画', description: null, emoji: null, color: null },
  schedule: { dueDate: null, daysRemaining: null },
  progress: { progressRate: 0, totalTodos: 0, completedTodos: 0 },
  milestones: [],
  unassignedTodos: { total: 0, completed: 0 },
  audit: { createdBy: { id: 1, displayName: '管理者' } },
}
const todo = {
  id: 42, content: { title: '会場を予約する' }, schedule: { dueDate: null }, assignees: [],
  status: { status: 'OPEN', priority: 'MEDIUM', completedAt: null, statusLabel: null }, milestoneLocked: false, position: 0,
}
const stubs = {
  ProjectMilestoneDialog: true, ProjectEditDialog: true, ProjectMilestoneList: true, ForceUnlockDialog: true,
  GateProgressGauge: true, InitializeGateButton: true, PageLoading: true, ProgressBar: true,
  PageHeader: { props: ['title'], template: '<h1 data-testid="title">{{ title }}</h1>' },
  SectionCard: { template: '<div><slot /></div>' },
}
const at = (name: string) => `[data-testid="project-related-todos${name}"]`

beforeEach(() => {
  vi.clearAllMocks()
  api.getProject.mockResolvedValue({ data: project })
  api.getOrgProject.mockResolvedValue({ data: project })
  api.listMilestones.mockResolvedValue({ data: [] })
  api.listOrgMilestones.mockResolvedValue({ data: [] })
  api.getGatesSummary.mockResolvedValue({ data: null })
})

describe.each([
  { name: 'チーム', page: TeamProjectDetail, getTodos: api.getProjectTodos, href: '/teams/scope-1/todos/42' },
  { name: '組織', page: OrgProjectDetail, getTodos: api.getOrgProjectTodos, href: '/organizations/scope-1/todos/42' },
])('$name のプロジェクト詳細の関連タスク', ({ page, getTodos, href }) => {
  async function open() {
    const wrapper = await mountSuspended(page, { global: { stubs } })
    await flushPromises()
    return wrapper
  }

  it('403 でもプロジェクトは表示し、欄だけに所属メンバー限定の案内を出す（再試行・エラー通知なし）', async () => {
    getTodos.mockRejectedValue({ response: { status: 403 } })
    const wrapper = await open()
    expect(wrapper.find('[data-testid="title"]').text()).toBe('夏の企画')
    expect(wrapper.find(at('-denied')).text()).toContain(wrapper.vm.$t('schedule.gantt_denied'))
    expect(wrapper.find(at('')).find('button, a').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(wrapper.vm.$t('project.no_related_tasks'))
    expect(showError).not.toHaveBeenCalled()
    expect(captureQuiet).not.toHaveBeenCalled()
  })

  it('403 以外の失敗は欄内に出し、再試行で TODO だけを取り直す', async () => {
    getTodos.mockRejectedValueOnce({ response: { status: 500 } }).mockResolvedValue({ data: [todo] })
    const wrapper = await open()
    expect(wrapper.find('[data-testid="title"]').text()).toBe('夏の企画')
    expect(wrapper.find(at('-error')).exists()).toBe(true)
    expect(wrapper.text()).not.toContain(wrapper.vm.$t('project.no_related_tasks'))
    expect(captureQuiet).toHaveBeenCalledOnce()

    const projectCalls = api.getProject.mock.calls.length + api.getOrgProject.mock.calls.length
    await wrapper.find(at('-error-retry')).trigger('click')
    await flushPromises()
    expect(wrapper.find(at('-error')).exists()).toBe(false)
    expect(wrapper.find(`a[href="${href}"]`).text()).toBe('会場を予約する')
    expect(api.getProject.mock.calls.length + api.getOrgProject.mock.calls.length).toBe(projectCalls)
  })

  it('0件なら「関連するタスクはありません」を出す', async () => {
    getTodos.mockResolvedValue({ data: [] })
    const wrapper = await open()
    expect(wrapper.text()).toContain(wrapper.vm.$t('project.no_related_tasks'))
    expect(wrapper.find(at('-denied')).exists()).toBe(false)
  })
})
