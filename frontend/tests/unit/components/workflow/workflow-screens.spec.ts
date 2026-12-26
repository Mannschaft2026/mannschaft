import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import WorkflowRequestDetail from '~/components/workflow/WorkflowRequestDetail.vue'
import WorkflowRequestForm from '~/components/workflow/WorkflowRequestForm.vue'
import WorkflowRequestList from '~/components/workflow/WorkflowRequestList.vue'
import WorkflowTemplateList from '~/components/workflow/WorkflowTemplateList.vue'
import OrganizationWorkflowsPage from '~/pages/organizations/[slug]/workflows/index.vue'

/** ワークフロー画面の受け入れ条件 F-2〜F-10（CMP-261226-0021）。 */
const { api, notice, getSeals, getTeamMembers, getOrgMembers, getOrgAllMembers, role, handleApiError } = vi.hoisted(() => {
  const names = [
    'listTemplates', 'createTemplate', 'updateTemplate', 'deleteTemplate', 'activateTemplate', 'deactivateTemplate',
    'listRequests', 'getRequest', 'createRequest', 'submitRequest', 'withdrawRequest', 'decideRequest',
    'listComments', 'addComment', 'deleteComment',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
    getSeals: vi.fn(),
    getTeamMembers: vi.fn(),
    getOrgMembers: vi.fn(),
    getOrgAllMembers: vi.fn(),
    role: { admin: false },
    handleApiError: vi.fn(),
  }
})
mockNuxtImport('useWorkflowApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useSealApi', () => () => ({ getSeals }))
mockNuxtImport('useTeamApi', () => () => ({ getAllMembers: getTeamMembers }))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers: getOrgMembers, getAllMembers: getOrgAllMembers }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError, getFieldErrors: () => ({}) }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: computed(() => role.admin),
  loadPermissions: () => Promise.resolve({ ok: true }),
}))

const AT = '2026-12-01T00:00:00'
const ME = 1
const approver = (over: Record<string, unknown>) => ({
  id: 1, requestStepId: 1, approverUserId: ME, approverDisplayName: null, decision: 'PENDING',
  decisionAt: null, decisionComment: null, sealId: null, createdAt: AT, ...over,
})
const step = (over: Record<string, unknown> = {}) => ({
  id: 1, requestId: 3, stepOrder: 1, status: 'IN_PROGRESS', approvalType: 'ALL', completedAt: null,
  createdAt: AT, approvers: [approver({})], ...over,
})
const request = (over: Record<string, unknown> = {}) => ({
  id: 3, templateId: 1, scopeType: 'TEAM', scopeId: '1', title: '件名', status: 'IN_PROGRESS', requestedBy: 99,
  requestedAt: AT, currentStepOrder: 1, fieldValues: null, version: 0, sourceType: null, sourceId: null,
  createdAt: AT, updatedAt: AT, isSealRequired: false, steps: [step()], ...over,
})
const template = (over: Record<string, unknown> = {}) => ({
  id: 1, name: '休暇', description: null, icon: 'pi-x', color: '#ff0000', isSealRequired: false, isActive: true,
  sortOrder: 4, version: 2, createdAt: AT, steps: [], fields: [], ...over,
})
const member = (userId: number, displayName: string, roleName = 'MEMBER') => ({
  userId, displayName, roleName, avatarUrl: null, joinedAt: AT,
})
const page = (data: unknown[]) => ({ data, meta: { page: 0, size: 20, total: data.length, totalPages: 1 } })
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined

// 閉じるアニメーション中を模す（visible が false になっても中身が残り、ボタンを押せる）
const ClosingDialog = { template: '<div><slot /><slot name="footer" /></div>' }

async function mount(component: Component, props: Record<string, unknown> = {}, dialog: object = Overlay) {
  wrapper = await mountSuspended(component, {
    props: { scopeType: 'team', scopeId: 'x', ...props },
    global: { stubs: { Dialog: dialog } },
  })
  await flushPromises()
}
const buttons = (label: string) =>
  wrapper!.findAll('button').filter((b) => b.text() === label || b.attributes('aria-label') === label)
async function click(label: string, last = false) {
  const found = buttons(label)
  expect(found.length, label).toBeGreaterThan(0)
  await found.at(last ? -1 : 0)!.trigger('click')
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const steps = () => wrapper!.findAll('[data-testid="workflow-step"]')
async function pick(index: number, ids: number[]) {
  wrapper!.findAllComponents({ name: 'MultiSelect' })[index]!.vm.$emit('update:modelValue', ids)
  await flushPromises()
}
const options = (index: number) =>
  wrapper!.findAllComponents({ name: 'MultiSelect' })[index]!.props('options') as { userId: number; label: string }[]
const failing = () => Promise.reject(new Error('x'))

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  role.admin = false
  vi.stubGlobal('confirm', () => true)
  useAuthStore().$patch({ user: { id: ME } as never })
  api.getRequest.mockResolvedValue({ data: request() })
  api.listComments.mockResolvedValue({ data: [] })
  api.listRequests.mockResolvedValue(page([]))
  api.listTemplates.mockResolvedValue(page([template()]))
  api.createTemplate.mockResolvedValue({ data: template() })
  api.updateTemplate.mockResolvedValue({ data: template() })
  getSeals.mockResolvedValue([])
  const members = [member(1, '自分'), member(2, '佐藤'), member(3, '応援者', 'SUPPORTER'), member(4, '客', 'GUEST')]
  getTeamMembers.mockResolvedValue({ data: members })
  getOrgMembers.mockResolvedValue(page(members))
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  vi.unstubAllGlobals()
})

describe('F-2 状態の文言と絞り込み', () => {
  it('BE の全状態を訳で出し、絞り込みは BE の値だけで、初期は「全て」が選ばれている', async () => {
    const statuses = ['DRAFT', 'PENDING', 'IN_PROGRESS', 'APPROVED', 'REJECTED', 'CANCELLED', 'WITHDRAWN']
    api.listRequests.mockResolvedValue(page(statuses.map((status, i) => request({ id: i + 1, status }))))
    await mount(WorkflowRequestList)
    expect(text()).toMatch(/下書き.*申請中.*承認中.*承認済.*却下.*キャンセル.*取下げ/)
    const select = wrapper!.getComponent({ name: 'Select' })
    const values = (select.props('options') as { value: string }[]).map((o) => o.value)
    expect(values.slice(1)).toEqual(statuses)
    expect(select.find('.p-select-label').text()).toBe('全て')
    expect(api.listRequests).toHaveBeenCalledWith('team', 'x', { status: undefined, page: 0, size: 20 })
  })

  it('ステップの WAITING / SKIPPED も訳で出る', async () => {
    api.getRequest.mockResolvedValue({ data: request({ steps: [
      step({ id: 1, status: 'WAITING' }), step({ id: 2, stepOrder: 2, status: 'SKIPPED' }),
    ] }) })
    await mount(WorkflowRequestDetail, { requestId: 3 })
    expect(text()).toContain('順番待ち')
    expect(text()).toContain('スキップ')
  })
})

describe('F-3 操作ボタンの出し分け', () => {
  async function detail(over: Record<string, unknown>) {
    api.getRequest.mockResolvedValue({ data: request(over) })
    await mount(WorkflowRequestDetail, { requestId: 3 })
  }
  const shown = () => ['提出', '取下げ', '承認', '却下'].filter((l) => buttons(l).length > 0)

  it('現在のステップの未判断の承認者にだけ承認・却下を出す', async () => {
    await detail({})
    expect(shown()).toEqual(['承認', '却下'])
  })
  it.each([
    ['他人が承認者', { steps: [step({ approvers: [approver({ approverUserId: 2 })] })] }],
    ['判断済み', { steps: [step({ approvers: [approver({ decision: 'APPROVED' })] })] }],
    ['現在でないステップ', { currentStepOrder: 2 }],
    ['PENDING', { status: 'PENDING' }],
    ['終了', { status: 'APPROVED' }],
  ])('%s なら承認・却下を出さない', async (_name, over) => {
    await detail(over)
    expect(shown()).toEqual([])
  })
  it.each(['PENDING', 'IN_PROGRESS'])('%s の申請者は取り下げられる', async (status) => {
    await detail({ status, requestedBy: ME, steps: [] })
    expect(shown()).toEqual(['取下げ'])
  })
  it('管理者は他人の申請を取り下げ・提出できる', async () => {
    role.admin = true
    await detail({ status: 'PENDING', steps: [] })
    expect(shown()).toEqual(['取下げ'])
    wrapper!.unmount()
    await detail({ status: 'DRAFT', steps: [] })
    expect(shown()).toEqual(['提出'])
  })
  it('一般メンバーは他人の下書きを提出できない', async () => {
    await detail({ status: 'DRAFT', steps: [] })
    expect(shown()).toEqual([])
  })
})

describe('F-4 申請のタイトル', () => {
  async function open() {
    await mount(WorkflowRequestForm, { visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    wrapper!.getComponent({ name: 'Select' }).vm.$emit('update:modelValue', 1)
    await flushPromises()
  }
  const title = () => wrapper!.get('input[maxlength="200"]')

  it('空白だけでは送らず欄にエラーを出し、201文字も送らない', async () => {
    await open()
    expect(text()).toContain('タイトル *')
    expect(wrapper!.get(`label[for="${title().attributes('id')}"]`).text()).toContain('タイトル')
    await title().setValue('   ')
    await click('作成')
    expect(text()).toContain('タイトルを入力してください')
    await title().setValue('あ'.repeat(201))
    await click('作成')
    expect(text()).toContain('タイトルは200文字以内で入力してください')
    expect(api.createRequest).not.toHaveBeenCalled()
  })
  it('前後の空白を除いて送り、失敗は共通のエラー処理へ渡す', async () => {
    await open()
    api.createRequest.mockImplementation(failing)
    await title().setValue(' 出張 ')
    await click('作成')
    expect(api.createRequest).toHaveBeenCalledWith('team', 'x', expect.objectContaining({ title: '出張' }))
    expect(handleApiError).toHaveBeenCalled()
  })
  it('テンプレートの取得失敗を出して再試行できる', async () => {
    api.listTemplates.mockImplementationOnce(failing)
    await open()
    await click('再試行')
    expect(api.listTemplates).toHaveBeenCalledTimes(2)
  })
})

describe('F-5 承認ステップの設定', () => {
  async function openCreate(scopeType = 'team') {
    await mount(WorkflowTemplateList, { canEdit: true, scopeType })
    await click('テンプレート作成')
    await wrapper!.get('[role="dialog"] input[maxlength="100"]').setValue('出張')
  }

  it('在籍メンバー（SUPPORTER・GUEST を除く）を slug で取得し、ラベルと入力を結び付ける', async () => {
    await openCreate('organization')
    expect(getOrgMembers).toHaveBeenCalledWith('x', { page: 0, size: 100 })
    expect(options(0).map((o) => o.userId)).toEqual([1, 2])
    expect(steps()).toHaveLength(1)
    for (const label of steps()[0]!.findAll('label')) {
      const id = label.attributes('for')!
      expect(steps()[0]!.find(`[id="${id}"]`).exists(), label.text()).toBe(true)
    }
  })

  it('組織は members を全ページ取り、サポーターと退会者を出さない（members/all は呼ばない）', async () => {
    const pageOf = (data: unknown[]) => ({ data, meta: { page: 0, size: 100, total: 101, totalPages: 2 } })
    getOrgMembers.mockImplementation((_slug: string, params: { page: number }) => Promise.resolve(pageOf(
      params.page === 0
        ? [member(1, '自分'), member(3, '応援者', 'SUPPORTER'), { ...member(5, ''), displayName: null }]
        : [member(101, '二頁目')],
    )))
    await openCreate('organization')
    expect(options(0).map((o) => o.userId)).toEqual([1, 101])
    expect(getOrgMembers).toHaveBeenCalledTimes(2)
    expect(getOrgAllMembers).not.toHaveBeenCalled()
  })

  it('未入力は欄ごとにエラーを出して送らない', async () => {
    await openCreate()
    await click('作成')
    expect(text()).toContain('ステップの名前を入力してください')
    expect(text()).toContain('承認者を選んでください')
    expect(api.createTemplate).not.toHaveBeenCalled()
  })

  it('3段まで追加し、並べ替え・削除して、連番と契約の形で送る', async () => {
    await openCreate()
    await click('ステップを追加')
    await click('ステップを追加')
    expect(steps()).toHaveLength(3)
    expect(buttons('ステップを追加')[0]!.attributes('disabled')).toBeDefined()
    for (const [i, name] of ['一', '二', '三'].entries()) {
      await steps()[i]!.get('input[maxlength="100"]').setValue(name)
      await pick(i, [i === 0 ? 2 : 1])
    }
    await steps()[1]!.findAll('input[type="radio"]')[1]!.trigger('change')
    await click('下へ移動')
    await click('ステップを削除', true)
    await click('作成')
    expect(api.createTemplate).toHaveBeenCalledWith('team', 'x', expect.objectContaining({
      name: '出張',
      steps: [
        { stepOrder: 1, name: '二', approvalType: 'ANY', approverType: 'USER', approverUserIds: '[1]' },
        { stepOrder: 2, name: '一', approvalType: 'ALL', approverType: 'USER', approverUserIds: '[2]' },
      ],
    }))
  })

  it('メンバーの取得失敗を出し、再試行で選べるようになる', async () => {
    getTeamMembers.mockImplementationOnce(failing)
    await openCreate()
    expect(text()).toContain('メンバーを取得できませんでした')
    expect(handleApiError).toHaveBeenCalled()
    await click('再試行')
    expect(options(0)).toHaveLength(2)
  })
})

describe('F-6 編集で既存の内容を保つ', () => {
  const existing = () => template({
    steps: [
      { id: 1, templateId: 1, stepOrder: 1, name: '上長', approvalType: 'ANY', approverType: 'USER', approverUserIds: '[2]', approverRole: null, autoApproveDays: 3 },
    ],
    fields: [{ id: 9, templateId: 1, fieldKey: 'k', fieldLabel: '理由', fieldType: 'TEXT', isRequired: true, sortOrder: 0, optionsJson: null }],
  })
  async function openEdit(t: unknown) {
    api.listTemplates.mockResolvedValue(page([t]))
    await mount(WorkflowTemplateList, { canEdit: true })
    await click('テンプレートを編集')
  }

  it('steps・fields・icon・color・sortOrder・version を保って送る', async () => {
    await openEdit(existing())
    await click('更新')
    expect(api.updateTemplate).toHaveBeenCalledWith('team', 'x', 1, {
      name: '休暇', description: undefined, icon: 'pi-x', color: '#ff0000', sortOrder: 4, version: 2,
      isSealRequired: false,
      steps: [{ stepOrder: 1, name: '上長', approvalType: 'ANY', approverType: 'USER', approverUserIds: '[2]', autoApproveDays: 3 }],
      fields: [{ fieldKey: 'k', fieldLabel: '理由', fieldType: 'TEXT', isRequired: true, sortOrder: 0, optionsJson: undefined }],
    })
  })

  it('在籍しない承認者は示したまま残し、外すまで保存しない', async () => {
    const t = existing()
    ;(t.steps as { approverUserIds: string }[])[0]!.approverUserIds = '[2,50]'
    await openEdit(t)
    expect(options(0)).toContainEqual({ userId: 50, label: 'ユーザー #50（在籍していません）' })
    expect(text()).toContain('在籍していない承認者がいます')
    await click('更新')
    expect(api.updateTemplate).not.toHaveBeenCalled()
    await pick(0, [2])
    await click('更新')
    expect(api.updateTemplate).toHaveBeenCalled()
  })

  it('ロール指定のステップは選び直すまで保存しない', async () => {
    const t = existing()
    Object.assign((t.steps as Record<string, unknown>[])[0]!, { approverType: 'ROLE', approverUserIds: null, approverRole: 'ADMIN' })
    await openEdit(t)
    expect(text()).toContain('承認者をロールで指定しています')
    await click('更新')
    expect(api.updateTemplate).not.toHaveBeenCalled()
  })
})

const apiError = (status: number, code: string, fieldErrors: { field: string; message: string }[] = []) =>
  Object.assign(new Error(code), { statusCode: status, data: { error: { code, message: 'BEの文言', fieldErrors } } })

describe('BE のエラーを欄に出す', () => {
  const twoSteps = () => template({
    steps: [1, 2].map((n) => ({
      id: n, templateId: 1, stepOrder: n, name: `段${n}`, approvalType: 'ALL', approverType: 'USER',
      approverUserIds: '[2]', approverRole: null, autoApproveDays: null,
    })),
  })
  async function save(errors: { field: string; message: string }[], status = 400, code = 'COMMON_001') {
    api.listTemplates.mockResolvedValue(page([twoSteps()]))
    api.updateTemplate.mockRejectedValueOnce(apiError(status, code, errors))
    await mount(WorkflowTemplateList, { canEdit: true })
    await click('テンプレートを編集')
    await click('更新')
  }

  it('ステップの項目の理由を該当の欄に、steps 全体の理由を欄の上に出し、通知は出さない', async () => {
    await save([
      { field: 'steps', message: '全体の理由' },
      { field: 'steps[0].name', message: '名前の理由' },
      { field: 'steps[1].approverType', message: '種類の理由' },
      { field: 'steps[1].approverUserIds', message: '承認者の理由' },
      { field: 'steps[1].approvalType', message: '条件の理由' },
    ])
    expect(steps()[0]!.text()).toContain('名前の理由')
    expect(steps()[0]!.text()).not.toContain('承認者の理由')
    for (const m of ['種類の理由', '承認者の理由', '条件の理由']) expect(steps()[1]!.text()).toContain(m)
    expect(text()).toContain('全体の理由')
    expect(handleApiError).not.toHaveBeenCalled()
  })

  it('欄の無い項目は共通の通知へ渡す', async () => {
    await save([{ field: 'steps[0].autoApproveDays', message: '欄なし' }])
    expect(handleApiError).toHaveBeenCalled()
  })

  it('version の食い違い（409）は通知し、入力を残したまま一覧を読み直す。送る version は一覧の最新', async () => {
    api.updateTemplate.mockResolvedValue({ data: template() })
    api.listTemplates.mockResolvedValue(page([template({ ...twoSteps(), version: 2 })]))
    await mount(WorkflowTemplateList, { canEdit: true })
    await click('テンプレートを編集')
    // 保存が通ると一覧を読み直すので、次の編集は新しい version を送る
    api.listTemplates.mockResolvedValue(page([template({ ...twoSteps(), version: 3 })]))
    await click('更新')
    await click('テンプレートを編集')
    api.updateTemplate.mockRejectedValueOnce(apiError(409, 'COMMON_003'))
    await wrapper!.get('[role="dialog"] input[maxlength="100"]').setValue('書き換え中')
    api.listTemplates.mockClear()
    await click('更新')
    expect(api.updateTemplate.mock.calls.map((c) => (c[3] as { version: number }).version)).toEqual([2, 3])
    expect(handleApiError).toHaveBeenCalled()
    const input = wrapper!.get('[role="dialog"] input[maxlength="100"]').element as HTMLInputElement
    expect(input.value).toBe('書き換え中')
    expect(api.listTemplates).toHaveBeenCalledTimes(1)
  })

  it('入力値（JSON）の理由を欄に出し、通知は出さない', async () => {
    await mount(WorkflowRequestForm, { visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    wrapper!.getComponent({ name: 'Select' }).vm.$emit('update:modelValue', 1)
    await wrapper!.get('input[maxlength="200"]').setValue('件名')
    api.createRequest.mockRejectedValueOnce(apiError(400, 'COMMON_001', [{ field: 'fieldValues', message: 'JSONではありません' }]))
    await click('作成')
    expect(text()).toContain('JSONではありません')
    expect(handleApiError).not.toHaveBeenCalled()
  })
})

describe('F-7 承認者の表示', () => {
  it('表示名を出し、無いときは ID の文言にする。完了の条件も出す', async () => {
    api.getRequest.mockResolvedValue({ data: request({ steps: [
      step({ approvalType: 'ANY', approvers: [approver({ approverDisplayName: '佐藤' }), approver({ id: 2, approverUserId: 8 })] }),
    ] }) })
    await mount(WorkflowRequestDetail, { requestId: 3 })
    expect(text()).toContain('佐藤:')
    expect(text()).not.toContain('承認者 #1')
    expect(text()).toContain('承認者 #8:')
    expect(text()).toContain('誰か1人の承認')
  })
})

describe('F-8 押印', () => {
  async function approve() {
    api.getRequest.mockResolvedValue({ data: request({ isSealRequired: true }) })
    await mount(WorkflowRequestDetail, { requestId: 3 })
    await click('承認')
  }
  it('印鑑が無ければ作成画面への導線を出す', async () => {
    await approve()
    expect(wrapper!.find('a[href="/settings/seals"]').exists()).toBe(true)
  })
  it('印鑑の取得失敗を出して再試行できる', async () => {
    getSeals.mockImplementationOnce(failing)
    await approve()
    expect(handleApiError).toHaveBeenCalled()
    expect(wrapper!.find('a[href="/settings/seals"]').exists()).toBe(false)
    await click('再試行')
    expect(getSeals).toHaveBeenCalledTimes(2)
  })
})

describe('F-10 テンプレート管理は管理者だけ', () => {
  it.each([[false], [true]])('申請一覧のページの導線（管理者=%s）', async (admin) => {
    role.admin = admin
    await mount(OrganizationWorkflowsPage)
    expect(buttons('テンプレート管理')).toHaveLength(admin ? 1 : 0)
  })
  it('編集できない人のテンプレート一覧には作成・編集を出さない', async () => {
    await mount(WorkflowTemplateList, { canEdit: false })
    expect(buttons('テンプレート作成')).toHaveLength(0)
    expect(buttons('テンプレートを編集')).toHaveLength(0)
  })
})

describe('F-9 取得の失敗を空と見せない', () => {
  it.each([
    ['申請の一覧', WorkflowRequestList, 'listRequests', '申請はありません', {}],
    ['テンプレートの一覧', WorkflowTemplateList, 'listTemplates', 'テンプレートはありません', { canEdit: false }],
    ['申請の詳細', WorkflowRequestDetail, 'getRequest', '承認ステップはありません', { requestId: 3 }],
    ['コメント', WorkflowRequestDetail, 'listComments', 'コメント (0)', { requestId: 3 }],
  ] as const)('%s', async (_name, component, method, empty, props) => {
    api[method].mockImplementationOnce(failing)
    await mount(component, props)
    expect(text()).not.toContain(empty)
    expect(handleApiError).toHaveBeenCalled()
    await click('再試行')
    expect(api[method]).toHaveBeenCalledTimes(2)
  })
})

describe('F-11 連打しても二重に送らない', () => {
  /** 応答を保留できる API のモック。 */
  function hold(mock: ReturnType<typeof vi.fn>) {
    let release = () => {}
    mock.mockImplementation(() => new Promise((resolve) => { release = () => resolve({ data: {} }) }))
    return async () => {
      release()
      await flushPromises()
    }
  }
  /** 再描画（ボタンの無効化）が挟まらない速さで3回押す。 */
  async function mash(label: string, last = false) {
    const found = buttons(label)
    expect(found.length, label).toBeGreaterThan(0)
    const element = found.at(last ? -1 : 0)!.element as HTMLButtonElement
    element.click()
    element.click()
    element.click()
    await flushPromises()
  }

  it('テンプレートの作成は1回だけ。保存後、閉じる途中に押しても作らない', async () => {
    const release = hold(api.createTemplate)
    await mount(WorkflowTemplateList, { canEdit: true }, ClosingDialog)
    await click('テンプレート作成')
    await wrapper!.get('input[maxlength="100"]').setValue('出張')
    await wrapper!.get('[data-testid="workflow-step"] input[maxlength="100"]').setValue('上長')
    await pick(0, [2])
    await mash('作成')
    expect(api.createTemplate).toHaveBeenCalledTimes(1)
    await release()
    await mash('作成')
    expect(api.createTemplate).toHaveBeenCalledTimes(1)
  })

  it('申請の作成は1回だけ', async () => {
    const release = hold(api.createRequest)
    await mount(WorkflowRequestForm, {
      visible: false,
      'onUpdate:visible': (visible: boolean) => wrapper!.setProps({ visible }),
    }, ClosingDialog)
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    wrapper!.getComponent({ name: 'Select' }).vm.$emit('update:modelValue', 1)
    await wrapper!.get('input[maxlength="200"]').setValue('出張')
    await mash('作成')
    expect(api.createRequest).toHaveBeenCalledTimes(1)
    await release()
    await mash('作成')
    expect(api.createRequest).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['提出', 'submitRequest', { status: 'DRAFT', requestedBy: ME, steps: [] }],
    ['取下げ', 'withdrawRequest', { status: 'PENDING', requestedBy: ME, steps: [] }],
  ] as const)('%sは1回だけ', async (label, name, over) => {
    api.getRequest.mockResolvedValue({ data: request(over) })
    const release = hold(api[name])
    await mount(WorkflowRequestDetail, { requestId: 3 })
    await mash(label)
    expect(api[name]).toHaveBeenCalledTimes(1)
    await release()
  })

  it.each(['承認', '却下'])('%sは1回だけ', async (label) => {
    const release = hold(api.decideRequest)
    await mount(WorkflowRequestDetail, { requestId: 3 })
    await click(label)
    await mash(label, true)
    expect(api.decideRequest).toHaveBeenCalledTimes(1)
    await release()
  })

  it('コメントの送信は1回だけ', async () => {
    const release = hold(api.addComment)
    await mount(WorkflowRequestDetail, { requestId: 3 })
    await wrapper!.get('input').setValue('確認しました')
    await mash('送信')
    expect(api.addComment).toHaveBeenCalledTimes(1)
    await release()
  })
})
