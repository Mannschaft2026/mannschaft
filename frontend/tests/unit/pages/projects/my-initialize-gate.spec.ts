import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import MyProjectDetail from '~/pages/my/projects/[projectId].vue'

/**
 * CMP-261230-1946: 個人のプロジェクトのゲート初期化。
 * 同時に送ると同じ節目の更新がぶつかって 409 になるため、sortOrder の昇順で1件ずつ、前の応答を待って送る。
 */
const projectApi = {
  getProject: vi.fn(),
  listMilestones: vi.fn(),
  getProjectTodos: vi.fn(),
  getGatesSummary: vi.fn(),
  initializeGate: vi.fn(),
}
const notification = { success: vi.fn(), error: vi.fn(), warn: vi.fn(), showSuccess: vi.fn(), showError: vi.fn() }

mockNuxtImport('useProjectApi', () => () => projectApi)
mockNuxtImport('useRoute', () => () => ({ params: { projectId: '7' }, query: {} }))
mockNuxtImport('useNotification', () => () => notification)

const OWNER_ID = 1
const project = {
  id: 7,
  meta: { status: 'ACTIVE', visibility: 'PRIVATE' },
  content: { title: '夏の企画', description: null, emoji: null, color: null },
  schedule: { dueDate: null, daysRemaining: null },
  progress: { progressRate: 0, totalTodos: 0, completedTodos: 0 },
  milestones: [],
  unassignedTodos: { total: 0, completed: 0 },
  audit: { createdBy: { id: OWNER_ID, displayName: '自分' } },
}
const milestone = (id: number, sortOrder: number) => ({
  id, projectId: 7, title: `節目${id}`, dueDate: null, sortOrder, completed: false, completedAt: null,
})

const stubs = {
  ProjectMilestoneList: true,
  ProjectMilestoneDialog: true,
  ProjectEditDialog: true,
  ForceUnlockDialog: true,
  GateProgressGauge: true,
  InitializeGateButton: {
    props: { loading: Boolean },
    emits: ['confirm'],
    template: '<button data-testid="initialize-gate" :data-loading="String(loading)" @click="$emit(\'confirm\')" />',
  },
  PageHeader: true,
  PageLoading: true,
  SectionCard: { template: '<div><slot /></div>' },
  ProgressBar: true,
}

/** 応答を好きな時に返せる initializeGate。 */
function holdRequests() {
  const pending: { resolve: () => void; reject: (reason: Error) => void }[] = []
  projectApi.initializeGate.mockImplementation(() => new Promise<void>((resolve, reject) => pending.push({ resolve, reject })))
  return pending
}
const sentIds = () => projectApi.initializeGate.mock.calls.map(([, , milestoneId]) => milestoneId)

/** 読み直しでボタンは作り直されるので、見るたびに引き直す。 */
async function confirmInitialize() {
  const page = await mountSuspended(MyProjectDetail, { global: { stubs } })
  await flushPromises()
  const button = () => page.find('[data-testid="initialize-gate"]')
  await button().trigger('click')
  await flushPromises()
  return button
}

beforeEach(() => {
  vi.clearAllMocks()
  projectApi.getProject.mockResolvedValue({ data: project })
  projectApi.listMilestones.mockResolvedValue({ data: [milestone(73, 2), milestone(71, 0), milestone(72, 1)] })
  projectApi.getProjectTodos.mockResolvedValue({ data: [] })
  projectApi.getGatesSummary.mockResolvedValue({ data: null })
  useAuthStore().user = { id: OWNER_ID, email: 'a@example.com', fullName: '自分', profileImageUrl: null }
})

describe('個人のプロジェクトのゲート初期化', () => {
  it('sortOrder の昇順で、前の応答を待ってから1件ずつ送る', async () => {
    const pending = holdRequests()
    const button = await confirmInitialize()
    expect(sentIds()).toEqual([71])
    expect(button().attributes('data-loading'), '送っている間は押せない').toBe('true')
    pending[0]!.resolve()
    await flushPromises()
    expect(sentIds()).toEqual([71, 72])
    pending[1]!.resolve()
    await flushPromises()
    expect(sentIds()).toEqual([71, 72, 73])
    expect(notification.showSuccess).not.toHaveBeenCalled()
    pending[2]!.resolve()
    await flushPromises()
    expect(notification.showSuccess).toHaveBeenCalledTimes(1)
    expect(notification.showError).not.toHaveBeenCalled()
    expect(projectApi.getProject, '結果を読み直す').toHaveBeenCalledTimes(2)
  })

  it('途中で失敗したら続きを送らず、失敗を伝える', async () => {
    const pending = holdRequests()
    const button = await confirmInitialize()
    pending[0]!.resolve()
    await flushPromises()
    pending[1]!.reject(new Error('409'))
    await flushPromises()
    expect(sentIds()).toEqual([71, 72])
    expect(notification.showError).toHaveBeenCalledTimes(1)
    expect(notification.showSuccess).not.toHaveBeenCalled()
    expect(button().attributes('data-loading')).toBe('false')
    expect(projectApi.getProject, '1件目で変わったロックを画面に映す').toHaveBeenCalledTimes(2)
  })

  it('確認を続けて2度押しても、送るのは1系列だけ', async () => {
    const pending = holdRequests()
    const button = await confirmInitialize()
    await button().trigger('click')
    await flushPromises()
    expect(sentIds()).toEqual([71])
    for (let i = 0; i < 3; i++) {
      pending[i]!.resolve()
      await flushPromises()
    }
    expect(sentIds()).toEqual([71, 72, 73])
    expect(notification.showSuccess).toHaveBeenCalledTimes(1)
  })
})
