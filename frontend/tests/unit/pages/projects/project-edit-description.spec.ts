import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import TeamProjectDetail from '~/pages/teams/[slug]/projects/[projectId].vue'
import OrgProjectDetail from '~/pages/organizations/[slug]/projects/[projectId].vue'
import MyProjectDetail from '~/pages/my/projects/[projectId].vue'
import type { ProjectDetailResponse } from '~/types/project'

/**
 * CMP-261231-1514: プロジェクトの編集で説明が消える不具合。
 * BE の PUT は title/description/emoji/color/dueDate を全て置き換えるので、編集欄に今の値が入っていないと空で上書きされる。
 * 本物の ProjectEditDialog を通し、画面が PUT に載せる値そのものを見る。
 */

const api = {
  getProject: vi.fn(),
  listMilestones: vi.fn(),
  getProjectTodos: vi.fn(),
  getGatesSummary: vi.fn(),
  updateProject: vi.fn(),
  getOrgProject: vi.fn(),
  listOrgMilestones: vi.fn(),
  getOrgProjectTodos: vi.fn(),
  updateOrgProject: vi.fn(),
}
const notifyError = vi.fn()

mockNuxtImport('useProjectApi', () => () => api)
mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(true),
  isAdminOrDeputy: ref(true),
  loadPermissions: vi.fn(),
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'scope-1', projectId: '7' }, query: {} }))
mockNuxtImport('useNotification', () => () => ({
  success: vi.fn(),
  error: notifyError,
  warn: vi.fn(),
  showError: notifyError,
  showSuccess: vi.fn(),
}))

const DESCRIPTION = '1行目 <b>太字</b> & "引用"\n2行目'

/** 実際の BE が返すネスト形の詳細。 */
const detail: ProjectDetailResponse = {
  id: 7,
  meta: { status: 'COMPLETED', visibility: 'PUBLIC' },
  content: { title: '春の大会', description: DESCRIPTION, emoji: '🏆', color: '#EF4444' },
  schedule: { dueDate: '2027-03-31', daysRemaining: 88 },
  progress: { progressRate: 0, totalTodos: 0, completedTodos: 0 },
  milestones: [],
  unassignedTodos: { total: 0, completed: 0 },
  audit: { createdBy: { id: 1, displayName: '自分' } },
}

const stubs = {
  // 画面の外（body 直下）へ描かれるため、開閉だけを写す
  Dialog: {
    props: ['visible'],
    template: '<div v-if="visible" data-testid="dialog"><slot /><slot name="footer" /></div>',
  },
  ProjectMilestoneDialog: true,
  ProjectMilestoneList: true,
  ProjectRelatedTodos: true,
  ForceUnlockDialog: true,
  GateProgressGauge: true,
  InitializeGateButton: true,
  PageHeader: true,
  PageLoading: true,
  SectionCard: { template: '<div><slot /></div>' },
  ProgressBar: true,
}

const PAGES = [
  { name: 'チーム', component: TeamProjectDetail, get: api.getProject, update: api.updateProject, scope: 'scope-1' },
  { name: '組織', component: OrgProjectDetail, get: api.getOrgProject, update: api.updateOrgProject, scope: 'scope-1' },
  { name: '個人', component: MyProjectDetail, get: api.getProject, update: api.updateProject, scope: null },
]

beforeEach(async () => {
  vi.clearAllMocks()
  api.getProject.mockResolvedValue({ data: detail })
  api.getOrgProject.mockResolvedValue({ data: detail })
  api.listMilestones.mockResolvedValue({ data: [] })
  api.listOrgMilestones.mockResolvedValue({ data: [] })
  api.getProjectTodos.mockResolvedValue({ data: [] })
  api.getOrgProjectTodos.mockResolvedValue({ data: [] })
  api.getGatesSummary.mockResolvedValue({ data: null })
  api.updateProject.mockResolvedValue({})
  api.updateOrgProject.mockResolvedValue({})
  await useNuxtApp().$i18n.setLocale('ja')
  useAuthStore().user = { id: 1, email: 'a@example.com', fullName: '自分', profileImageUrl: null }
})

describe.each(PAGES)('$name のプロジェクト編集', ({ component, get, update, scope }) => {
  /** 画面を開き、編集欄の操作を返す。 */
  async function openScreen() {
    const page = await mountSuspended(component, { global: { stubs } })
    await flushPromises()
    const press = async (label: string) => {
      const button = page.findAll('button').find((b) => b.text() === label)
      if (!button) throw new Error(`ボタン「${label}」が無い`)
      await button.trigger('click')
      await flushPromises()
    }
    const dialog = () => page.find('[data-testid="dialog"]')
    const title = () => dialog().find<HTMLInputElement>('input:not([type="date"]):not([type="color"])')
    const description = () => dialog().find<HTMLTextAreaElement>('textarea')
    return { press, dialog, title, description }
  }

  it('開くと説明欄に今の説明が入っている', async () => {
    const screen = await openScreen()
    await screen.press('編集')
    expect(screen.title().element.value).toBe('春の大会')
    expect(screen.description().element.value).toBe(DESCRIPTION)
  })

  it('題名だけ直して更新すると、ほかの項目は元の値のまま送り、公開範囲と状態は送らない', async () => {
    const screen = await openScreen()
    await screen.press('編集')
    await screen.title().setValue('夏の大会')
    await screen.press('更新')
    expect(update).toHaveBeenCalledTimes(1)
    expect(update).toHaveBeenCalledWith(scope, 7, expect.anything())
    expect({ ...update.mock.calls[0]![2] }).toStrictEqual({
      title: '夏の大会',
      description: DESCRIPTION,
      emoji: '🏆',
      color: '#EF4444',
      dueDate: '2027-03-31',
    })
    expect(screen.dialog().exists(), '保存できたら閉じる').toBe(false)
  })

  it('説明を空にして更新すると、空で送る', async () => {
    const screen = await openScreen()
    await screen.press('編集')
    await screen.description().setValue('')
    await screen.press('更新')
    expect(update.mock.calls[0]![2]).toMatchObject({ title: '春の大会', description: '' })
  })

  it('書きかけをキャンセルして開き直すと、保存済みの値に戻っている', async () => {
    const screen = await openScreen()
    await screen.press('編集')
    await screen.title().setValue('書きかけ')
    await screen.description().setValue('')
    await screen.press('キャンセル')
    expect(screen.dialog().exists()).toBe(false)
    await screen.press('編集')
    expect(screen.title().element.value).toBe('春の大会')
    expect(screen.description().element.value).toBe(DESCRIPTION)
    expect(update).not.toHaveBeenCalled()
  })

  it('保存に失敗したら伝え、開いたまま入力を残す', async () => {
    update.mockRejectedValue(new Error('500'))
    const screen = await openScreen()
    await screen.press('編集')
    await screen.title().setValue('夏の大会')
    await screen.description().setValue('書き直した説明')
    await screen.press('更新')
    expect(notifyError).toHaveBeenCalledTimes(1)
    expect(screen.title().element.value).toBe('夏の大会')
    expect(screen.description().element.value).toBe('書き直した説明')
  })

  describe('名前だけのプロジェクト', () => {
    beforeEach(() => {
      get.mockResolvedValue({
        data: {
          ...detail,
          content: { title: '名前だけ', description: null, emoji: null, color: null },
          schedule: { dueDate: null, daysRemaining: null },
        },
      })
    })
    const sent = () => JSON.parse(JSON.stringify(update.mock.calls[0]![2])) as unknown

    it('題名だけ直して更新すると、未設定の項目は送らない', async () => {
      const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
      try {
        const screen = await openScreen()
        await screen.press('編集')
        await screen.title().setValue('新しい名前')
        await screen.press('更新')
        expect(sent()).toStrictEqual({ title: '新しい名前' })
        expect(warn.mock.calls.filter(([message]) => String(message).includes('[Vue warn]')), 'Vue の警告').toEqual([])
      } finally {
        warn.mockRestore()
      }
    })

    it('説明を書いて消してから更新すると、空にした説明を送る', async () => {
      const screen = await openScreen()
      await screen.press('編集')
      await screen.description().setValue('書いてみた')
      await screen.description().setValue('')
      await screen.press('更新')
      expect(sent()).toStrictEqual({ title: '名前だけ', description: '' })
    })
  })

  it('保存は成功し直後の読み直しだけ失敗しても、開き直すと保存した値が出て、再び保存しても巻き戻らない', async () => {
    const screen = await openScreen()
    await screen.press('編集')
    await screen.title().setValue('夏の大会')
    await screen.description().setValue('書き直した説明')
    get.mockRejectedValue(new Error('500'))
    await screen.press('更新')
    expect(screen.dialog().exists(), '保存はできたので閉じる').toBe(false)
    expect(notifyError, '読み直しの失敗は伝える').toHaveBeenCalledTimes(1)
    await screen.press('編集')
    expect(screen.title().element.value).toBe('夏の大会')
    expect(screen.description().element.value).toBe('書き直した説明')
    await screen.press('更新')
    expect({ ...update.mock.calls[1]![2] }).toStrictEqual({ ...update.mock.calls[0]![2] })
  })
})
