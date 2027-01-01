import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import DashboardEmptyState from '~/components/DashboardEmptyState.vue'
import FormSubmissionList from '~/components/form/FormSubmissionList.vue'

/** CMP-261226-0551: 提出一覧。応答は実 API の形（meta / audit の入れ子）。 */
const api = vi.hoisted(() => ({ listMySubmissions: vi.fn(), listTemplateSubmissions: vi.fn(), deleteSubmission: vi.fn() }))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
const confirm = vi.hoisted(() => vi.fn())
const handleApiError = vi.hoisted(() => vi.fn())
mockNuxtImport('useFormApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError, getFieldErrors: () => ({}) }))
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction: confirm }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => `date:${v}` }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string, values?: { id?: number }) => values?.id ? `${key}:${values.id}` : key, te: () => true }))

const row = (id: number, status: string, meta: Record<string, unknown> = {}) => ({
  id, status, scope: { scopeType: 'team', scopeId: 7 },
  meta: { templateId: 3, submittedBy: 41, workflowRequestId: null, submissionCountForUser: 2, version: 0, templateName: '入会届', ...meta },
  pdf: { pdfFileKey: null }, audit: { createdAt: 'C', updatedAt: 'U' }, values: [],
})
const page = (data: unknown[], total = data.length) => ({ data, meta: { total, page: 0, size: 20, totalPages: 1 } })

let wrappers: { unmount: () => void }[] = []
async function render(props: Record<string, unknown> = {}) {
  const wrapper = await mountSuspended(FormSubmissionList, { props: { scopeType: 'team', scopeId: 7, ...props } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof render>>
const rows = (w: Wrapper) => w.findAll('tbody tr')
const actions = (w: Wrapper, index: number) => rows(w)[index]!.findAll('button').map(b => b.attributes('data-testid'))

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(notify), confirm, handleApiError]) fn.mockReset()
  api.listMySubmissions.mockResolvedValue(page([row(901, 'DRAFT'), row(902, 'RETURNED'), row(903, 'SUBMITTED'), row(904, 'DRAFT', { templateName: null })]))
  api.listTemplateSubmissions.mockResolvedValue(page([row(901, 'SUBMITTED'), row(902, 'DRAFT', { submittedBy: null })]))
  api.deleteSubmission.mockResolvedValue({})
})
afterEach(() => { for (const w of wrappers) w.unmount(); wrappers = [] })

describe('自分の提出一覧', () => {
  it('meta / audit の値を出し、提出の DB 番号は出さない', async () => {
    const w = await render()
    expect(api.listMySubmissions).toHaveBeenCalledWith('team', 7, { page: 0, size: 20 })
    // 回数は差戻しの行で見る（下書きは「—」）。
    const cells = rows(w)[1]!.findAll('td').map(td => td.text())
    expect(cells).toEqual(expect.arrayContaining(['入会届', '2', 'date:C', 'date:U']))
    expect(w.text()).not.toContain('901')
    expect(rows(w)[3]!.text()).toContain('Deleted form')
  })

  it('状態ごとの操作を出す', async () => {
    const w = await render()
    expect(actions(w, 0)).toEqual(['submission-open', 'submission-submit', 'submission-delete'])
    expect(actions(w, 1)).toEqual(['submission-open', 'submission-submit'])
    expect(actions(w, 2)).toEqual(['submission-open'])
    expect(actions(w, 3)).toEqual(['submission-delete'])
    for (const button of rows(w)[0]!.findAll('button')) expect(button.attributes('aria-label')).toBeTruthy()
  })

  it.each(['submission-open', 'submission-submit'])('%s は open を通知する', async (testid) => {
    const w = await render()
    await rows(w)[1]!.find(`[data-testid="${testid === 'submission-open' ? 'submission-open' : 'submission-submit'}"]`).trigger('click')
    expect((w.emitted('open')![0]![0] as { id: number }).id).toBe(902)
  })

  it.each(['SUBMITTED', 'APPROVED', 'REJECTED'])('%s の行は「提出内容を見る」で open を通知する（削除されたフォームには出さない）', async (status) => {
    api.listMySubmissions.mockResolvedValue(page([row(905, status), row(906, status, { templateName: null })]))
    const w = await render()
    expect(actions(w, 0)).toEqual(['submission-open'])
    expect(actions(w, 1)).toEqual([])
    const open = rows(w)[0]!.find('[data-testid="submission-open"]')
    expect(open.attributes('aria-label')).toBe('View submission details')
    expect(open.find('.pi-eye').exists()).toBe(true)
    await open.trigger('click')
    expect((w.emitted('open')![0]![0] as { id: number }).id).toBe(905)
  })

  it('下書きの削除は確認してから行い、キャンセルなら API を呼ばない', async () => {
    const w = await render()
    await rows(w)[0]!.find('[data-testid="submission-delete"]').trigger('click')
    expect(api.deleteSubmission).not.toHaveBeenCalled()
    const options = confirm.mock.calls[0]![0] as { header?: string, message: string, onAccept: () => Promise<void> }
    expect(options.header).toBeTruthy()
    expect(options.message).toBe('forms.submission.delete_confirm')
    await options.onAccept()
    await flushPromises()
    expect(api.deleteSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, 901)
    expect(notify.success).toHaveBeenCalledWith('forms.submission.deleted')
    expect(api.listMySubmissions).toHaveBeenCalledTimes(2)
  })

  it('削除の失敗は知らせる', async () => {
    api.deleteSubmission.mockRejectedValue(new Error('x'))
    const w = await render()
    await rows(w)[0]!.find('[data-testid="submission-delete"]').trigger('click')
    await (confirm.mock.calls[0]![0] as { onAccept: () => Promise<void> }).onAccept()
    await flushPromises()
    expect(handleApiError).toHaveBeenCalledWith(expect.any(Error), expect.any(String), 'forms.delete_failed')
    expect(notify.success).not.toHaveBeenCalled()
  })

  it('取得失敗は空表示と区別し、再試行できる', async () => {
    api.listMySubmissions.mockRejectedValueOnce(new Error('x'))
    const w = await render()
    expect(w.find('[data-testid="form-submission-list-error-state"]').exists()).toBe(true)
    expect(w.findComponent(DashboardEmptyState).exists()).toBe(false)
    await w.find('[data-testid="form-submission-list-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="form-submission-list-error-state"]').exists()).toBe(false)
    expect(rows(w)).toHaveLength(4)
  })

  it.each([
    ['自分の一覧の 404', {}, api.listMySubmissions, 404], ['自分の一覧の 403', {}, api.listMySubmissions, 403],
    ['テンプレート別の一覧の 404', { templateId: 3 }, api.listTemplateSubmissions, 404], ['テンプレート別の一覧の 403', { templateId: 3 }, api.listTemplateSubmissions, 403],
  ] as const)('%s でも再試行できる', async (_, props, list, statusCode) => {
    list.mockRejectedValueOnce({ statusCode })
    const w = await render(props)
    await w.find('[data-testid="form-submission-list-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(list).toHaveBeenCalledTimes(2)
    expect(w.find('[data-testid="form-submission-list-error-state"]').exists()).toBe(false)
  })

  it('0件は空表示', async () => {
    api.listMySubmissions.mockResolvedValue(page([]))
    const w = await render()
    expect(w.findComponent(DashboardEmptyState).exists()).toBe(true)
    expect(w.find('[data-testid="form-submission-list-error-state"]').exists()).toBe(false)
  })
})

describe('管理者の提出一覧', () => {
  it('templateId があればテンプレート別に取り、提出者 null は「—」、承認系と削除は置かない', async () => {
    const w = await render({ templateId: 3 })
    expect(api.listTemplateSubmissions).toHaveBeenCalledWith('team', 7, 3, { page: 0, size: 20 })
    expect(rows(w)[0]!.text()).toContain('User #41')
    expect(rows(w)[1]!.findAll('td')[0]!.text()).toBe('—')
    expect(actions(w, 0)).toEqual(['submission-view'])
    expect(actions(w, 1)).toEqual(['submission-view'])
    await rows(w)[0]!.find('[data-testid="submission-view"]').trigger('click')
    expect((w.emitted('view')![0]![0] as { id: number }).id).toBe(901)
  })
})

describe('削除の失敗と確認の連打（M1・M3）', () => {
  const pressDelete = async (w: Wrapper) => {
    await rows(w)[0]!.find('[data-testid="submission-delete"]').trigger('click')
    return confirm.mock.calls[0]![0] as { onAccept: () => void | Promise<void> }
  }

  it('下書きでなくなった提出の削除が 409 なら、理由を出して一覧を読み直す', async () => {
    api.deleteSubmission.mockRejectedValue(Object.assign(new Error('409'), { statusCode: 409 }))
    const w = await render()
    await (await pressDelete(w)).onAccept()
    await flushPromises()
    expect(notify.warn).toHaveBeenCalledExactlyOnceWith('forms.submission.delete_not_draft')
    expect(api.listMySubmissions).toHaveBeenCalledTimes(2)
  })

  it('確認の「はい」を連打しても削除は1回', async () => {
    const w = await render()
    const options = await pressDelete(w)
    await options.onAccept()
    await options.onAccept()
    await flushPromises()
    expect(api.deleteSubmission).toHaveBeenCalledTimes(1)
  })

  it('行の操作は、絵だけでなく名前が見える', async () => {
    const w = await render()
    for (const button of rows(w)[0]!.findAll('button')) expect(button.text().trim()).toBeTruthy()
  })
})

describe('提出回数（R2）', () => {
  const attempts = (w: Wrapper, index: number) => {
    const column = w.findAll('thead th').findIndex(th => th.text() === 'Times submitted')
    return rows(w)[index]!.findAll('td')[column]!.text()
  }

  it.each([['自分', {}], ['テンプレート別', { templateId: 3 }]])('%sの一覧で、下書きは「—」、ほかは回数を出す', async (_, props) => {
    for (const list of [api.listMySubmissions, api.listTemplateSubmissions]) {
      list.mockResolvedValue(page([row(901, 'DRAFT'), row(902, 'RETURNED'), row(903, 'SUBMITTED')]))
    }
    const w = await render(props)
    expect([0, 1, 2].map(i => attempts(w, i))).toEqual(['—', '2', '2'])
  })
})
