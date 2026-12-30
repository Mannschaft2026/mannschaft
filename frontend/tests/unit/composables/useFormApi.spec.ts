import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useFormApi } from '~/composables/useFormApi'

/** CMP-261226-0551: フォーム API の呼び出し形を、BE の Controller に合わせて固定する。 */
const { api, put } = vi.hoisted(() => ({ api: vi.fn(), put: vi.fn() }))
mockNuxtImport('useApi', () => () => api)
vi.mock('ofetch', async importOriginal => ({ ...await importOriginal<typeof import('ofetch')>(), ofetch: put }))

const TEAM = '/api/v1/teams/12'
const ORG = '/api/v1/organizations/34'

beforeEach(() => {
  api.mockReset()
  api.mockResolvedValue({ data: {} })
  put.mockReset()
  put.mockResolvedValue(undefined)
})

const call = (index = 0) => api.mock.calls[index] as [string, { method?: string, body?: unknown }?]

describe('useFormApi', () => {
  it('自分の提出一覧は templateId・status（複数）・page・size を送る', async () => {
    await useFormApi().listMySubmissions('team', 12, { templateId: 5, status: ['DRAFT', 'RETURNED'], size: 1 })
    expect(call()[0]).toBe(`${TEAM}/form-submissions/my?templateId=5&status=DRAFT&status=RETURNED&page=0&size=1`)
  })

  it('絞り込みの指定が無ければ page・size だけ', async () => {
    await useFormApi().listMySubmissions('organization', 34)
    expect(call()[0]).toBe(`${ORG}/form-submissions/my?page=0&size=20`)
  })

  it('テンプレート別の提出一覧は status を送れる', async () => {
    await useFormApi().listTemplateSubmissions('team', 12, 5, { status: 'SUBMITTED', page: 2 })
    expect(call()[0]).toBe(`${TEAM}/form-templates/5/submissions?status=SUBMITTED&page=2&size=20`)
  })

  it('提出の詳細・更新・提出実行・削除', async () => {
    const form = useFormApi()
    await form.getSubmission('team', 12, 7)
    await form.updateSubmission('team', 12, 7, { values: [] })
    await form.submitSubmission('team', 12, 7)
    await form.deleteSubmission('team', 12, 7)
    expect(api.mock.calls).toEqual([
      [`${TEAM}/form-submissions/7`],
      [`${TEAM}/form-submissions/7`, { method: 'PUT', body: { values: [] } }],
      [`${TEAM}/form-submissions/7/submit`, { method: 'POST' }],
      [`${TEAM}/form-submissions/7`, { method: 'DELETE' }],
    ])
  })

  it.each([['teams', 'team', 12], ['organizations', 'organization', 34]] as const)(
    'テンプレートの操作と提出の作成は /%s/{数値ID} の下に送る', async (segment, scope, id) => {
      const form = useFormApi()
      await form.listTemplates(scope, id)
      await form.getTemplate(scope, id, 5)
      await form.createTemplate(scope, id, { name: 'n' })
      await form.deleteTemplate(scope, id, 5)
      await form.publishTemplate(scope, id, 5)
      await form.closeTemplate(scope, id, 5)
      await form.createSubmission(scope, id, { templateId: 5 })
      const base = `/api/v1/${segment}/${id}`
      expect(api.mock.calls.map(c => c[0])).toEqual([
        `${base}/form-templates?page=0&size=20`,
        `${base}/form-templates/5`,
        `${base}/form-templates`,
        `${base}/form-templates/5`,
        `${base}/form-templates/5/publish`,
        `${base}/form-templates/5/close`,
        `${base}/form-submissions`,
      ])
    })

  it('テンプレートの更新は clearDeadline をそのまま送る', async () => {
    await useFormApi().updateTemplate('organization', 34, 5, { clearDeadline: true })
    expect(call()).toEqual([`${ORG}/form-templates/5`, { method: 'PUT', body: { clearDeadline: true } }])
  })

  it.each([['approveSubmission', 'approve'], ['rejectSubmission', 'reject'], ['returnSubmission', 'return']] as const)(
    '%s', async (method, path) => {
      await useFormApi()[method]('team', 12, 5, 7)
      expect(call()).toEqual([`${TEAM}/form-templates/5/submissions/7/${path}`, { method: 'POST' }])
    })

  it('添付は upload-url を発行し、署名付き URL へ実体を PUT して fileKey を返す', async () => {
    api.mockResolvedValue({ data: { uploadUrl: 'https://r2.example/put', fileKey: 'forms/k', expiresIn: 600 } })
    const file = new File(['abc'], 'a.pdf', { type: 'application/pdf' })
    await expect(useFormApi().uploadSubmissionFile('team', 12, 7, 'field_1', file)).resolves.toBe('forms/k')
    expect(call()).toEqual([`${TEAM}/form-submissions/7/upload-url`, {
      method: 'POST',
      body: { fieldKey: 'field_1', fileName: 'a.pdf', contentType: 'application/pdf', fileSize: 3 },
    }])
    expect(put).toHaveBeenCalledExactlyOnceWith('https://r2.example/put', {
      method: 'PUT',
      body: file,
      headers: { 'Content-Type': 'application/pdf' },
    })
  })

  it('実体の PUT に失敗したら例外を返す（握りつぶさない）', async () => {
    api.mockResolvedValue({ data: { uploadUrl: 'u', fileKey: 'k', expiresIn: 1 } })
    put.mockRejectedValue(new Error('put failed'))
    const file = new File(['a'], 'a.png', { type: 'image/png' })
    await expect(useFormApi().uploadSubmissionFile('team', 12, 7, 'f', file)).rejects.toThrow('put failed')
  })
})
