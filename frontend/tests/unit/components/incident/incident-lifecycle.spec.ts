import { beforeAll, beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { reactive } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import IncidentCategoryManager from '~/components/incident/IncidentCategoryManager.vue'
import IncidentDetail from '~/components/incident/IncidentDetail.vue'
import IncidentForm from '~/components/incident/IncidentForm.vue'
import IncidentList from '~/components/incident/IncidentList.vue'
import OrganizationIncidentsPage from '~/pages/organizations/[slug]/incidents.vue'
import TeamIncidentsPage from '~/pages/teams/[slug]/incidents.vue'

/** インシデントの状態遷移・履歴・編集導線・カテゴリの保存（F07.6）。 */
const { api, notice } = vi.hoisted(() => {
  const names = [
    'listIncidents', 'getIncident', 'reportIncident', 'updateIncident', 'deleteIncident', 'changeStatus',
    'assignIncident', 'listAssigneeCandidates', 'getComments', 'getStatusHistories', 'listCategories', 'createCategory',
    'updateCategory', 'deleteCategory',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  }
})
mockNuxtImport('useIncidentApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useScopeNumericId', () => () => ({ resolveScopeNumericId: async () => 42 }))
mockNuxtImport('useOrganizationNumericId', () => () => ({ resolveOrganizationNumericId: async () => '42' }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(false), isMember: ref(true), loadPermissions: async () => {} }))
// ページは詳細を開いた URL（?incidentId=1）で描く。実際の遷移は公開状態の確認が挟まるため、経路の情報だけを差し替える。
const route = reactive({ path: '/incidents', params: { slug: 'abc' }, query: { incidentId: '1' } })
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useTeamApi', () => () => ({ getTeam: async () => ({ data: { numericId: 42 } }) }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'),
  error: ref(null),
  load: async () => {},
  onOk: (callback: () => void) => callback(),
}))

const STATUSES = ['REPORTED', 'ACKNOWLEDGED', 'IN_PROGRESS', 'RESOLVED', 'CONFIRMED', 'REOPENED', 'CLOSED']
const LABELS = ['報告済み', '受付済み', '対応中', '解決済み', '確認済み', '再オープン', 'クローズ']
const incident = {
  id: 1, scopeType: 'ORGANIZATION', scopeId: '42', categoryId: null, title: '停電', description: '配電盤',
  status: 'RESOLVED', priority: 'HIGH', slaDeadline: null, isSlaBreached: false, reportedBy: 1,
  workflowRequestId: null, createdAt: '2026-12-01T00:00:00', updatedAt: '2026-12-01T00:00:00',
  allowedTransitions: ['CONFIRMED', 'REOPENED'], canEdit: true, assignees: [],
}
const category = {
  id: 5, scopeType: 'ORGANIZATION', scopeId: '42', name: '設備', description: '建物', icon: 'pi pi-home',
  color: '#3B82F6', slaHours: 24, isActive: false, sortOrder: 1,
}
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function mount(component: Component, props: Record<string, unknown> = {}) {
  wrapper = await mountSuspended(component, {
    props,
    global: { stubs: { Dialog: Overlay, PageHeader: true } },
  })
  await flushPromises()
}
async function openDialog(component: Component, props: Record<string, unknown> = {}) {
  await mount(component, { scopeType: 'ORGANIZATION', scopeId: '42', ...props, visible: false })
  await wrapper!.setProps({ visible: true })
  await flushPromises()
}
const buttons = (label: string) => wrapper!.findAll('button').filter((b) => b.text() === label)
async function click(label: string) {
  expect(buttons(label).length, label).toBeGreaterThan(0)
  await buttons(label)[0]!.trigger('click')
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const select = () => wrapper!.getComponent({ name: 'Select' })
/** 応答の順序を入れ替えて確かめるための、後から解決する約束。 */
function deferred() {
  let resolve!: (value: unknown) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}
const titleValue = () => wrapper!.get('input').element.value
async function reopen(props: Record<string, unknown>) {
  await wrapper!.setProps({ visible: false })
  await wrapper!.setProps({ ...props, visible: true })
  await flushPromises()
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  route.query = { incidentId: '1' }
  api.listIncidents.mockResolvedValue({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } })
  api.getIncident.mockResolvedValue({ data: incident })
  api.getComments.mockResolvedValue({ data: [] })
  api.getStatusHistories.mockResolvedValue({ data: [] })
  api.listCategories.mockResolvedValue({ data: [category] })
  api.listAssigneeCandidates.mockResolvedValue({ data: [{ userId: 9, displayName: '佐藤' }] })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('状態の表示', () => {
  it('7値すべてが訳で出て、絞り込みは「すべて」+7値', async () => {
    api.listIncidents.mockResolvedValue({
      data: STATUSES.map((status, i) => ({
        id: i + 1, title: 'x', status, priority: 'LOW', slaDeadline: null, isSlaBreached: false, reportedBy: 1,
        createdAt: '2026-12-01T00:00:00',
      })),
      meta: { page: 0, size: 20, total: 7, totalPages: 1 },
    })
    await mount(IncidentList, { scopeType: 'ORGANIZATION', scopeId: '42' })
    for (const label of LABELS) expect(text()).toContain(label)
    for (const status of STATUSES) expect(text()).not.toContain(status)
    expect(select().props('options')).toEqual([
      { label: 'すべて', value: '' },
      ...STATUSES.map((value, i) => ({ label: LABELS[i], value })),
    ])
  })
})

describe('状態の変更と履歴', () => {
  it('canManage でなくても allowedTransitions だけを選べ、複数なら未選択で始まる', async () => {
    await mount(IncidentDetail, { incidentId: 1, canManage: false })
    expect(buttons('担当者割当')).toHaveLength(0)
    expect(buttons('削除')).toHaveLength(0)
    await click('ステータス変更')
    expect(select().props('options')).toEqual([
      { label: '確認済み', value: 'CONFIRMED' },
      { label: '再オープン', value: 'REOPENED' },
    ])
    expect(select().props('modelValue')).toBeNull()
    expect(select().props('placeholder')).toBe('ステータスを選んでください')
    expect(buttons('変更')[0]!.attributes('disabled')).toBeDefined()
    await click('変更')
    expect(api.changeStatus).not.toHaveBeenCalled()
  })

  it('選べる遷移が1つだけなら、選択済みで始まる', async () => {
    api.getIncident.mockResolvedValue({ data: { ...incident, allowedTransitions: ['CLOSED'] } })
    await mount(IncidentDetail, { incidentId: 1 })
    await click('ステータス変更')
    expect(select().props('modelValue')).toBe('CLOSED')
    expect(buttons('変更')[0]!.attributes('disabled')).toBeUndefined()
  })

  it('allowedTransitions が空なら、管理者にも変更ボタンを出さない', async () => {
    api.getIncident.mockResolvedValue({ data: { ...incident, allowedTransitions: [] } })
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    expect(buttons('ステータス変更')).toHaveLength(0)
  })

  it('再オープンはコメントが必須で、コメントを送って履歴を取り直す', async () => {
    api.changeStatus.mockResolvedValue({ data: { ...incident, status: 'REOPENED', allowedTransitions: [] } })
    await mount(IncidentDetail, { incidentId: 1 })
    expect(text()).toContain('変更履歴はありません')
    await click('ステータス変更')
    expect(text()).toContain('コメント（任意）')
    await select().vm.$emit('update:modelValue', 'REOPENED')
    await flushPromises()
    expect(text()).toContain('コメント（必須）')
    expect(wrapper!.get('textarea').attributes('maxlength')).toBe('500')
    await wrapper!.get('textarea').setValue('  ')
    expect(buttons('変更')[0]!.attributes('disabled')).toBeDefined()
    await click('変更')
    expect(api.changeStatus).not.toHaveBeenCalled()

    api.getStatusHistories.mockResolvedValue({
      data: [
        { id: 1, fromStatus: null, toStatus: 'REPORTED', comment: null, user: { id: 1, displayName: '佐藤' }, createdAt: '2026-12-01T00:00:00' },
        { id: 2, fromStatus: 'RESOLVED', toStatus: 'REOPENED', comment: 'まだ直っていない', user: { id: 1, displayName: '佐藤' }, createdAt: '2026-12-02T00:00:00' },
      ],
    })
    await wrapper!.get('textarea').setValue('まだ直っていない')
    await click('変更')
    expect(api.changeStatus).toHaveBeenCalledWith(1, { status: 'REOPENED', comment: 'まだ直っていない' })
    const history = wrapper!.get('[data-testid="incident-status-history"]')
    expect(history.findAll('li')).toHaveLength(2)
    expect(history.text().replace(/\s+/g, ' ')).toMatch(/報告済み.*佐藤.*解決済み ?再オープン.*佐藤.*まだ直っていない/)
  })

  it('履歴の取り直しに失敗したら知らせて、再試行できる', async () => {
    api.changeStatus.mockResolvedValue({ data: incident })
    await mount(IncidentDetail, { incidentId: 1 })
    await click('ステータス変更')
    await select().vm.$emit('update:modelValue', 'CONFIRMED')
    await flushPromises()
    api.getStatusHistories.mockRejectedValueOnce(new Error('x'))
    await click('変更')
    expect(notice.error).toHaveBeenLastCalledWith('インシデントの取得に失敗しました')
    expect(text()).not.toContain('変更履歴はありません')
    await click('再試行')
    expect(text()).toContain('変更履歴はありません')
  })
})

describe('編集', () => {
  it('canEdit のときだけ編集ボタンが出て、edit を通知する', async () => {
    await mount(IncidentDetail, { incidentId: 1 })
    await click('編集')
    expect(wrapper!.emitted('edit')).toHaveLength(1)
    wrapper!.unmount()
    api.getIncident.mockResolvedValue({ data: { ...incident, canEdit: false } })
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    expect(buttons('編集')).toHaveLength(0)
  })

  it.each([
    ['organizations', OrganizationIncidentsPage],
    ['teams', TeamIncidentsPage],
  ])('%s のページで編集ダイアログが開き、保存後に詳細を取り直す', async (_kind, page) => {
    api.updateIncident.mockResolvedValue({ data: incident })
    await mount(page)
    await click('編集')
    expect(text()).toContain('インシデント編集')
    await wrapper!.get('textarea').setValue('')
    api.getIncident.mockResolvedValue({ data: { ...incident, title: '復旧した停電' } })
    await click('更新')
    expect(api.updateIncident).toHaveBeenCalledWith(1, { title: '停電', description: '', priority: 'HIGH' })
    expect(wrapper!.get('h2.text-xl').text()).toBe('復旧した停電')
  })

  it('編集対象を読み込めないときは保存できない', async () => {
    api.getIncident.mockRejectedValue(new Error('x'))
    await openDialog(IncidentForm, { editId: 1 })
    await wrapper!.get('input').setValue('上書き')
    expect(buttons('更新')[0]!.attributes('disabled')).toBeDefined()
  })
})

describe('カテゴリ', () => {
  it('無効カテゴリも取得して有効へ戻せ、空にした項目は空文字を送る', async () => {
    api.updateCategory.mockResolvedValue({ data: category })
    await openDialog(IncidentCategoryManager)
    expect(api.listCategories).toHaveBeenCalledWith('ORGANIZATION', 42, { includeInactive: true })
    await wrapper!.get('button .pi-pencil').trigger('click')
    await flushPromises()
    for (const value of ['建物', 'pi pi-home', '#3B82F6']) {
      const input = wrapper!.findAll('input').find((i) => i.element.value === value)
      await input!.setValue('')
    }
    await wrapper!.getComponent({ name: 'ToggleSwitch' }).vm.$emit('update:modelValue', true)
    await click('更新')
    expect(api.updateCategory).toHaveBeenCalledWith(5, {
      name: '設備', description: '', icon: '', color: '', slaHours: 24, isActive: true, sortOrder: 1,
    })
  })

  it('入力の上限を持ち、カラーの形式が不正なら理由を出して送れない', async () => {
    await openDialog(IncidentCategoryManager)
    await click('新規作成')
    await wrapper!.get('input[placeholder="カテゴリ名"]').setValue('電気')
    await wrapper!.get('input[placeholder="#3B82F6"]').setValue('red')
    expect(text()).toContain('カラーは #RRGGBB の形式で入力してください')
    expect(buttons('作成')[0]!.attributes('disabled')).toBeDefined()
    const limits = wrapper!.findAll('input[maxlength]').map((i) => i.attributes('maxlength'))
    expect(limits).toEqual(['100', '500', '30', '7'])
  })

  it('報告フォームでは有効なカテゴリだけを選べる', async () => {
    api.listCategories.mockResolvedValue({ data: [category, { ...category, id: 6, isActive: true }] })
    await openDialog(IncidentForm)
    expect(select().props('options')).toEqual([expect.objectContaining({ id: 6 })])
  })
})

describe('古い応答と失敗', () => {
  it('編集フォームは、別の件を開いた後に届いた古い応答（成功・失敗）を捨てる', async () => {
    const old = deferred()
    const failed = deferred()
    api.getIncident
      .mockReturnValueOnce(old.promise)
      .mockReturnValueOnce(failed.promise)
      .mockResolvedValue({ data: { ...incident, id: 3, title: '三件目' } })
    await openDialog(IncidentForm, { editId: 1 })
    await reopen({ editId: 2 })
    await reopen({ editId: 3 })
    old.resolve({ data: { ...incident, title: '一件目' } })
    failed.reject(new Error('x'))
    await flushPromises()
    expect(titleValue()).toBe('三件目')
    expect(notice.error).not.toHaveBeenCalled()
  })

  it('同じ件を開き直したとき、1回目の応答が入力中の文字を消さない', async () => {
    const first = deferred()
    api.getIncident.mockReturnValueOnce(first.promise)
    await openDialog(IncidentForm, { editId: 1 })
    await reopen({ editId: 1 })
    await wrapper!.get('input').setValue('入力中')
    first.resolve({ data: incident })
    await flushPromises()
    expect(titleValue()).toBe('入力中')
  })

  it('状態変更が 409 なら理由を出し、本体・履歴・選択肢を取り直す', async () => {
    api.changeStatus.mockRejectedValue({ statusCode: 409 })
    await mount(IncidentDetail, { incidentId: 1 })
    await click('ステータス変更')
    await select().vm.$emit('update:modelValue', 'REOPENED')
    await wrapper!.get('textarea').setValue('理由')
    api.getIncident.mockResolvedValue({ data: { ...incident, status: 'CONFIRMED', allowedTransitions: ['CLOSED'] } })
    await click('変更')
    expect(notice.error).toHaveBeenLastCalledWith(
      'ステータスを変更できませんでした。他の人が先に変更した可能性があります。最新の状態を確認してください',
    )
    expect(wrapper!.get('[data-testid="incident-status"]').text()).toBe('確認済み')
    expect(api.getStatusHistories).toHaveBeenCalledTimes(2)
    expect(select().props('modelValue')).toBeNull()
    expect(select().props('options')).toEqual([{ label: 'クローズ', value: 'CLOSED' }])
    await click('変更')
    expect(api.changeStatus).toHaveBeenCalledTimes(1)
  })

  it('409 以外の失敗でも取り直し、選べる遷移が無くなればダイアログを閉じる', async () => {
    api.changeStatus.mockRejectedValue({ statusCode: 403 })
    await mount(IncidentDetail, { incidentId: 1 })
    await click('ステータス変更')
    await select().vm.$emit('update:modelValue', 'CONFIRMED')
    await flushPromises()
    api.getIncident.mockResolvedValue({ data: { ...incident, allowedTransitions: [] } })
    await click('変更')
    expect(notice.error).toHaveBeenLastCalledWith('ステータスの変更に失敗しました')
    expect(wrapper!.find('[role="dialog"]').exists()).toBe(false)
  })

  it('初回の読込で履歴だけ失敗しても詳細は出し、履歴欄で再試行できる', async () => {
    api.getStatusHistories.mockRejectedValueOnce(new Error('x'))
    await mount(IncidentDetail, { incidentId: 1 })
    expect(text()).toContain('停電')
    expect(notice.error).not.toHaveBeenCalled()
    expect(text()).not.toContain('変更履歴はありません')
    await click('再試行')
    expect(text()).toContain('変更履歴はありません')
  })

  it('閲覧できない件は、トーストを1つだけ出す', async () => {
    api.getIncident.mockRejectedValue({ status: 404 })
    api.getStatusHistories.mockRejectedValue({ status: 404 })
    await mount(IncidentDetail, { incidentId: 1 })
    expect(notice.error).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['organizations', OrganizationIncidentsPage],
    ['teams', TeamIncidentsPage],
  ])('%s のページで件が切り替わると、ダイアログを閉じて古い応答を捨てる', async (_kind, page) => {
    const old = deferred()
    api.getIncident.mockResolvedValueOnce({ data: incident })
    await mount(page)
    await click('ステータス変更')
    await select().vm.$emit('update:modelValue', 'CONFIRMED')
    await flushPromises()
    api.changeStatus.mockReturnValue(old.promise)
    await click('変更')
    api.getIncident.mockResolvedValue({ data: { ...incident, id: 2, title: '漏水' } })
    route.query = { incidentId: '2' }
    await flushPromises()
    expect(wrapper!.find('[role="dialog"]').exists()).toBe(false)
    old.resolve({ data: { ...incident, title: '停電（古い応答）' } })
    await flushPromises()
    expect(wrapper!.get('h2.text-xl').text()).toBe('漏水')
  })
})

describe('カテゴリのアイコンと初期化', () => {
  it('PrimeIcons 名はクラスに、それ以外は文字として出す', async () => {
    api.listCategories.mockResolvedValue({
      data: [
        { ...category, id: 1, icon: 'pi pi-home' },
        { ...category, id: 2, icon: 'pi-bolt' },
        { ...category, id: 3, icon: '💧' },
        { ...category, id: 4, icon: '<b>x</b>' },
      ],
    })
    await openDialog(IncidentCategoryManager)
    expect(wrapper!.find('i.pi.pi-home').exists()).toBe(true)
    expect(wrapper!.find('i.pi.pi-bolt').exists()).toBe(true)
    expect(text()).toContain('💧')
    expect(text()).toContain('<b>x</b>')
    expect(wrapper!.find('b').exists()).toBe(false)
  })

  it('編集中に閉じて開き直すと、一覧に戻っている', async () => {
    await openDialog(IncidentCategoryManager)
    await wrapper!.get('button .pi-pencil').trigger('click')
    await flushPromises()
    await reopen({})
    expect(buttons('新規作成')).toHaveLength(1)
    expect(buttons('更新')).toHaveLength(0)
  })
})

describe('閉じ始めたダイアログからの再送信', () => {
  /** 閉じる途中の演出と同じく、閉じた後もボタンが残るダイアログ。 */
  const Lingering = { props: ['visible'], template: '<div role="dialog"><slot /><slot name="footer" /></div>' }
  async function mountLingering(component: Component, props: Record<string, unknown>) {
    wrapper = await mountSuspended(component, { props, global: { stubs: { Dialog: Lingering } } })
    await flushPromises()
  }

  it('状態変更は、成功して閉じた後やキャンセル後に押しても送らない', async () => {
    api.getIncident.mockResolvedValue({ data: { ...incident, allowedTransitions: ['CLOSED'] } })
    api.changeStatus.mockResolvedValue({ data: { ...incident, allowedTransitions: ['REOPENED', 'CLOSED'] } })
    await mountLingering(IncidentDetail, { incidentId: 1 })
    await click('ステータス変更')
    await click('変更')
    await click('変更')
    await click('変更')
    expect(api.changeStatus).toHaveBeenCalledTimes(1)
  })

  it('担当者割当は、キャンセル後に押しても送らない', async () => {
    await mountLingering(IncidentDetail, { incidentId: 1, canManage: true })
    await click('担当者割当')
    // 閉じた後も残るスタブでは状態変更側の部品も描かれるので、割当側（後ろ）を操作する
    await wrapper!.findAllComponents({ name: 'Select' }).at(-1)!.vm.$emit('update:modelValue', 9)
    await flushPromises()
    expect(buttons('割当')[0]!.attributes('disabled')).toBeUndefined()
    await buttons('キャンセル').at(-1)!.trigger('click')
    await click('割当')
    expect(api.assignIncident).not.toHaveBeenCalled()
  })

  it.each([
    ['新規報告', {}, '報告', 'reportIncident'],
    ['編集', { editId: 1 }, '更新', 'updateIncident'],
  ] as const)('%sは、閉じた後に押しても二重に送らない', async (_name, props, label, method) => {
    api[method].mockResolvedValue({ data: incident })
    const scope = { scopeType: 'ORGANIZATION', scopeId: '42', ...props }
    await mountLingering(IncidentForm, { ...scope, visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await wrapper!.get('input').setValue('停電')
    await click(label)
    await click(label)
    expect(api[method]).toHaveBeenCalledTimes(1)

    await wrapper!.setProps({ visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await wrapper!.get('input').setValue('停電')
    await click('キャンセル')
    await click(label)
    expect(api[method]).toHaveBeenCalledTimes(1)
  })
})

describe('編集ダイアログと画面の切り替え', () => {
  it.each([
    ['organizations', OrganizationIncidentsPage],
    ['teams', TeamIncidentsPage],
  ])('%s のページは、表示中の件が変わったら編集ダイアログを閉じる', async (_kind, page) => {
    for (const query of [{}, { incidentId: '2' }]) {
      route.query = { incidentId: '1' }
      await mount(page)
      await click('編集')
      expect(text()).toContain('インシデント編集')
      route.query = query as { incidentId: string }
      await flushPromises()
      expect(text()).not.toContain('インシデント編集')
      wrapper!.unmount()
      wrapper = undefined
    }
  })
})
