import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import TeamProjectDetail from '~/pages/teams/[slug]/projects/[projectId].vue'
import OrgProjectDetail from '~/pages/organizations/[slug]/projects/[projectId].vue'
import MyProjectDetail from '~/pages/my/projects/[projectId].vue'

/**
 * CMP-261230-1946: プロジェクト詳細がマイルストーン一覧へ渡す canEdit と、ゲートの操作の入口。
 * チーム・組織は管理者・副管理者だけ、個人は持ち主だけ true。ゲートの初期化は管理者・副管理者、強制解除は管理者だけ。
 * useRoleAccess は実物を使い、権限 API の応答（roleName）から確かめる。
 */
const projectApi = {
  getProject: vi.fn(),
  listMilestones: vi.fn(),
  getProjectTodos: vi.fn(),
  getGatesSummary: vi.fn(),
  getOrgProject: vi.fn(),
  listOrgMilestones: vi.fn(),
  getOrgProjectTodos: vi.fn(),
}
const api = vi.fn()

mockNuxtImport('useProjectApi', () => () => projectApi)
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'scope-1', projectId: '7' }, query: {} }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))

const OWNER_ID = 1
const project = {
  id: 7,
  meta: { status: 'ACTIVE', visibility: 'TEAM' },
  content: { title: '夏の企画', description: null, emoji: null, color: null },
  schedule: { dueDate: null, daysRemaining: null },
  progress: { progressRate: 0, totalTodos: 0, completedTodos: 0 },
  milestones: [],
  unassignedTodos: { total: 0, completed: 0 },
  audit: { createdBy: { id: OWNER_ID, displayName: '作成者' } },
}

const milestone = {
  id: 70, projectId: 7, title: '下見', dueDate: null, sortOrder: 0, completed: false, completedAt: null,
}

const stubs = {
  ProjectMilestoneList: {
    props: { canEdit: Boolean, canForceUnlock: Boolean },
    template: '<div data-testid="milestones" :data-can-edit="String(canEdit)" :data-can-force-unlock="String(canForceUnlock)" />',
  },
  ProjectMilestoneDialog: true,
  ProjectEditDialog: true,
  ForceUnlockDialog: true,
  GateProgressGauge: true,
  InitializeGateButton: { template: '<button data-testid="initialize-gate" />' },
  PageHeader: true,
  PageLoading: true,
  SectionCard: { template: '<div><slot /></div>' },
  ProgressBar: true,
}

function login(id: number) {
  useAuthStore().user = { id, email: 'a@example.com', fullName: '自分', profileImageUrl: null }
}

async function mountPage(page: typeof TeamProjectDetail | typeof OrgProjectDetail | typeof MyProjectDetail) {
  const w = await mountSuspended(page, { global: { stubs } })
  await flushPromises()
  return w
}

async function canEditOf(page: Parameters<typeof mountPage>[0]) {
  return (await mountPage(page)).find('[data-testid="milestones"]').attributes('data-can-edit')
}

beforeEach(() => {
  vi.clearAllMocks()
  projectApi.getProject.mockResolvedValue({ data: project })
  projectApi.getOrgProject.mockResolvedValue({ data: project })
  for (const list of ['listMilestones', 'listOrgMilestones', 'getProjectTodos', 'getOrgProjectTodos'] as const) {
    projectApi[list].mockResolvedValue({ data: [] })
  }
  projectApi.getGatesSummary.mockResolvedValue({ data: null })
  login(OWNER_ID)
})

describe.each([
  { name: 'チーム', page: TeamProjectDetail, path: '/api/v1/teams/scope-1/me/permissions' },
  { name: '組織', page: OrgProjectDetail, path: '/api/v1/organizations/scope-1/me/permissions' },
])('$name のプロジェクト詳細', ({ page, path }) => {
  // MEMBER は作成者本人でも見るだけ（ログイン中の利用者は createdBy と同じ）
  it.each([
    ['ADMIN', 'true'],
    ['DEPUTY_ADMIN', 'true'],
    ['MEMBER', 'false'],
    ['SUPPORTER', 'false'],
  ])('%s には canEdit=%s を渡す', async (roleName, expected) => {
    api.mockResolvedValue({ data: { roleName, permissions: [] } })
    expect(await canEditOf(page)).toBe(expected)
    expect(api).toHaveBeenCalledWith(path)
  })
})

describe('チームのゲートの操作', () => {
  it.each([
    ['ADMIN', true, 'true'],
    ['DEPUTY_ADMIN', true, 'false'],
    ['MEMBER', false, 'false'],
    ['SUPPORTER', false, 'false'],
  ])('%s: 初期化の入口=%s、強制解除=%s', async (roleName, canInitialize, canForceUnlock) => {
    api.mockResolvedValue({ data: { roleName, permissions: [] } })
    projectApi.listMilestones.mockResolvedValue({ data: [milestone] })
    const w = await mountPage(TeamProjectDetail)
    expect(w.find('[data-testid="initialize-gate"]').exists()).toBe(canInitialize)
    expect(w.find('[data-testid="milestones"]').attributes('data-can-force-unlock')).toBe(canForceUnlock)
  })
})

describe('マイページのプロジェクト詳細', () => {
  it.each([
    ['持ち主', OWNER_ID, 'true'],
    ['他人', 2, 'false'],
  ])('%s には canEdit を正しく渡す', async (_who, userId, expected) => {
    login(userId)
    expect(await canEditOf(MyProjectDetail)).toBe(expected)
  })
})
