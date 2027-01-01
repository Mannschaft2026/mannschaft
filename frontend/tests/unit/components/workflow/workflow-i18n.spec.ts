import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import WorkflowRequestDetail from '~/components/workflow/WorkflowRequestDetail.vue'
import WorkflowRequestForm from '~/components/workflow/WorkflowRequestForm.vue'
import WorkflowRequestList from '~/components/workflow/WorkflowRequestList.vue'
import WorkflowTemplateList from '~/components/workflow/WorkflowTemplateList.vue'

/**
 * ワークフロー画面のうち、実機では出せない文言（取下げ・承認・却下、承認ステップ、失敗の通知）を確かめる（CMP-260905-2214）。
 * 画面から到達できる操作と6言語の表示は実機 spec（cmp-260905-2214-workflows-i18n.real.spec.ts）で確かめる。
 */
const { api, notice, getSeals, getAllMembers } = vi.hoisted(() => {
  const names = [
    'listTemplates', 'createTemplate', 'updateTemplate', 'deleteTemplate', 'activateTemplate', 'deactivateTemplate',
    'listRequests', 'getRequest', 'createRequest', 'submitRequest', 'withdrawRequest', 'decideRequest',
    'listComments', 'addComment', 'deleteComment',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
    getSeals: vi.fn(),
    getAllMembers: vi.fn(),
  }
})
mockNuxtImport('useWorkflowApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useSealApi', () => () => ({ getSeals }))
mockNuxtImport('useTeamApi', () => () => ({ getAllMembers }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: computed(() => true),
  loadPermissions: () => Promise.resolve({ ok: true }),
}))

const AT = '2026-12-01T00:00:00'
const request = {
  id: 3, templateId: 1, scopeType: 'TEAM', scopeId: '1', title: null, status: 'PENDING', requestedBy: 1,
  requestedAt: AT, currentStepOrder: 1, fieldValues: '{"a":1}', version: 0, sourceType: null, sourceId: null,
  createdAt: AT, updatedAt: AT, isSealRequired: true, steps: [] as unknown[],
}
const approver = { requestStepId: 1, approverDisplayName: null, decisionAt: null, decisionComment: null, sealId: null, createdAt: AT }
/** 自分が現在のステップの未判断の承認者である、承認中の申請。 */
const deciding = {
  ...request, status: 'IN_PROGRESS', steps: [
    { id: 1, requestId: 3, stepOrder: 1, status: 'IN_PROGRESS', approvalType: 'ALL', completedAt: null, createdAt: AT, approvers: [
      { ...approver, id: 1, approverUserId: 1, decision: 'PENDING' },
    ] },
  ],
}
const template = {
  id: 1, name: '休暇', description: null, icon: null, color: null, isSealRequired: false, isActive: true, sortOrder: 0,
  version: 0, createdAt: AT, fields: [],
  steps: [{ id: 1, templateId: 1, stepOrder: 1, name: '上長', approvalType: 'ALL', approverType: 'USER', approverUserIds: '[1]', approverRole: null, autoApproveDays: null }],
}
const page = (data: unknown[]) => ({ data, meta: { page: 0, size: 20, total: data.length, totalPages: 1 } })
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
const scope = { scopeType: 'team', scopeId: 'x' }
let wrapper: VueWrapper | undefined
const confirm = vi.fn()

async function mount(component: Component, props: Record<string, unknown> = {}) {
  wrapper = await mountSuspended(component, { props: { ...scope, ...props }, global: { stubs: { Dialog: Overlay } } })
  await flushPromises()
}
async function click(label: string, last = false) {
  const found = wrapper!.findAll('button').filter((b) => b.text() === label)
  expect(found.length, label).toBeGreaterThan(0)
  await found.at(last ? -1 : 0)!.trigger('click')
  await flushPromises()
}
async function clickIcon(icon: string) {
  await wrapper!.get(`button .${icon}`).trigger('click')
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const failing = () => Promise.reject(new Error('x'))

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  confirm.mockReturnValue(true)
  vi.stubGlobal('confirm', confirm)
  useAuthStore().$patch({ user: { id: 1 } as never })
  getAllMembers.mockResolvedValue({ data: [{ userId: 1, displayName: '自分', roleName: 'ADMIN', avatarUrl: null, joinedAt: AT }] })
  api.getRequest.mockResolvedValue({ data: request })
  api.listComments.mockResolvedValue({ data: [] })
  api.listTemplates.mockResolvedValue(page([template]))
  getSeals.mockResolvedValue([])
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  vi.unstubAllGlobals()
})

describe('申請の一覧', () => {
  it('状態を日本語で出し、表示言語の切替に追従する', async () => {
    api.listRequests.mockResolvedValue(page(
      ['DRAFT', 'PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN'].map((status, i) => ({ ...request, id: i + 1, status })),
    ))
    await mount(WorkflowRequestList)
    expect(text()).toMatch(/タイトル ?ステータス ?ステップ ?申請日 ?作成日 ?操作/)
    expect(text()).toMatch(/申請 #1 ?下書き.*申請 #2 ?申請中.*申請 #3 ?承認済.*申請 #4 ?却下.*申請 #5 ?取下げ/)
    const { $i18n } = useNuxtApp()
    try {
      await $i18n.setLocale('en')
      await flushPromises()
      expect(text()).toMatch(/Request #1 ?Draft.*Request #2 ?Submitted.*Request #3 ?Approved.*Request #4 ?Rejected.*Request #5 ?Withdrawn/)
      expect(wrapper!.getComponent({ name: 'Select' }).props('options')).toContainEqual({ label: 'Submitted', value: 'PENDING' })
    } finally {
      await $i18n.setLocale('ja')
    }
  // 言語の切替はロケール一式を読み込むため、混んだ CI では既定の5秒を超える
  }, 60_000)
})

describe('申請の詳細', () => {
  it('承認ステップ・承認者の判断・コメントを日本語で出す', async () => {
    api.getRequest.mockResolvedValue({ data: { ...request, steps: [
      { id: 1, requestId: 3, stepOrder: 1, status: 'APPROVED', completedAt: AT, createdAt: AT, approvers: [
        { ...approver, id: 1, approverUserId: 7, decision: 'APPROVED', decisionComment: '良い' },
        { ...approver, id: 2, approverUserId: 8, decision: 'REJECTED' },
      ] },
      { id: 2, requestId: 3, stepOrder: 2, status: 'WAITING', completedAt: null, createdAt: AT, approvers: [
        { ...approver, id: 3, approverUserId: 9, decision: null },
      ] },
    ] } })
    api.listComments.mockResolvedValue({ data: [{ id: 5, requestId: 3, userId: 7, body: '確認', createdAt: AT, updatedAt: AT }] })
    await mount(WorkflowRequestDetail, { requestId: 3 })
    expect(text()).toMatch(/申請 #3 ?申請中 ?申請日: 2026.*承認フロー.*承認済.*承認者 #7: ?承認 ?「良い」 ?承認者 #8: ?却下.*順番待ち ?承認者 #9: ?未対応.*入力内容.*コメント \(1\) ?ユーザー #7/)

    api.deleteComment.mockImplementation(failing)
    await clickIcon('pi-trash')
    expect(confirm).toHaveBeenLastCalledWith('このコメントを削除しますか？')
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '削除に失敗しました')
    api.addComment.mockImplementation(failing)
    await wrapper!.get('input[placeholder="コメントを入力..."]').setValue('追記')
    await click('送信')
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', 'コメント追加に失敗しました')
  })

  it('取下げの確認・成功・失敗', async () => {
    await mount(WorkflowRequestDetail, { requestId: 3 })
    expect(text()).toContain('承認ステップはありません')
    await click('取下げ')
    expect(confirm).toHaveBeenLastCalledWith('この申請を取り下げますか？')
    expect(notice.success).toHaveBeenLastCalledWith('申請を取り下げました')
    api.withdrawRequest.mockImplementation(failing)
    await click('取下げ')
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '取下げに失敗しました')
  })

  it('承認・却下のダイアログと通知', async () => {
    api.getRequest.mockResolvedValue({ data: deciding })
    getSeals.mockResolvedValue([{ sealId: 4, displayText: '山田', svgData: '' }])
    await mount(WorkflowRequestDetail, { requestId: 3 })
    await click('承認')
    expect(text()).toMatch(/この申請を承認しますか？ ?電子印鑑 ?\* ?山田 ?コメント/)
    expect(wrapper!.find('textarea[placeholder="コメント（任意）"]').exists()).toBe(true)
    await click('キャンセル')
    api.decideRequest.mockImplementationOnce(failing)
    await click('却下')
    expect(text()).toContain('この申請を却下しますか？')
    await click('却下', true)
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '処理に失敗しました')
    await click('却下', true)
    expect(notice.success).toHaveBeenLastCalledWith('却下しました')
    api.getRequest.mockResolvedValue({ data: { ...deciding, isSealRequired: false } })
    wrapper!.unmount()
    await mount(WorkflowRequestDetail, { requestId: 3 })
    await click('承認')
    await click('承認', true)
    expect(notice.success).toHaveBeenLastCalledWith('承認しました')
  })

  it('取得と提出の失敗を知らせる', async () => {
    api.getRequest.mockResolvedValueOnce({ data: { ...request, status: 'DRAFT' } })
    api.submitRequest.mockImplementation(failing)
    await mount(WorkflowRequestDetail, { requestId: 3 })
    await click('提出')
    expect(confirm).toHaveBeenLastCalledWith('この申請を提出しますか？')
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '提出に失敗しました')
    wrapper!.unmount()
    api.getRequest.mockImplementation(failing)
    await mount(WorkflowRequestDetail, { requestId: 3 })
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '申請情報の取得に失敗しました')
  })
})

describe('新規申請', () => {
  it('テンプレート未選択の指摘を日本語で出す', async () => {
    await mount(WorkflowRequestForm, { visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await click('作成')
    expect(text()).toContain('テンプレートを選択してください')
    expect(api.createRequest).not.toHaveBeenCalled()
  })
})

describe('テンプレートの一覧', () => {
  it('作成・更新・有効無効・削除の失敗を日本語で知らせる', async () => {
    for (const n of ['createTemplate', 'updateTemplate', 'deleteTemplate', 'deactivateTemplate'] as const) api[n].mockImplementation(failing)
    await mount(WorkflowTemplateList, { canEdit: true })
    await clickIcon('pi-pause')
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '操作に失敗しました')
    await clickIcon('pi-trash')
    expect(confirm).toHaveBeenLastCalledWith('このテンプレートを削除しますか？')
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '削除に失敗しました')
    await clickIcon('pi-pencil')
    await flushPromises()
    expect(text()).toContain('テンプレート編集')
    await click('更新')
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '更新に失敗しました')
    await click('キャンセル')
    await click('テンプレート作成')
    await wrapper!.get('input[placeholder="テンプレート名"]').setValue('出張')
    await wrapper!.get('[data-testid="workflow-step"] input[maxlength="100"]').setValue('上長')
    wrapper!.getComponent({ name: 'MultiSelect' }).vm.$emit('update:modelValue', [1])
    await flushPromises()
    await click('作成')
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', '作成に失敗しました')
  })
})
