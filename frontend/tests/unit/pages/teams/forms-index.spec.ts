import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, ref } from 'vue'
import TeamFormsIndexPage from '~/pages/teams/[slug]/forms/index.vue'

/**
 * チームのフォーム回答画面（組織版と対）。
 * slug は数値 ID へ解決してから API に渡すこと（CMP-261226-0551）、取得失敗は空表示と区別すること
 * （CMP-260922-2045）、カードからは自分の下書き・差戻しの続きを開くことを確かめる。
 */
const api = vi.hoisted(() => ({
  listTemplates: vi.fn(), listMySubmissions: vi.fn(), getTemplate: vi.fn(), getSubmission: vi.fn(), createSubmission: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
const state = vi.hoisted(() => ({ canManage: false, getTeam: vi.fn(), loadPermissions: vi.fn() }))

mockNuxtImport('useFormApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useTeamApi', () => () => ({ getTeam: state.getTeam }))
mockNuxtImport('useTeamAccessGate', () => () => ({ team: ref(null), state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: state.loadPermissions,
  canManageScope: computed(() => state.canManage),
  roleName: ref('MEMBER'),
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' }, query: {}, path: '/' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: () => true }))

const tpl = { id: 3, content: { name: '入会届', description: null, icon: null, color: null }, stats: { submissionCount: 0, targetCount: 0 }, timeline: { deadline: null } }
const page = (data: unknown[]) => ({ data, meta: { total: data.length, page: 0, size: 20, totalPages: 1 } })
const stubs = { Dialog: { props: ['visible'], template: '<section v-if="visible" role="dialog"><slot /><slot name="footer" /></section>' } }

let wrappers: { unmount: () => void }[] = []
async function render() {
  const wrapper = await mountSuspended(TeamFormsIndexPage, { global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(notify), state.getTeam, state.loadPermissions]) fn.mockReset()
  state.canManage = false
  state.getTeam.mockResolvedValue({ data: { id: 'team-1', numericId: 42 } })
  state.loadPermissions.mockResolvedValue({ ok: true })
  api.listTemplates.mockResolvedValue(page([tpl]))
  api.listMySubmissions.mockResolvedValue(page([]))
  api.getTemplate.mockResolvedValue({ data: { ...tpl, editPolicy: { allowEditAfterSubmit: false }, fields: [{ id: 1, fieldKey: 'text', fieldLabel: 'L', fieldType: 'TEXT', isRequired: false, optionsJson: null, placeholder: null }] } })
})
afterEach(() => { for (const w of wrappers) w.unmount(); wrappers = [] })

describe('pages/teams/[slug]/forms/index.vue', () => {
  it('slug でなく数値 ID で一覧を取る', async () => {
    await render()
    expect(api.listTemplates).toHaveBeenCalledWith('team', 42, { status: 'PUBLISHED', size: 100 })
    expect(api.listMySubmissions).toHaveBeenCalledWith('team', 42, { page: 0, size: 20 })
  })

  it('番号の解決に失敗したらエラーと再試行を出し、フォームの API は呼ばない', async () => {
    state.getTeam.mockRejectedValueOnce(new Error('x'))
    const w = await render()
    expect(w.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(api.listTemplates).not.toHaveBeenCalled()
    await w.find('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(api.listTemplates).toHaveBeenCalledWith('team', 42, expect.anything())
  })

  it('一般メンバーには管理への導線を出さない', async () => {
    const w = await render()
    expect(w.find('a[href="/teams/team-1/forms/templates"]').exists()).toBe(false)
    expect(w.text()).not.toContain('forms.manage_templates')
  })

  it('管理者には slug の管理リンクを出す', async () => {
    state.canManage = true
    const w = await render()
    expect(w.find('a[href="/teams/team-1/forms/templates"]').exists()).toBe(true)
  })

  it('取得失敗はエラー状態を出し、再試行できる', async () => {
    api.listTemplates.mockRejectedValueOnce(new Error('x'))
    const w = await render()
    expect(w.find('[data-testid="forms-list-error-state"]').exists()).toBe(true)
    await w.find('[data-testid="forms-list-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="forms-list-error-state"]').exists()).toBe(false)
  })

  it.each([404, 403])('%i の失敗でも再試行できる', async (statusCode) => {
    api.listTemplates.mockRejectedValueOnce({ statusCode })
    const w = await render()
    await w.find('[data-testid="forms-list-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="forms-list-error-state"]').exists()).toBe(false)
  })

  it('0件はエラー状態を出さない', async () => {
    api.listTemplates.mockResolvedValue(page([]))
    const w = await render()
    expect(w.find('[data-testid="forms-list-error-state"]').exists()).toBe(false)
  })

  it('カードを初めて押した時点で項目が表示される', async () => {
    const w = await render()
    await w.find('[data-testid="form-card-3"]').trigger('click')
    await flushPromises()
    expect(api.listMySubmissions).toHaveBeenLastCalledWith('team', 42, { templateId: 3, status: ['DRAFT', 'RETURNED'], size: 1 })
    expect(w.find('[data-testid="form-field-text"]').exists()).toBe(true)
    expect(api.getSubmission).not.toHaveBeenCalled()
  })

  it('下書き・差戻しがあれば続きを開く', async () => {
    api.listMySubmissions.mockImplementation(async (_t, _s, params: { templateId?: number }) => page(params.templateId ? [{ id: 9 }] : []))
    api.getSubmission.mockResolvedValue({ data: { id: 9, status: 'DRAFT', values: [] } })
    const w = await render()
    await w.find('[data-testid="form-card-3"]').trigger('click')
    await flushPromises()
    expect(api.getSubmission).toHaveBeenCalledWith('team', 42, 9)
    expect(notify.info).toHaveBeenCalledWith('forms.answer.draft_resumed')
  })

  it('下書きの検索に失敗したら新規へ進まない', async () => {
    api.listMySubmissions.mockImplementation(async (_t, _s, params: { templateId?: number }) => {
      if (params.templateId) throw new Error('x')
      return page([])
    })
    const w = await render()
    await w.find('[data-testid="form-card-3"]').trigger('click')
    await flushPromises()
    expect(notify.error).toHaveBeenCalledWith('forms.answer.draft_search_failed')
    expect(api.getTemplate).not.toHaveBeenCalled()
    expect(w.find('[role="dialog"]').exists()).toBe(false)
  })

  describe('提出回数の上限があるフォーム', () => {
    const COUNT_QUERY = { templateId: 3, status: ['SUBMITTED', 'APPROVED', 'REJECTED'], size: 1 }
    /** max 回まで。自分の提出済みが submitted 件、続き（下書き・差戻し）が drafts。 */
    async function press(max: number, submitted: number, drafts: unknown[] = []) {
      api.listTemplates.mockResolvedValue(page([{ ...tpl, editPolicy: { maxSubmissionsPerUser: max } }]))
      api.listMySubmissions.mockImplementation(async (_t, _s, params: { templateId?: number, status?: string[] }) => {
        if (!params.templateId) return page([])
        if (params.status?.includes('DRAFT')) return page(drafts)
        return { data: [], meta: { total: submitted, page: 0, size: 1, totalPages: submitted } }
      })
      api.getSubmission.mockResolvedValue({ data: { id: 9, status: 'DRAFT', values: [] } })
      const w = await render()
      await w.find('[data-testid="form-card-3"]').trigger('click')
      await flushPromises()
      return w
    }
    const opened = (w: Awaited<ReturnType<typeof render>>) => w.find('[role="dialog"]').exists()

    it.each([[1, 1], [2, 2], [2, 3]])('上限%iで提出済み%i件なら、ダイアログを開かず案内する', async (max, submitted) => {
      const w = await press(max, submitted)
      expect(api.listMySubmissions).toHaveBeenLastCalledWith('team', 42, COUNT_QUERY)
      expect(opened(w)).toBe(false)
      expect(api.getTemplate).not.toHaveBeenCalled()
      expect(notify.warn).toHaveBeenCalledWith('forms.answer.submission_limit_reached')
    })

    it('上限2で提出済みが1件なら開く', async () => {
      const w = await press(2, 1)
      expect(api.listMySubmissions).toHaveBeenLastCalledWith('team', 42, COUNT_QUERY)
      expect(opened(w)).toBe(true)
      expect(notify.warn).not.toHaveBeenCalled()
    })

    it('上限0（無制限）は件数を問い合わせずに開く', async () => {
      const w = await press(0, 5)
      expect(api.listMySubmissions).not.toHaveBeenCalledWith('team', 42, COUNT_QUERY)
      expect(opened(w)).toBe(true)
    })

    it('続きの下書き・差戻しがあれば、上限に達していても開く', async () => {
      const w = await press(1, 1, [{ id: 9 }])
      expect(api.getSubmission).toHaveBeenCalledWith('team', 42, 9)
      expect(opened(w)).toBe(true)
      expect(notify.warn).not.toHaveBeenCalled()
    })

    it('件数の問い合わせに失敗したら開かず、確認の失敗を案内する', async () => {
      api.listTemplates.mockResolvedValue(page([{ ...tpl, editPolicy: { maxSubmissionsPerUser: 1 } }]))
      api.listMySubmissions.mockImplementation(async (_t, _s, params: { status?: string[] }) => {
        if (params.status?.includes('SUBMITTED')) throw new Error('x')
        return page([])
      })
      const w = await render()
      await w.find('[data-testid="form-card-3"]').trigger('click')
      await flushPromises()
      expect(opened(w)).toBe(false)
      expect(notify.error).toHaveBeenCalledWith('forms.answer.draft_search_failed')
    })
  })

  const saveDraft = async (w: Awaited<ReturnType<typeof render>>) => {
    await w.find('[data-testid="form-card-3"]').trigger('click')
    await flushPromises()
    await w.find('[data-testid="form-submission-save-draft"]').trigger('click')
    await flushPromises()
  }

  it('保存のあと、一覧を読み込み中に戻さずカードの提出数を取り直す', async () => {
    api.createSubmission.mockResolvedValue({ data: { id: 9 } })
    const w = await render()
    let resolve!: (value: unknown) => void
    api.listTemplates.mockReturnValue(new Promise(r => { resolve = r }))
    await saveDraft(w)
    expect(api.listTemplates).toHaveBeenCalledTimes(2)
    expect(w.find('[data-testid="form-card-3"]').text()).toContain('Submissions: 0')
    resolve(page([{ ...tpl, content: { ...tpl.content, name: '改名後' } }]))
    await flushPromises()
    expect(w.find('[data-testid="form-card-3"]').text()).toContain('改名後')
  })

  it('取り直しに失敗しても表示中のカードは残し、通知する', async () => {
    api.createSubmission.mockResolvedValue({ data: { id: 9 } })
    const w = await render()
    api.listTemplates.mockRejectedValueOnce(new Error('x'))
    await saveDraft(w)
    expect(w.find('[data-testid="form-card-3"]').exists()).toBe(true)
    expect(w.find('[data-testid="forms-list-error-state"]').exists()).toBe(false)
    expect(notify.error).toHaveBeenCalledWith('forms.load_template_failed')
  })

  it('提出一覧の「開く」で回答を開く', async () => {
    api.listMySubmissions.mockResolvedValue(page([{ id: 9, status: 'DRAFT', meta: { templateId: 3, templateName: '入会届', submissionCountForUser: 0 }, audit: { createdAt: '2026-01-01T00:00:00', updatedAt: '2026-01-01T00:00:00' }, values: [] }]))
    api.getSubmission.mockResolvedValue({ data: { id: 9, status: 'DRAFT', values: [] } })
    const w = await render()
    await w.find('[data-testid="submission-open"]').trigger('click')
    await flushPromises()
    expect(api.getTemplate).toHaveBeenCalledWith('team', 42, 3)
    expect(api.getSubmission).toHaveBeenCalledWith('team', 42, 9)
  })
})
