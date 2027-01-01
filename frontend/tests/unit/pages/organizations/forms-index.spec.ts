import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, ref } from 'vue'
import OrgFormsIndexPage from '~/pages/organizations/[slug]/forms/index.vue'

/**
 * 組織のフォーム回答画面（チーム版と対）。
 * slug は数値 ID へ解決してから API に渡すこと（CMP-261226-0551）、取得失敗は空表示と区別すること
 * （CMP-260922-2045）、カードからは自分の下書き・差戻しの続きを開くことを確かめる。
 */
const api = vi.hoisted(() => ({
  listTemplates: vi.fn(), listMySubmissions: vi.fn(), getTemplate: vi.fn(), getSubmission: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
const state = vi.hoisted(() => ({ canManage: false, getTeam: vi.fn(), loadPermissions: vi.fn() }))

mockNuxtImport('useFormApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: state.getTeam }))
mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: state.loadPermissions,
  canManageScope: computed(() => state.canManage),
  roleName: ref('MEMBER'),
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' }, query: {}, path: '/' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: () => true }))

const tpl = { id: 3, content: { name: '入会届', description: null, icon: null, color: null }, stats: { submissionCount: 0, targetCount: 0 }, timeline: { deadline: null } }
const page = (data: unknown[]) => ({ data, meta: { total: data.length, page: 0, size: 20, totalPages: 1 } })
const stubs = { Dialog: { props: ['visible'], template: '<section v-if="visible" role="dialog"><slot /><slot name="footer" /></section>' } }

let wrappers: { unmount: () => void }[] = []
async function render() {
  const wrapper = await mountSuspended(OrgFormsIndexPage, { global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(notify), state.getTeam, state.loadPermissions]) fn.mockReset()
  state.canManage = false
  state.getTeam.mockResolvedValue({ data: { id: 'org-1', numericId: 42 } })
  state.loadPermissions.mockResolvedValue({ ok: true })
  api.listTemplates.mockResolvedValue(page([tpl]))
  api.listMySubmissions.mockResolvedValue(page([]))
  api.getTemplate.mockResolvedValue({ data: { ...tpl, editPolicy: { allowEditAfterSubmit: false }, fields: [{ id: 1, fieldKey: 'text', fieldLabel: 'L', fieldType: 'TEXT', isRequired: false, optionsJson: null, placeholder: null }] } })
})
afterEach(() => { for (const w of wrappers) w.unmount(); wrappers = [] })

describe('pages/organizations/[slug]/forms/index.vue', () => {
  it('slug でなく数値 ID で一覧を取る', async () => {
    await render()
    expect(api.listTemplates).toHaveBeenCalledWith('organization', 42, { status: 'PUBLISHED', size: 100 })
    expect(api.listMySubmissions).toHaveBeenCalledWith('organization', 42, { page: 0, size: 20 })
  })

  it('番号の解決に失敗したらエラーと再試行を出し、フォームの API は呼ばない', async () => {
    state.getTeam.mockRejectedValueOnce(new Error('x'))
    const w = await render()
    expect(w.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(api.listTemplates).not.toHaveBeenCalled()
    await w.find('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(api.listTemplates).toHaveBeenCalledWith('organization', 42, expect.anything())
  })

  it('一般メンバーには管理への導線を出さない', async () => {
    const w = await render()
    expect(w.find('a[href="/organizations/org-1/forms/templates"]').exists()).toBe(false)
    expect(w.text()).not.toContain('forms.manage_templates')
  })

  it('管理者には slug の管理リンクを出す', async () => {
    state.canManage = true
    const w = await render()
    expect(w.find('a[href="/organizations/org-1/forms/templates"]').exists()).toBe(true)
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
    expect(api.listMySubmissions).toHaveBeenLastCalledWith('organization', 42, { templateId: 3, status: ['DRAFT', 'RETURNED'], size: 1 })
    expect(w.find('[data-testid="form-field-text"]').exists()).toBe(true)
    expect(api.getSubmission).not.toHaveBeenCalled()
  })

  it('下書き・差戻しがあれば続きを開く', async () => {
    api.listMySubmissions.mockImplementation(async (_t, _s, params: { templateId?: number }) => page(params.templateId ? [{ id: 9 }] : []))
    api.getSubmission.mockResolvedValue({ data: { id: 9, status: 'DRAFT', values: [] } })
    const w = await render()
    await w.find('[data-testid="form-card-3"]').trigger('click')
    await flushPromises()
    expect(api.getSubmission).toHaveBeenCalledWith('organization', 42, 9)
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

  it('提出一覧の「開く」で回答を開く', async () => {
    api.listMySubmissions.mockResolvedValue(page([{ id: 9, status: 'DRAFT', meta: { templateId: 3, templateName: '入会届', submissionCountForUser: 0 }, audit: { createdAt: '2026-01-01T00:00:00', updatedAt: '2026-01-01T00:00:00' }, values: [] }]))
    api.getSubmission.mockResolvedValue({ data: { id: 9, status: 'DRAFT', values: [] } })
    const w = await render()
    await w.find('[data-testid="submission-open"]').trigger('click')
    await flushPromises()
    expect(api.getTemplate).toHaveBeenCalledWith('organization', 42, 3)
    expect(api.getSubmission).toHaveBeenCalledWith('organization', 42, 9)
  })
})
