import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import TeamProjectDetail from '~/pages/teams/[slug]/projects/[projectId].vue'
import OrgProjectDetail from '~/pages/organizations/[slug]/projects/[projectId].vue'
import MyProjectDetail from '~/pages/my/projects/[projectId].vue'

/**
 * CMP-261230-1946: マイルストーンの完了チェック。
 * 素早く2度押しても1度しか送らず、成功でも失敗でも読み直して、表示をサーバーの状態に合わせる。
 * 一覧とチェックボックスは実物を使う（チェックボックスは押した時点で自分の見た目を変えるため）。
 */
const api = {
  getProject: vi.fn(),
  listMilestones: vi.fn(),
  getProjectTodos: vi.fn(),
  getGatesSummary: vi.fn(),
  completeMilestone: vi.fn(),
  getOrgProject: vi.fn(),
  listOrgMilestones: vi.fn(),
  getOrgProjectTodos: vi.fn(),
  completeOrgMilestone: vi.fn(),
}
const notification = { success: vi.fn(), error: vi.fn(), warn: vi.fn(), showSuccess: vi.fn(), showError: vi.fn() }

mockNuxtImport('useProjectApi', () => () => api)
mockNuxtImport('useRoleAccess', () => () => ({ isAdmin: ref(true), isAdminOrDeputy: ref(true), loadPermissions: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'scope-1', projectId: '7' }, query: {} }))
mockNuxtImport('useNotification', () => () => notification)

const project = {
  id: 7,
  meta: { status: 'ACTIVE', visibility: 'MEMBERS_ONLY' },
  content: { title: '夏の企画', description: null, emoji: null, color: null },
  schedule: { dueDate: null, daysRemaining: null },
  progress: { progressRate: 0, totalTodos: 0, completedTodos: 0 },
  milestones: [],
  unassignedTodos: { total: 0, completed: 0 },
  audit: { createdBy: { id: 1, displayName: '自分' } },
}
const milestone = (completed: boolean) => ({
  id: 70, projectId: 7, title: '下見', dueDate: null, sortOrder: 0, completed, completedAt: null, progressRate: 0, locked: false, lockedTodoCount: 0,
})
const stubs = {
  ProjectMilestoneDialog: true,
  ProjectEditDialog: true,
  ForceUnlockDialog: true,
  GateProgressGauge: true,
  InitializeGateButton: true,
  CompletionModeToggle: true,
  ProjectRelatedTodos: true,
  PageHeader: true,
  PageLoading: true,
  SectionCard: { template: '<div><slot /></div>' },
  ProgressBar: true,
}

describe.each([
  { name: 'チーム', page: TeamProjectDetail, complete: api.completeMilestone, list: api.listMilestones, scope: 'scope-1' },
  { name: '組織', page: OrgProjectDetail, complete: api.completeOrgMilestone, list: api.listOrgMilestones, scope: 'scope-1' },
  { name: '個人', page: MyProjectDetail, complete: api.completeMilestone, list: api.listMilestones, scope: null },
])('$name のマイルストーンの完了', ({ page, complete, list, scope }) => {
  beforeEach(() => {
    vi.clearAllMocks()
    api.getProject.mockResolvedValue({ data: project })
    api.getOrgProject.mockResolvedValue({ data: project })
    api.getProjectTodos.mockResolvedValue({ data: [] })
    api.getOrgProjectTodos.mockResolvedValue({ data: [] })
    api.getGatesSummary.mockResolvedValue({ data: null })
    list.mockReset().mockResolvedValue({ data: [milestone(false)] })
    useAuthStore().user = { id: 1, email: 'a@example.com', fullName: '自分', profileImageUrl: null }
  })

  async function mountPage() {
    // 文書に付いていないチェックボックスは click() しても change を出さない
    const w = await mountSuspended(page, { global: { stubs }, attachTo: document.body })
    await flushPromises()
    return { w, check: () => w.find<HTMLInputElement>('input[type="checkbox"]').element }
  }

  it('続けて2度押しても1度だけ送り、送信中は押せず、読み直した状態を出す', async () => {
    let finish = () => {}
    complete.mockImplementation(() => new Promise<void>((resolve) => { finish = resolve }))
    const { w, check } = await mountPage()
    check().click()
    check().click()
    await flushPromises()
    expect(complete).toHaveBeenCalledTimes(1)
    expect(complete).toHaveBeenCalledWith(scope, 7, 70)
    expect(check().disabled).toBe(true)
    list.mockResolvedValue({ data: [milestone(true)] })
    finish()
    await flushPromises()
    expect(check().checked).toBe(true)
    expect(notification.error.mock.calls.length + notification.showError.mock.calls.length).toBe(0)
    w.unmount()
  })

  it('失敗したら伝えて読み直し、チェックをサーバーの状態に戻す。続けてもう一度押せる', async () => {
    complete.mockRejectedValue(new Error('409'))
    const { w, check } = await mountPage()
    check().click()
    await flushPromises()
    expect(notification.error.mock.calls.length + notification.showError.mock.calls.length).toBe(1)
    expect(check().checked).toBe(false)
    expect(check().disabled).toBe(false)
    check().click()
    await flushPromises()
    expect(complete).toHaveBeenCalledTimes(2)
    w.unmount()
  })
})
