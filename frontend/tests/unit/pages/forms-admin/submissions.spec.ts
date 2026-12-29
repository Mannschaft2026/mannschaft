import { defineComponent, h, type Component } from 'vue'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ConfirmDialog from 'primevue/confirmdialog'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import TeamSubmissions from '~/pages/teams/[slug]/forms/submissions/[templateId].vue'
import OrgSubmissions from '~/pages/organizations/[slug]/forms/submissions/[templateId].vue'
import { answerConfirm, apiMock, buttonsOf, calls, confirmMessage, deferred, fieldOf, httpError, press, submissionOf, templateOf, useJapanese, valueOf } from '../../helpers/formsAdmin'

/** CMP-261226-0551: 提出の画面と詳細（AC-11, 12, 18, 24, 29, 32）。 */
const { notify, route, list } = vi.hoisted(() => ({
  notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() },
  route: { params: { slug: 'my-scope', templateId: '5' } as Record<string, string>, query: {}, path: '/x', hash: '' },
  list: { refresh: vi.fn(), props: undefined as Record<string, unknown> | undefined },
}))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useRoute', () => () => route)
// 一覧は回答側の部品。契約のつなぎ目（props・view・refresh）だけを持つ代役にする。
vi.mock('~/components/form/FormSubmissionList.vue', async () => {
  const vue = await import('vue')
  return {
    default: vue.defineComponent({
      name: 'FormSubmissionList',
      props: ['scopeType', 'scopeId', 'templateId'],
      emits: ['open', 'view'],
      setup(props, { emit, expose }) {
        list.props = props as Record<string, unknown>
        expose({ refresh: list.refresh })
        return () => vue.h('button', { type: 'button', onClick: () => emit('view', { id: 9 }) }, '一覧の行')
      },
    }),
  }
})

const PAGES: [string, Component, string][] = [
  ['teams', TeamSubmissions, 'team'],
  ['organizations', OrgSubmissions, 'organization'],
]

const FIELDS = [
  ['text', 'TEXT', '氏名'], ['num', 'NUMBER', '人数'], ['date', 'DATE', '希望日'], ['check', 'CHECKBOX', '同意'],
  ['off', 'CHECKBOX', '送迎'], ['multi', 'MULTI_SELECT', '曜日'], ['file', 'FILE', '添付'], ['memo', 'TEXTAREA', '備考'],
].map(([fieldKey, fieldType, fieldLabel], sortOrder) => fieldOf({ fieldKey, fieldType, fieldLabel, sortOrder }))
const VALUES = [
  valueOf({ fieldKey: 'text', textValue: '山田' }),
  valueOf({ fieldKey: 'num', fieldType: 'NUMBER', numberValue: 0 }),
  valueOf({ fieldKey: 'date', fieldType: 'DATE', dateValue: '2026-04-09' }),
  valueOf({ fieldKey: 'check', fieldType: 'CHECKBOX', textValue: 'true' }),
  valueOf({ fieldKey: 'off', fieldType: 'CHECKBOX', textValue: 'false' }),
  valueOf({ fieldKey: 'multi', fieldType: 'MULTI_SELECT', textValue: '["月","水"]' }),
  valueOf({ fieldKey: 'file', fieldType: 'FILE', fileKey: 'forms/team/42/submissions/9/file/abc/同意書.pdf' }),
]

interface Server {
  role?: string | Error
  template?: ReturnType<typeof templateOf> | Error
  submission?: ReturnType<typeof submissionOf> | Error
  action?: () => Promise<unknown>
}
function server(scope: string, over: Server = {}) {
  apiMock.mockImplementation(async (url, options) => {
    const path = url.split('?')[0]!
    if (path === `/api/v1/${scope}/my-scope`) return { data: { id: 'my-scope', numericId: 42 } }
    if (path === `/api/v1/${scope}/my-scope/me/permissions`) {
      const role = over.role ?? 'ADMIN'
      if (role instanceof Error) throw role
      return { data: { roleName: role, permissions: [], scopeAdminOrDeputy: role !== 'MEMBER' } }
    }
    if (options?.method === 'POST') return over.action ? over.action() : { data: submissionOf({ status: 'APPROVED' }) }
    if (path.includes('/form-submissions/')) {
      if (over.submission instanceof Error) throw over.submission
      return { data: over.submission ?? submissionOf({ values: VALUES }) }
    }
    if (over.template instanceof Error) throw over.template
    return { data: over.template ?? templateOf({ status: 'PUBLISHED', fields: FIELDS }) }
  })
}
const formCalls = () => calls().filter(c => c.includes('/form-'))

async function render(component: Component) {
  const Host = defineComponent({ setup: () => () => h('div', [h(component), h(ConfirmDialog)]) })
  const wrapper = await mountSuspended(Host, { global: { stubs: { teleport: true } } })
  await flushPromises()
  return wrapper
}
async function openDetail(component: Component) {
  const w = await render(component)
  await press(w, '一覧の行')
  return w
}
const ACTIONS = ['承認', '却下', '差戻し']
const actions = (w: VueWrapper) => ACTIONS.filter(n => buttonsOf(w, n).length > 0)
const row = (w: VueWrapper, label: string) => w.findAll('[data-testid="submission-value"]')
  .find(e => e.find('dt').text() === label)?.find('dd').text()

beforeAll(useJapanese)
beforeEach(() => {
  apiMock.mockReset()
  list.refresh.mockReset()
  list.props = undefined
  route.params.templateId = '5'
  Object.values(notify).forEach(f => f.mockReset())
})

describe.each(PAGES)('%s の提出の画面', (scope, component, scopeType) => {
  const TEMPLATE = `/api/v1/${scope}/42/form-templates/5`
  const DETAIL = `/api/v1/${scope}/42/form-submissions/9`

  it('番号で取得し、一覧へ番号を渡す', async () => {
    server(scope)
    const w = await render(component)
    expect(formCalls()).toEqual([`GET ${TEMPLATE}`])
    expect(list.props).toMatchObject({ scopeType, scopeId: 42, templateId: 5 })
    expect(w.text()).toContain('「参加届」の提出')
  })

  it('一般メンバー・権限の取得失敗では管理 API を呼ばない', async () => {
    server(scope, { role: 'MEMBER' })
    const member = await render(component)
    expect(member.text()).toContain('この画面をご利用いただけません')
    server(scope, { role: httpError(500) })
    const failed = await render(component)
    expect(failed.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(formCalls()).toEqual([])
    expect(list.props).toBeUndefined()
  })

  it('番号の解決に失敗したらエラーを出し、フォームの API は呼ばない', async () => {
    server(scope)
    const served = apiMock.getMockImplementation()!
    apiMock.mockImplementation(async (url, options) => {
      if (url.split('?')[0] === `/api/v1/${scope}/my-scope`) throw httpError(500)
      return served(url, options)
    })
    const w = await render(component)
    expect(w.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(formCalls()).toEqual([])
    expect(list.props).toBeUndefined()
  })

  it.each(['abc', '0', '1.5', '-1'])('templateId が %s なら API を呼ばず「見つからない」を出す', async (templateId) => {
    route.params.templateId = templateId
    server(scope)
    const w = await render(component)
    expect(w.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(formCalls()).toEqual([])
    expect(list.props).toBeUndefined()
  })

  it('存在しない・別スコープのテンプレートは「見つからない」を出し、一覧を描かない', async () => {
    server(scope, { template: httpError(404, 'FORM_001') })
    const w = await render(component)
    expect(w.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(list.props).toBeUndefined()
  })

  it('詳細は値の種類ごとに表示し、ファイルは名前だけ出す', async () => {
    server(scope)
    const w = await openDetail(component)
    expect(formCalls()).toContain(`GET ${DETAIL}`)
    expect(row(w, '氏名')).toBe('山田')
    expect(row(w, '人数')).toBe('0')
    expect(row(w, '希望日')).toContain('04/09')
    expect(row(w, '同意')).toBe('オン')
    expect(row(w, '送迎')).toBe('オフ')
    expect(row(w, '曜日')).toBe('月、水')
    expect(row(w, '添付')).toBe('同意書.pdf')
    expect(row(w, '備考')).toBe('—')
    expect(w.text()).not.toContain('forms/team')
    expect(w.text()).toContain('ユーザー #7')
    expect(w.text()).toContain('2026/03/05')
    expect(w.text()).toContain('2026/03/06')
  })

  it('提出者がいなくても表示できる', async () => {
    server(scope, { submission: submissionOf({ submittedBy: null }) })
    const w = await openDetail(component)
    expect(w.find('[data-testid="submission-submitter"]').text()).toBe('—')
  })

  it('詳細の取得に失敗したら再試行できる', async () => {
    server(scope, { submission: httpError(500) })
    const w = await openDetail(component)
    expect(w.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(actions(w)).toEqual([])
    server(scope)
    await press(w, '再試行')
    expect(actions(w)).toEqual(ACTIONS)
  })

  it.each([
    [true, 'SUBMITTED', ACTIONS], [false, 'SUBMITTED', []], [true, 'APPROVED', []],
    [true, 'REJECTED', []], [true, 'RETURNED', []], [true, 'DRAFT', []],
  ])('承認制=%s・状態=%s の操作', async (requiresApproval, status, expected) => {
    server(scope, { template: templateOf({ requiresApproval }), submission: submissionOf({ status }) })
    const w = await openDetail(component)
    expect(w.text()).toContain('ユーザー #7')
    expect(actions(w)).toEqual(expected)
  })

  it.each([
    ['承認', 'approve', 'この提出を承認しますか', '提出を承認しました'],
    ['却下', 'reject', '元に戻せません', '提出を却下しました'],
    ['差戻し', 'return', '再提出できます', '提出を差し戻しました'],
  ])('%s は確認の後に呼び、成功したら一覧と詳細を取り直す', async (name, path, message, success) => {
    server(scope)
    const w = await openDetail(component)
    await press(w, name)
    expect(confirmMessage(w)).toContain(message)
    await answerConfirm(w, false)
    expect(calls().filter(c => c.startsWith('POST'))).toEqual([])
    await press(w, name)
    await answerConfirm(w, true)
    expect(calls().filter(c => c.startsWith('POST'))).toEqual([`POST ${TEMPLATE}/submissions/9/${path}`])
    expect(notify.success).toHaveBeenCalledWith(success)
    expect(list.refresh).toHaveBeenCalledTimes(1)
    expect(calls().filter(c => c === `GET ${DETAIL}`)).toHaveLength(2)
  })

  it('409 は通知して一覧と詳細を取り直す', async () => {
    server(scope, { action: async () => { throw httpError(409, 'FORM_005') } })
    const w = await openDetail(component)
    await press(w, '承認')
    await answerConfirm(w, true)
    expect(notify.error).toHaveBeenCalledWith(expect.anything(), expect.stringContaining('FORM_005'))
    expect(notify.success).not.toHaveBeenCalled()
    expect(list.refresh).toHaveBeenCalledTimes(1)
    expect(calls().filter(c => c === `GET ${DETAIL}`)).toHaveLength(2)
  })

  it('処理中は操作を重ねられない', async () => {
    const pending = deferred<unknown>()
    server(scope, { action: () => pending.promise })
    const w = await openDetail(component)
    await press(w, '承認')
    await answerConfirm(w, true)
    expect(ACTIONS.map(n => buttonsOf(w, n)[0]!.attributes('disabled') !== undefined)).toEqual([true, true, true])
    pending.resolve({ data: submissionOf({ status: 'APPROVED' }) })
    await flushPromises()
  })
})

describe('詳細の提出回数（R2）', () => {
  it.each([['DRAFT', '—'], ['RETURNED', '3'], ['SUBMITTED', '3']])('%s は %s', async (status, expected) => {
    const submission = submissionOf({ status, values: VALUES })
    submission.meta.submissionCountForUser = 3
    server('teams', { submission })
    const w = await openDetail(TeamSubmissions)
    const term = w.findAll('dt').find(dt => dt.text() === '提出回数')!
    expect(term.element.nextElementSibling?.textContent?.trim()).toBe(expected)
  })
})
